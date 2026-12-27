package info.loveyu.mfca.link

import android.content.Context
import android.net.ConnectivityManager
import androidx.annotation.WorkerThread
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.StateFlow

/**
 * 链接池管理器 - Android Service 常驻架构
 *
 * 特性:
 * - 网络状态监听，自动重连
 * - 定时检查链路健康状态
 * - 支持网络条件筛选
 */
object LinkManager {

    @Volatile
    private var links: Map<String, Link> = emptyMap()

    @Volatile
    private var configs: Map<String, LinkConfig> = emptyMap()
    private var applicationContext: Context? = null

    // Whether initialization is complete (links ready for connection)
    @Volatile
    private var initialized = false
    private val generation = AtomicLong(0L)
    @Volatile
    private var onMqttPingIdleListener: (() -> Unit)? = null

    // Notification state for link errors
    private val notifiedErrorLinks = mutableSetOf<String>()

    private val networkMonitor = LinkNetworkMonitor(
        onResetAllFailureCounts = { resetAllFailureCounts() },
        onDisconnectAll = { disconnectAll() },
        onCheckAllLinkConditions = { checkAllLinkConditions() },
        onTriggerMqttKeepAliveProbe = { triggerImmediateMqttKeepAliveProbe(it) },
        isInitialized = { initialized },
        onRunAsync = { task ->
            refreshExecutor.execute {
                try {
                    task()
                } catch (e: Exception) {
                    LogManager.logWarn("LINK", "Async network callback task failed: ${e.message}")
                }
            }
        },
    )

    val networkStateVersion: StateFlow<Int> get() = networkMonitor.networkStateVersion
    private val linkStateListeners = mutableSetOf<(String, Boolean) -> Unit>()

    // 统一在后台单线程执行网络状态刷新与重连检查，避免在 Activity/UI 主线程阻塞导致 ANR
    private val refreshExecutor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "link-network-refresh").apply { isDaemon = true }
        }
    private val refreshPending = AtomicBoolean(false)

    // 独立有界 I/O 线程池执行 link.connect()，避免同步建连阻塞 ForwardService.appScheduler 单线程
    private val connectThreadIdx = AtomicInteger(0)
    private val linkConnectExecutor =
        Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "link-connect-${connectThreadIdx.incrementAndGet()}").apply { isDaemon = true }
        }
    private val connectingLinks = ConcurrentHashMap<String, Long>()

    enum class NetworkType {
        WIFI, MOBILE, ETHERNET, UNKNOWN
    }

    fun setContext(context: Context) {
        applicationContext = context.applicationContext
    }

    fun getContext(): Context? = applicationContext

    fun initialize(config: AppConfig) {
        initialized = false
        clear()
        val ctx = applicationContext ?: return
        LogManager.logDebug("LINK", "Initializing LinkManager with ${config.links.size} links")
        val newConfigs = linkedMapOf<String, LinkConfig>()
        val newLinks = linkedMapOf<String, Link>()
        config.links.forEach { linkConfig ->
            // HTTP links are managed by SharedHttpInput in InputManager, skip them here
            val type = LinkType.fromDsn(linkConfig.dsn)
            if (type == LinkType.http) {
                newConfigs[linkConfig.id] = linkConfig
                LogManager.logDebug("LINK", "Skipped HTTP link: ${linkConfig.id} (managed by SharedHttpInput)")
                return@forEach
            }
            newConfigs[linkConfig.id] = linkConfig
            val link = createLink(linkConfig)
            link.maxFailureCallback = { LinkNotificationHelper.showLinkError(ctx, link.id, notifiedErrorLinks) }
            link.recoveredCallback = { LinkNotificationHelper.showLinkRecovered(ctx, link.id, notifiedErrorLinks) }
            newLinks[linkConfig.id] = link
            LogManager.logDebug("LINK", "Registered link: ${linkConfig.id} (${LinkType.fromDsn(linkConfig.dsn)})")
        }
        configs = newConfigs
        links = newLinks
        generation.incrementAndGet()

        // Start network monitoring (updateNetworkType won't trigger connections until initialized=true)
        startNetworkMonitoring()
        initialized = true
        LogManager.logDebug("LINK", "LinkManager initialized: ${newLinks.size} active links")
    }

    /**
     * 启动网络状态监听
     */
    private fun startNetworkMonitoring() {
        val ctx = applicationContext ?: return
        networkMonitor.startMonitoring(ctx)
    }

    private fun updateNetworkType() {
        val ctx = applicationContext ?: return
        networkMonitor.updateNetworkType(ctx)
    }

    /**
     * 统一 Ticker 调用：执行链路健康检查 + MQTT 心跳日志
     */
    fun onTick(): Long? {
        applicationContext ?: return null
        if (!networkMonitor.isNetworkAvailable) return null

        checkAllLinkConditions()

        // MQTT 保活检查：若本轮已有链路发出心跳，顺手对半个周期内即将到期的其他链路合批对齐唤醒相位
        val mqttLinks = links.values.filterIsInstance<MqttLink>()
        val pingSentIds = mutableSetOf<String>()
        mqttLinks.forEach { link ->
            if (link.onTick()) pingSentIds.add(link.id)
        }
        if (pingSentIds.isNotEmpty()) {
            mqttLinks.forEach { link ->
                if (link.id !in pingSentIds) link.coalesceKeepAliveIfWithinWindow()
            }
        }
        mqttLinks.forEach { link ->
            link.collectHeartbeatStatus()?.let { LogManager.logDebug("MQTT", it) }
        }
        return getNextMqttTickDelayMs()
    }

    /**
     * 统一 Ticker 调用：每 ~10min 重置失败计数
     */
    fun onFailureResetTick() {
        if (!networkMonitor.isNetworkAvailable) return
        LogManager.logDebug("LINK", "Periodic failure count reset")
        resetAllFailureCounts()
        checkAllLinkConditions()
    }

    private fun submitConnectAsync(link: Link, gen: Long, requireServiceRunning: Boolean) {
        if (connectingLinks.putIfAbsent(link.id, gen) != null) return
        try {
            linkConnectExecutor.execute {
                try {
                    if (
                        generation.get() != gen ||
                            (requireServiceRunning && (!initialized || !ForwardService.isRunning)) ||
                            links[link.id] !== link
                    ) {
                        return@execute
                    }
                    if (link.isConnected() || link.isConnecting()) return@execute
                    val attempted = link.connect()
                    if (attempted) {
                        LogManager.logDebug("LINK", "Reconnecting ${link.id}...")
                    }
                } catch (e: Exception) {
                    LogManager.logWarn("LINK", "Reconnect failed for ${link.id}: ${e.message}")
                } finally {
                    connectingLinks.remove(link.id, gen)
                }
            }
        } catch (e: Exception) {
            connectingLinks.remove(link.id, gen)
            LogManager.logWarn("LINK", "Failed to dispatch connect for ${link.id}: ${e.message}")
        }
    }

    private fun checkAllLinkConditions() {
        val ctx = applicationContext ?: return
        if (!initialized || !ForwardService.isRunning) return
        if (!networkMonitor.isNetworkAvailable) return

        val gen = generation.get()
        val currentLinks = links
        val currentConfigs = configs
        currentLinks.values.forEach { link ->
            if (generation.get() != gen || !initialized || !ForwardService.isRunning || links[link.id] !== link) {
                return
            }
            val config = currentConfigs[link.id] ?: return@forEach

            // Check network conditions (when/deny)
            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                if (link.isConnected()) {
                    LogManager.logDebug("LINK", "Disconnecting ${link.id}: network conditions not met")
                    link.disconnect()
                }
                return@forEach
            }

            // Skip if auto-reconnect is disabled
            if (!link.shouldAutoReconnect()) return@forEach

            // Async links (e.g. WebSocket) may still be handshaking.
            // Skip reconnect while a connect attempt is already in progress.
            if (link.isConnecting()) return@forEach

            // Try to reconnect if disconnected
            if (!link.isConnected()) {
                if (generation.get() != gen || !initialized || !ForwardService.isRunning || links[link.id] !== link) {
                    return
                }
                submitConnectAsync(link, gen, requireServiceRunning = true)
            }
        }
    }

    fun getLink(id: String): Link? = links[id]

    fun getLinkConfig(id: String): LinkConfig? = configs[id]

    /**
     * 检查指定链接的网络条件（whenCondition/deny）是否满足
     */
    fun shouldEnableLink(linkId: String): Boolean {
        val ctx = applicationContext ?: return false
        val config = configs[linkId] ?: return false
        return NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)
    }

    fun connectAll() {
        val ctx = applicationContext ?: return
        val gen = generation.get()
        val currentLinks = links
        val currentConfigs = configs
        currentLinks.values.forEach { link ->
            val config = currentConfigs[link.id] ?: return@forEach

            // Check if link should be enabled based on when/deny conditions
            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                LogManager.logDebug("LINK", "Skipping ${link.id}: network conditions not met")
                return@forEach
            }

            if (!link.isConnecting() && !link.isConnected()) {
                submitConnectAsync(link, gen, requireServiceRunning = false)
            }
        }
    }

    /**
     * 重连所有链路
     */
    fun reconnectAll() {
        val ctx = applicationContext ?: return
        if (!networkMonitor.isNetworkAvailable) {
            LogManager.logDebug("LINK", "Network unavailable, skipping reconnect")
            return
        }

        val gen = generation.get()
        val currentLinks = links
        val currentConfigs = configs
        currentLinks.values.forEach { link ->
            val config = currentConfigs[link.id] ?: return@forEach

            // Skip if auto-reconnect is disabled
            if (!link.shouldAutoReconnect()) return@forEach

            // Check network conditions (when/deny)
            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                LogManager.logDebug("LINK", "Skipping ${link.id}: network conditions not met")
                return@forEach
            }

            if (!link.isConnecting() && !link.isConnected()) {
                submitConnectAsync(link, gen, requireServiceRunning = false)
            }
        }
    }

    fun disconnectAll() {
        disconnectLinks(links)
    }

    private fun disconnectLinks(targetLinks: Map<String, Link>) {
        targetLinks.values.forEach { link ->
            try {
                link.disconnect()
            } catch (e: Exception) {
                LogManager.logError("LINK", "Error disconnecting ${link.id}: ${e.message}")
            }
        }
    }

    /**
     * 重置所有链接的连续失败计数。
     * 网络变更时调用，确保网络恢复后链接能立即重试连接，
     * 不会因之前的失败计数而跳过重连。
     */
    private fun resetAllFailureCounts() {
        links.values.forEach { link ->
            link.resetFailureCount()
        }
        LogManager.logDebug("LINK", "Reset all link failure counts on network change")
    }

    fun clear() {
        initialized = false
        generation.incrementAndGet()
        connectingLinks.clear()
        unregisterNetworkCallback()
        val oldLinks = links
        links = emptyMap()
        configs = emptyMap()
        disconnectLinks(oldLinks)
        val ctx = applicationContext
        if (ctx != null) LinkNotificationHelper.cancelAll(ctx, notifiedErrorLinks)
    }

    private fun unregisterNetworkCallback() {
        val ctx = applicationContext ?: return
        networkMonitor.unregisterCallback(ctx)
    }

    // ---- Link error notification helpers ----

    private fun createLink(config: LinkConfig): Link {
        val ctx = applicationContext ?: throw IllegalStateException("Application context not set")
        // Derive type from DSN protocol or URL
        val type = LinkType.fromDsn(config.dsn)
        return when (type) {
            LinkType.mqtt -> MqttLink(config, ctx)
            LinkType.websocket -> WebSocketLink(config).also { it.setContext(ctx) }
            LinkType.tcp -> TcpLink(config, ctx)
            LinkType.http -> throw IllegalArgumentException("HTTP links are not managed by LinkManager, use SharedHttpInput instead")
        }
    }

    fun getAllLinks(): Map<String, Link> = links.toMap()

    /**
     * 获取所有 HTTP 类型的 link 配置（由 SharedHttpInput 管理，不创建 Link 对象）
     */
    fun getHttpLinkConfigs(): Map<String, LinkConfig> {
        return configs.filterValues { LinkType.fromDsn(it.dsn) == LinkType.http }
    }

    fun getLinkState(id: String): LinkState {
        val link = links[id] ?: return LinkState.disconnected
        return if (link.isConnected()) LinkState.connected else LinkState.disconnected
    }

    fun getNetworkInfo(): String {
        val ctx = applicationContext ?: return "No context"
        return NetworkChecker.getNetworkInfo(ctx)
    }

    fun isNetworkAvailable(): Boolean = networkMonitor.isNetworkAvailable

    fun refreshNetworkState() {
        val ctx = applicationContext ?: return
        if (!refreshPending.compareAndSet(false, true)) return
        refreshExecutor.execute {
            try {
                // 在真正执行前复位，允许执行期间到达的新请求合并为下一轮刷新
                refreshPending.set(false)
                refreshNetworkStateInternal(ctx)
            } catch (e: Exception) {
                LogManager.logWarn("LINK", "refreshNetworkState failed: ${e.message}")
            }
        }
    }

    @WorkerThread
    private fun refreshNetworkStateInternal(ctx: Context) {
        NetworkChecker.invalidateCache()
        NetworkChecker.refreshCache(ctx)
        networkMonitor.isNetworkAvailable = (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetwork != null
        updateNetworkType()

        if (!initialized || !ForwardService.isRunning) return

        if (!networkMonitor.isNetworkAvailable) {
            disconnectAll()
            InputManager.stopAllLinkBased()
            InputManager.stopAllUdp2Raw()
            return
        }

        checkAllLinkConditions()
        InputManager.checkAllInputConditions()
    }

    fun getCurrentNetworkType(): NetworkType = networkMonitor.currentNetworkType

    /**
     * 通知 UI 链路连接状态已变化（connected/disconnected）。
     * 用于触发组件状态面板及时刷新，不必等待网络回调或下一次 tick。
     */
    fun notifyLinkStateChanged(linkId: String, connected: Boolean) {
        LogManager.logDebug("LINK", "Link state changed: $linkId connected=$connected")
        networkMonitor.signalStateChange()
        val listeners = synchronized(linkStateListeners) { linkStateListeners.toList() }
        listeners.forEach { listener ->
            try {
                listener(linkId, connected)
            } catch (e: Exception) {
                LogManager.logWarn("LINK", "Link state listener failed for $linkId: ${e.message}")
            }
        }
    }

    fun addLinkStateListener(listener: (String, Boolean) -> Unit) {
        synchronized(linkStateListeners) {
            linkStateListeners.add(listener)
        }
    }

    fun removeLinkStateListener(listener: (String, Boolean) -> Unit) {
        synchronized(linkStateListeners) {
            linkStateListeners.remove(listener)
        }
    }

    private fun triggerImmediateMqttKeepAliveProbe(reason: String) {
        links.values.forEach { link ->
            if (link is MqttLink) {
                link.triggerImmediateKeepAliveProbe(reason)
            }
        }
    }

    internal fun hasPendingMqttPing(): Boolean =
        links.values.any { it is MqttLink && it.hasPendingPing() }

    /** 计算所有已连接 MQTT 链路距离下次保活检查的最短延迟（不触发实际 PINGREQ）。 */
    internal fun getNextMqttTickDelayMs(): Long? {
        var nextDelayMs: Long? = null
        links.values.forEach { link ->
            if (link is MqttLink) {
                link.getDelayUntilNextKeepAliveCheck()?.let { delayMs ->
                    nextDelayMs = nextDelayMs?.let { minOf(it, delayMs) } ?: delayMs
                }
            }
        }
        return nextDelayMs
    }

    internal fun setOnMqttPingIdleListener(listener: (() -> Unit)?) {
        onMqttPingIdleListener = listener
    }

    internal fun onMqttPingIdle() {
        if (!hasPendingMqttPing()) {
            onMqttPingIdleListener?.invoke()
        }
    }

    /**
     * 获取已连接的链路数量
     */
    fun getConnectedCount(): Int = links.values.count { it.isConnected() }

    /**
     * 获取链路总数
     */
    fun getTotalCount(): Int = links.size
}

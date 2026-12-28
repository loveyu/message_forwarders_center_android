package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.NotificationInputConfig
import info.loveyu.mfca.input.http.HttpInput
import info.loveyu.mfca.input.http.HttpVirtualInput
import info.loveyu.mfca.input.http.SharedHttpInput
import info.loveyu.mfca.input.mqtt.MqttInput
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.input.tcp.TcpInput
import info.loveyu.mfca.input.tcp.WebSocketInput
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 输入源管理器 - Service 常驻架构
 *
 * 特性:
 * - 定时检查输入源健康状态
 * - 自动重启断开的输入源
 * - 支持链接状态联动
 * - 支持单个输入绑定多个 link_id
 */
object InputManager {

    internal data class InputEntry(
        val input: InputSource,
        val config: InputSourceConfig
    )

    @Volatile
    private var entries: List<InputEntry> = emptyList()
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var linkInputConfigs: List<LinkInputConfig> = emptyList()
    @Volatile
    private var notificationInputConfigs: List<NotificationInputConfig> = emptyList()
    private var actionInputConfigs: List<ActionInputConfig> = emptyList()
    private var globalMessageListener: ((InputMessage) -> Unit)? = null
    private var applicationContext: Context? = null
    private var inputPluginEngine: PluginEngine? = null

    /**
     * 输入源配置信息
     */
    internal data class InputSourceConfig(
        val name: String,
        val enabled: Boolean = true,
        val isLinkBased: Boolean = false,
        val linkId: String? = null,
        val isSharedServer: Boolean = false,
        val whenCondition: String? = null,
        val deny: String? = null
    ) {
        fun uniqueKey(): String = if (linkId.isNullOrBlank()) name else "$name@$linkId"
    }

    fun setContext(context: Context) {
        applicationContext = context.applicationContext
    }

    fun initialize(config: AppConfig, messageHandler: (InputMessage) -> Unit) {
        clear()
        globalMessageListener = messageHandler
        val newEntries = mutableListOf<InputEntry>()
        val newLinkInputConfigs = config.inputs.link.toList()
        val newNotificationInputConfigs = config.inputs.notification.toList()
        LogManager.logDebug(
            "INPUT",
            "Initializing InputManager with ${config.inputs.http.size} HTTP inputs, ${config.inputs.link.size} link inputs, ${config.inputs.udp2raw.size} udp2raw inputs",
        )

        val ctx = applicationContext
        val timestampedHandler: (InputMessage) -> Unit = { msg ->
            val enriched =
                if ("X-ReceivedAt" in msg.headers) msg
                else msg.copy(headers = msg.headers + ("X-ReceivedAt" to System.currentTimeMillis().toString()))
            messageHandler(enriched)
        }

        // ── Init input plugin engine ──
        val inputPluginEngine = ctx?.let { createInputPluginEngine(it, config) }
        this.inputPluginEngine = inputPluginEngine

        // HTTP inputs - group by linkId for shared mode
        val standaloneInputs = mutableListOf<HttpInputConfig>()
        val sharedGroups = mutableMapOf<String, MutableList<HttpInputConfig>>()

        config.inputs.http.forEach { httpConfig ->
            if (httpConfig.linkId != null) {
                sharedGroups.getOrPut(httpConfig.linkId) { mutableListOf() }.add(httpConfig)
            } else {
                standaloneInputs.add(httpConfig)
            }
        }

        // Standalone HTTP inputs (no link_id → independent server)
        standaloneInputs.forEach { httpConfig ->
            val input = HttpInput(httpConfig)
            input.setPluginDispatcher(createInputDispatcher(inputPluginEngine, httpConfig.plugins))
            newEntries.add(InputEntry(
                input = input,
                config = InputSourceConfig(
                    name = httpConfig.name,
                    enabled = true,
                    isLinkBased = false,
                    linkId = null,
                    whenCondition = httpConfig.whenCondition,
                    deny = httpConfig.deny
                )
            ))
            input.setOnMessageListener { msg -> timestampedHandler(msg) }
        }

        // Shared HTTP inputs (with link_id → SharedHttpInput + HttpVirtualInputs)
        sharedGroups.forEach { (linkId, httpConfigs) ->
            val linkConfig = config.links.find { it.id == linkId }
            if (linkConfig == null) {
                LogManager.logWarn("INPUT", "Shared HTTP group skipped: link_id '$linkId' not found in links")
                httpConfigs.forEach { httpConfig ->
                    LogManager.logWarn("INPUT", "  -> skipping HTTP input: ${httpConfig.name}")
                }
                return@forEach
            }

            val sharedInput = SharedHttpInput(linkConfig)

            httpConfigs.forEach { httpConfig ->
                val virtualInput = HttpVirtualInput(httpConfig, ctx)
                virtualInput.setPluginDispatcher(createInputDispatcher(inputPluginEngine, httpConfig.plugins))
                sharedInput.addVirtualInput(virtualInput)

                newEntries.add(InputEntry(
                    input = virtualInput,
                    config = InputSourceConfig(
                        name = httpConfig.name,
                        enabled = true,
                        isLinkBased = false,
                        linkId = linkId,
                        whenCondition = httpConfig.whenCondition,
                        deny = httpConfig.deny
                    )
                ))
                virtualInput.setOnMessageListener { msg -> timestampedHandler(msg) }
                LogManager.logDebug("INPUT", "Registered shared HTTP input: ${httpConfig.name} (link: $linkId)")
            }

            newEntries.add(InputEntry(
                input = sharedInput,
                config = InputSourceConfig(
                    name = sharedInput.inputName,
                    enabled = true,
                    isLinkBased = false,
                    linkId = linkId,
                    isSharedServer = true,
                    whenCondition = linkConfig.whenCondition,
                    deny = linkConfig.deny
                )
            ))
            LogManager.logDebug("INPUT", "Registered shared HTTP server for link: $linkId with ${httpConfigs.size} virtual inputs")
        }

        // Link-based inputs (MQTT, WebSocket, TCP)
        config.inputs.link.forEach { linkConfig ->
            val ids = linkConfig.linkIds
            ids.forEach { linkId ->
                val perLinkConfig = linkConfig.copy(linkIds = listOf(linkId))
                val input = createLinkInput(perLinkConfig, config.links)
                newEntries.add(InputEntry(
                    input = input,
                    config = InputSourceConfig(
                        name = linkConfig.name,
                        enabled = true,
                        isLinkBased = true,
                        linkId = linkId,
                        whenCondition = linkConfig.whenCondition,
                        deny = linkConfig.deny
                    )
                ))
                val pluginDispatcher = createInputDispatcher(inputPluginEngine, perLinkConfig.plugins)
                input.setOnMessageListener(wrapWithInputPlugin(linkConfig.name, pluginDispatcher, timestampedHandler))
                LogManager.logDebug("INPUT", "Registered ${linkConfig.role} input: ${linkConfig.name} (link: $linkId)")
            }
        }

        registerUdp2RawInputs(ctx, config.inputs.udp2raw, config.plugin.udp2rawCore, config.plugin.downloadProxy, newEntries)
        registerNotificationInputs(ctx, config.inputs.notification, inputPluginEngine, timestampedHandler, newEntries)
        registerActionInputs(config.inputs.action, inputPluginEngine, timestampedHandler, newEntries)
        registerSystemInputs(ctx, config.inputs.system, inputPluginEngine, timestampedHandler, newEntries)
        registerAppMonitorInputs(ctx, config.inputs.appMonitor, inputPluginEngine, timestampedHandler, newEntries)

        linkInputConfigs = newLinkInputConfigs
        notificationInputConfigs = newNotificationInputConfigs
        actionInputConfigs = config.inputs.action.toList()
        entries = newEntries.toList()
        generation.incrementAndGet()
        LogManager.logDebug("INPUT", "InputManager initialized: ${newEntries.size} inputs registered")
    }

    /**
     * 统一 Ticker 调用：执行输入源健康检查
     */
    fun onTick() {
        val ctx = applicationContext ?: return
        if (!LinkManager.isNetworkAvailable()) return
        checkAllInputConditions()
    }

    /**
     * 检查所有输入源的网络条件，不符合的停止，符合但停止的重新启动
     */
    fun checkAllInputConditions() {
        val ctx = applicationContext ?: return
        if (!info.loveyu.mfca.service.ForwardService.isRunning) return
        if (!LinkManager.isNetworkAvailable()) return

        val gen = generation.get()
        val snapshot = entries
        snapshot.forEach { entry ->
            if (generation.get() != gen || !info.loveyu.mfca.service.ForwardService.isRunning || entries !== snapshot) {
                return
            }
            val input = entry.input
            val config = entry.config

            if (!config.enabled) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: input disabled")
                    input.stop()
                }
                return@forEach
            }

            // SharedHttpInput server entries manage a shared NanoHTTPD lifecycle
            // Virtual inputs (HttpVirtualInput) always report running, skip health check
            if (config.isSharedServer || input is HttpVirtualInput) {
                if (config.isSharedServer) {
                    // Check network conditions from link's when/deny
                    if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                        if (input.isRunning()) {
                            LogManager.logDebug("INPUT", "Stopping shared HTTP server ${config.name}: network conditions not met")
                            input.stop()
                        }
                    } else if (!input.isRunning() && !input.hasFatalError()) {
                        if (generation.get() != gen || !info.loveyu.mfca.service.ForwardService.isRunning) return
                        LogManager.logDebug("INPUT", "Restarting shared HTTP server: ${config.name}")
                        try {
                            input.start()
                        } catch (e: Exception) {
                            LogManager.logError("INPUT", "Restart failed for shared HTTP server ${config.name}: ${e.message}")
                        }
                    }
                }
                return@forEach
            }

            // Check network conditions (when/deny)
            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: network conditions not met")
                    input.stop()
                }
                return@forEach
            }

            // For link-based inputs, check if the associated link is connected
            if (config.isLinkBased && config.linkId != null) {
                // Check link's network conditions (when/deny)
                if (!LinkManager.shouldEnableLink(config.linkId)) {
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} network conditions not met")
                        input.stop()
                    }
                    return@forEach
                }
                val link = LinkManager.getLink(config.linkId)
                if (link == null || !link.isConnected()) {
                    // 链路正在建连或网络条件满足且开启自动重连时，保留已挂载监听器避免断链重连期间 0~40s 丢消息空窗
                    if (link != null && (link.isConnecting() || link.shouldAutoReconnect())) {
                        return@forEach
                    }
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} not connected")
                        input.stop()
                    }
                    return@forEach
                }
            }

            // Try to restart if not running (skip inputs with permanent errors)
            if (!input.isRunning()) {
                // Skip inputs with permanent errors (e.g. DSN parse failure)
                if (input.hasFatalError()) {
                    return@forEach
                }
                if (generation.get() != gen || !info.loveyu.mfca.service.ForwardService.isRunning) return
                LogManager.logDebug("INPUT", "Restarting ${config.name} (link: ${config.linkId})...")
                try {
                    input.start()
                } catch (e: Exception) {
                    LogManager.logError("INPUT", "Restart failed for ${config.name}: ${e.message}")
                }
            }
        }
    }

    fun startAll() {
        val ctx = applicationContext
        LogManager.logDebug("INPUT", "Starting all inputs (${entries.size} entries)")
        entries.forEach { entry ->
            try {
                // Check input's own network conditions (when/deny)
                if (!entry.config.enabled) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: input disabled")
                    return@forEach
                }
                if (ctx != null && !NetworkChecker.shouldEnable(ctx, entry.config.whenCondition, entry.config.deny)) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: network conditions not met")
                    return@forEach
                }
                // For link-based inputs, also check the link's conditions
                if (ctx != null && entry.config.isLinkBased && entry.config.linkId != null) {
                    val linkConfig = LinkManager.getLinkConfig(entry.config.linkId)
                    if (linkConfig != null && !NetworkChecker.shouldEnable(ctx, linkConfig.whenCondition, linkConfig.deny)) {
                        LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: link ${entry.config.linkId} network conditions not met")
                        return@forEach
                    }
                }
                if (!entry.input.isRunning()) {
                    entry.input.start()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Failed to start ${entry.config.name}: ${e.message}")
            }
        }
    }

    fun stopAll() {
        stopEntries(entries)
    }

    private fun stopEntries(targetEntries: List<InputEntry>) {
        targetEntries.forEach { entry ->
            try {
                entry.input.stop()
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping ${entry.config.name}: ${e.message}")
            }
        }
    }

    /**
     * 仅停止 link-based 输入源（MQTT/WS/TCP 订阅类）。
     * 网络真正断开时调用，HTTP Server 类输入不受影响。
     */
    fun stopAllLinkBased() {
        entries.forEach { entry ->
            if (!entry.config.isLinkBased) return@forEach
            try {
                if (entry.input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping link-based input on network loss: ${entry.config.name}")
                    entry.input.stop()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping ${entry.config.name}: ${e.message}")
            }
        }
    }

    /**
     * 停止所有 udp2raw 进程。
     * 网络丢失或网络类型切换时调用，使进程在下次 tick 重启时重新解析 DNS。
     */
    fun stopAllUdp2Raw() {
        entries.forEach { entry ->
            if (entry.input !is Udp2RawInput) return@forEach
            try {
                if (entry.input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping udp2raw on network change: ${entry.config.name}")
                    entry.input.stop()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping udp2raw ${entry.config.name}: ${e.message}")
            }
        }
    }

    fun clear() {
        generation.incrementAndGet()
        val oldEntries = entries
        entries = emptyList()
        linkInputConfigs = emptyList()
        notificationInputConfigs = emptyList()
        actionInputConfigs = emptyList()
        globalMessageListener = null
        stopEntries(oldEntries)
        inputPluginEngine?.unloadAll()
        inputPluginEngine = null
    }

    fun getInput(name: String, linkId: String? = null): InputSource? =
        entries.find {
            it.config.name == name &&
                !it.config.isSharedServer &&
                (linkId == null || it.config.linkId == linkId)
        }?.input

    fun getAllInputs(): Map<String, InputSource> =
        entries
            .filter { !it.config.isSharedServer }
            .associate { it.config.uniqueKey() to it.input }

    fun getInputState(name: String, linkId: String? = null): Boolean =
        entries.any {
            it.config.name == name &&
                !it.config.isSharedServer &&
                (linkId == null || it.config.linkId == linkId) &&
                it.input.isRunning()
        }

    /**
     * 查找指定名称的 link input 配置。
     * 供 GotifyIconEnricher 判断参数是 inputId 还是 linkId 时使用。
     */
    fun getLinkInputConfigByName(name: String): LinkInputConfig? =
        linkInputConfigs.firstOrNull { it.name == name }

    /**
     * 查找指定名称的 notification input 配置（供 IconUploadEnricher 读取 iconUpload 配置）。
     */
    fun getNotificationInputConfigByName(name: String): NotificationInputConfig? =
        notificationInputConfigs.firstOrNull { it.name == name }

    /**
     * 返回首个已启用且配置了 baseUrl 的 iconUpload 配置（供联系人头像上传复用）。
     */
    fun getDefaultIconUploadConfig(): info.loveyu.mfca.config.models.IconUploadConfig? =
        notificationInputConfigs.firstNotNullOfOrNull { cfg ->
            cfg.iconUpload?.takeIf { it.enabled && it.baseUrl.isNotBlank() }
        }

    /**
     * 查找指定名称的 action input 配置（供 ClipboardRelayEnricher 读取 relay 配置）。
     */
    fun getActionInputConfigByName(name: String): ActionInputConfig? =
        actionInputConfigs.firstOrNull { it.name == name }

    /** 获取当前输入插件引擎实例（供调试 API 查询统计与加载状态）。 */
    internal fun getInputPluginEngine(): PluginEngine? = inputPluginEngine

    /**
     * 权限授予后重启已启用的原生系统输入源（SMS/通话/基站/网络），使新权限立即生效而无需重启其他连接。
     */
    fun restartSystemInputs() {
        val sysEntries = entries.filter { it.input.inputType == InputType.system && it.config.enabled }
        if (sysEntries.isEmpty()) return
        sysEntries.forEach { entry ->
            try {
                entry.input.stop()
                entry.input.start()
                LogManager.logInfo("SYS_INPUT", "权限更新，已重启系统输入源: ${entry.config.name}")
            } catch (e: Exception) {
                LogManager.logWarn("SYS_INPUT", "重启系统输入源 ${entry.config.name} 失败: ${e.message}")
            }
        }
    }

    /**
     * 通过 DebugApi 或本地测试向指定输入源注入消息（经过前置插件链路，若配置了对应输入源）。
     */
    fun getInputPluginDispatcherForSource(sourceName: String): InputPluginDispatcher? {
        val cfg = info.loveyu.mfca.service.ForwardService.currentConfig ?: return null
        val pluginCfg =
            cfg.inputs.system.find { it.name == sourceName }?.plugins
                ?: cfg.inputs.appMonitor.find { it.name == sourceName }?.plugins
                ?: cfg.inputs.notification.find { it.name == sourceName }?.plugins
                ?: cfg.inputs.action.find { it.name == sourceName }?.plugins
                ?: cfg.inputs.http.find { it.name == sourceName }?.plugins
                ?: cfg.inputs.link.find { it.name == sourceName }?.plugins
        return createInputDispatcher(inputPluginEngine, pluginCfg)
    }

    /**
     * 获取指定 linkId 对应的 SharedHttpInput 的运行状态
     */
    fun getSharedHttpInputState(linkId: String): Boolean {
        return entries.any {
            it.config.isSharedServer && it.config.linkId == linkId && it.input.isRunning()
        }
    }

    /**
     * 获取指定 linkId 对应的 SharedHttpInput 的错误信息
     */
    fun getSharedHttpInputError(linkId: String): String? {
        return entries.find {
            it.config.isSharedServer && it.config.linkId == linkId
        }?.input?.getError()
    }

    private fun createLinkInput(config: LinkInputConfig, links: List<LinkConfig>): InputSource {
        val linkConfig = links.find { it.id == config.linkId }
        val linkType = linkConfig?.let { LinkType.fromDsn(it.dsn) } ?: LinkType.mqtt
        return when (linkType) {
            LinkType.mqtt -> MqttInput(config)
            LinkType.websocket -> WebSocketInput(config)
            else -> TcpInput(config)
        }
    }
}

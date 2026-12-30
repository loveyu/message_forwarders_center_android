package info.loveyu.mfca.m2m.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.ParcelFileDescriptor
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.ConcurrentHashMap

/**
 * 追踪当前最优物理网络（排除 VPN 自身），并在物理网络实质切换或同 Wi-Fi IP/网关变更时，
 * 防抖清理 mihomo 绑定在旧网卡上的历史活跃连接与 DNS 缓存，避免切网后假死卡顿。
 */
internal class MfcaM2mPhysicalNetworkTracker(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onUnderlyingNetworkChanged: (Network?) -> Unit,
) {
    @Volatile var currentNetwork: Network? = null
        private set

    private val registerLock = Any()
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    private val losingUntilMs = ConcurrentHashMap<Network, Long>()
    private val linkSignatures = ConcurrentHashMap<Network, String>()
    private val cleanupLock = Any()
    private var cleanupJob: Job? = null
    private val bindFailureGuard = BindFailureGuard()
    @Volatile private var hasObservedNetwork: Boolean = false

    fun register() {
        synchronized(registerLock) {
            if (callback != null) return
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request =
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()

            val initial = selectBestPhysicalNetwork(cm)
            currentNetwork = initial
            if (initial != null) {
                hasObservedNetwork = true
                runCatching { cm.getLinkProperties(initial) }.getOrNull()?.let { lp ->
                    linkSignatures[initial] = formatLinkSignature(lp)
                }
            }

            val cb =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        synchronized(registerLock) {
                            if (callback !== this) return
                            losingUntilMs.remove(network)
                        }
                        refreshSelection(this, cm, reason = "available")
                    }

                    override fun onLosing(network: Network, maxMsToLive: Int) {
                        val ttlMs = maxMsToLive.toLong().coerceAtLeast(1_000L)
                        synchronized(registerLock) {
                            if (callback !== this) return
                            losingUntilMs[network] = MonotonicClock.elapsedRealtimeMs() + ttlMs
                        }
                        refreshSelection(this, cm, reason = "losing")
                    }

                    override fun onLost(network: Network) {
                        synchronized(registerLock) {
                            if (callback !== this) return
                            losingUntilMs.remove(network)
                            linkSignatures.remove(network)
                        }
                        refreshSelection(this, cm, reason = "lost")
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        refreshSelection(this, cm, reason = "capabilities")
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        val newSig = formatLinkSignature(linkProperties)
                        var linkChanged = false
                        synchronized(registerLock) {
                            if (callback !== this) return
                            val prevSig = linkSignatures.put(network, newSig)
                            if (prevSig != null && prevSig != newSig && network == currentNetwork) {
                                linkChanged = true
                                LogManager.logInfo(
                                    "VPN",
                                    "Physical network link changed on $network, scheduling connection/DNS cleanup",
                                )
                                scheduleConnectionCleanup("link_properties_changed")
                            }
                        }
                        if (linkChanged) {
                            NetworkChecker.invalidateCache()
                            ForwardService.triggerTick()
                        }
                    }
                }

            runCatching {
                callback = cb
                cm.registerNetworkCallback(request, cb)
            }.onFailure { e ->
                callback = null
                LogManager.logWarn("VPN", "Failed to register physical network callback: ${e.message}")
            }
        }
    }

    /** 优先将出站 socket 绑定到当前最优物理网络，失败时短暂退避并回退 VpnService.protect(fd)。 */
    fun bindSocketOrFallback(fd: Int, fallbackProtect: (Int) -> Boolean): Boolean {
        val net = currentNetwork
        if (net != null && !bindFailureGuard.isBackedOff(net, MonotonicClock.elapsedRealtimeMs())) {
            try {
                ParcelFileDescriptor.fromFd(fd).use { pfd ->
                    net.bindSocket(pfd.fileDescriptor)
                }
                bindFailureGuard.onSuccess(net)
                return true
            } catch (e: Exception) {
                val shouldWarn = bindFailureGuard.onFailure(net, MonotonicClock.elapsedRealtimeMs())
                val msg = "Network.bindSocket failed: ${e.message}, falling back to VpnService.protect()"
                if (shouldWarn) {
                    LogManager.logWarn("VPN", msg)
                } else {
                    LogManager.logDebug("VPN", msg)
                }
            }
        }
        return fallbackProtect(fd)
    }

    fun unregister() {
        synchronized(registerLock) {
            cancelPendingCleanup()
            val cb = callback
            callback = null
            currentNetwork = null
            hasObservedNetwork = false
            losingUntilMs.clear()
            linkSignatures.clear()
            bindFailureGuard.reset()
            if (cb != null) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                runCatching { cm.unregisterNetworkCallback(cb) }
            }
        }
    }

    private fun refreshSelection(
        owner: ConnectivityManager.NetworkCallback,
        cm: ConnectivityManager,
        reason: String,
    ) {
        var switchedTo: Network? = null
        var changed = false
        synchronized(registerLock) {
            if (callback !== owner) return
            val prev = currentNetwork
            val next = selectBestPhysicalNetwork(cm)
            if (next == prev) return

            currentNetwork = next
            bindFailureGuard.reset()
            switchedTo = next
            changed = true

            if (next != null) {
                val shouldCleanup = hasObservedNetwork
                hasObservedNetwork = true
                if (shouldCleanup) {
                    LogManager.logInfo(
                        "VPN",
                        "Physical network switched ($reason): $prev -> $next, scheduling connection/DNS cleanup",
                    )
                    scheduleConnectionCleanup("network_switched:$reason")
                }
            } else {
                LogManager.logWarn("VPN", "Physical network unavailable ($reason), previous=$prev")
            }
        }
        if (changed) {
            onUnderlyingNetworkChanged(switchedTo)
            NetworkChecker.invalidateCache()
            ForwardService.triggerTick()
        }
    }

    private fun scheduleConnectionCleanup(reason: String) {
        synchronized(cleanupLock) {
            cleanupJob?.cancel()
            cleanupJob =
                scope.launch {
                    delay(CLEANUP_DEBOUNCE_MS)
                    if (!M2mManager.isApiReady()) return@launch
                    val closed = M2mManager.closeAllConnections()
                    val flushed = M2mManager.flushDnsCache()
                    LogManager.logInfo(
                        "VPN",
                        "Network change cleanup ($reason): closeConnections=${closed.isSuccess}, flushDns=${flushed.isSuccess}",
                    )
                }
        }
    }

    private fun cancelPendingCleanup() {
        synchronized(cleanupLock) {
            cleanupJob?.cancel()
            cleanupJob = null
        }
    }

    private fun selectBestPhysicalNetwork(cm: ConnectivityManager): Network? {
        val nowMs = MonotonicClock.elapsedRealtimeMs()
        @Suppress("DEPRECATION")
        val allNetworks = cm.allNetworks
        if (allNetworks.isEmpty()) return null

        val active = cm.activeNetwork
        var bestNetwork: Network? = null
        var bestScore = Int.MIN_VALUE

        for (net in allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            ) {
                continue
            }
            val transportRank = resolveTransportRank(caps)
            val foreground = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val losing = (losingUntilMs[net] ?: 0L) > nowMs
            val isDefaultBonus = if (net == active) 1 else 0
            val score = scorePhysicalNetwork(transportRank, validated, losing, foreground) + isDefaultBonus
            if (score > bestScore) {
                bestScore = score
                bestNetwork = net
            }
        }
        return bestNetwork
    }

    companion object {
        private const val CLEANUP_DEBOUNCE_MS = 500L
        internal const val BIND_FAILURE_COOLDOWN_MS = 5_000L
        internal const val BIND_WARN_THROTTLE_MS = 30_000L

        internal const val TRANSPORT_RANK_ETHERNET = 3
        internal const val TRANSPORT_RANK_WIFI = 2
        internal const val TRANSPORT_RANK_CELLULAR = 1
        internal const val TRANSPORT_RANK_OTHER = 0

        /**
         * 物理网络综合评分：
         * - NET_CAPABILITY_VALIDATED 权重最高（+100），杜绝无外网/门户/地铁假信号 Wi-Fi 压过可用 4G/5G；
         * - 正在掉线（onLosing）施加重罚（-50），提前切离弱信号网卡；
         * - 同等验证状态下按 以太网 > Wi-Fi > 蜂窝 排序。
         */
        internal fun scorePhysicalNetwork(
            transportRank: Int,
            validated: Boolean,
            losing: Boolean,
            foreground: Boolean = true,
        ): Int {
            val foregroundBonus = if (foreground) 200 else 0
            val validatedBonus = if (validated) 100 else 0
            val losingPenalty = if (losing) 50 else 0
            return foregroundBonus + validatedBonus - losingPenalty + transportRank * 2
        }

        internal fun resolveTransportRank(caps: NetworkCapabilities): Int =
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TRANSPORT_RANK_ETHERNET
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TRANSPORT_RANK_WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TRANSPORT_RANK_CELLULAR
                else -> TRANSPORT_RANK_OTHER
            }

        internal fun formatLinkSignature(linkProperties: LinkProperties): String {
            val ipv4Addrs =
                linkProperties.linkAddresses
                    .mapNotNull { it.address as? Inet4Address }
                    .filterNot { it.isLoopbackAddress }
                    .mapNotNull { it.hostAddress }
            val ipv4Gateways =
                linkProperties.routes
                    .mapNotNull { it.gateway as? Inet4Address }
                    .filterNot { it.isLoopbackAddress }
                    .mapNotNull { it.hostAddress }
            val ipv6Gateways =
                linkProperties.routes
                    .mapNotNull { it.gateway as? Inet6Address }
                    .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
                    .mapNotNull { it.hostAddress?.substringBefore('%') }
            return buildLinkSignature(linkProperties.interfaceName, ipv4Addrs, ipv4Gateways, ipv6Gateways)
        }

        /**
         * 生成稳定链路签名：优先仅追踪 IPv4 地址与网关，避免 Android IPv6 临时隐私地址
         * （RFC 4941）日常轮换触发误清理；仅在纯 IPv6 无 IPv4 网络下回退追踪非链路本地 IPv6 网关。
         */
        internal fun buildLinkSignature(
            interfaceName: String?,
            ipv4Addrs: List<String>,
            ipv4Gateways: List<String>,
            ipv6Gateways: List<String>,
        ): String {
            val v4a = ipv4Addrs.distinct().sorted().joinToString(",")
            val v4g = ipv4Gateways.distinct().sorted().joinToString(",")
            val v6g = if (v4a.isEmpty() && v4g.isEmpty()) ipv6Gateways.distinct().sorted().joinToString(",") else ""
            return "${interfaceName.orEmpty()}|$v4a|$v4g|$v6g"
        }
    }

    /**
     * 切网瞬态下同一 Network 连续 bindSocket 失败（如 EPERM）的冷却与告警节流保护：
     * 冷却窗口内直接回退 VpnService.protect()，避免并发连接反复触发无效 syscall 与 WARN 刷屏。
     */
    internal class BindFailureGuard(
        private val cooldownMs: Long = BIND_FAILURE_COOLDOWN_MS,
        private val warnThrottleMs: Long = BIND_WARN_THROTTLE_MS,
    ) {
        private var failedNetwork: Any? = null
        private var failedUntilMs: Long = 0L
        private var lastWarnNetwork: Any? = null
        private var lastWarnAtMs: Long = 0L

        @Synchronized
        fun isBackedOff(network: Any, nowMs: Long): Boolean = network == failedNetwork && nowMs < failedUntilMs

        @Synchronized
        fun onSuccess(network: Any) {
            if (network == failedNetwork) {
                failedNetwork = null
                failedUntilMs = 0L
            }
        }

        /** 记录失败并返回是否应输出 WARN 级别告警。 */
        @Synchronized
        fun onFailure(network: Any, nowMs: Long): Boolean {
            failedNetwork = network
            failedUntilMs = nowMs + cooldownMs
            val shouldWarn = network != lastWarnNetwork || nowMs - lastWarnAtMs >= warnThrottleMs
            if (shouldWarn) {
                lastWarnNetwork = network
                lastWarnAtMs = nowMs
            }
            return shouldWarn
        }

        @Synchronized
        fun reset() {
            failedNetwork = null
            failedUntilMs = 0L
            lastWarnNetwork = null
            lastWarnAtMs = 0L
        }
    }
}

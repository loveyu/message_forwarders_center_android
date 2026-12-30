package info.loveyu.mfca.util.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

/**
 * 标准化 WiFi 网络事件。
 */
data class WifiEvent(
    val event: String,
    val ssid: String?,
    val bssid: String?,
    val ip: String?,
    val validated: Boolean,
    val captivePortal: Boolean,
    val networkHandle: Long,
    val timestamp: Long = System.currentTimeMillis(),
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("event", event)
            put("ssid", ssid ?: JSONObject.NULL)
            put("bssid", bssid ?: JSONObject.NULL)
            put("ip", ip ?: JSONObject.NULL)
            put("validated", validated)
            put("captivePortal", captivePortal)
            put("networkHandle", networkHandle)
            put("timestamp", timestamp)
        }

    fun toJsonString(): String = toJsonObject().toString()
}

/**
 * 独立 WiFi 事件监听器。
 *
 * 与现有 [info.loveyu.mfca.link.LinkNetworkMonitor] 解耦，使用 `NetworkRequest(TRANSPORT_WIFI)`
 * 监听尚未通过二次认证（非默认路由）的 WiFi 网络生命周期，覆盖：
 * `wifi_available`、`wifi_lost`、`wifi_bssid_changed`、`wifi_captive_portal`、`wifi_validated`。
 */
internal object WifiEventMonitor {
    private const val TAG = "SCRIPT"
    private const val DEBOUNCE_WINDOW_MS = 2_000L

    private val lifecycleLock = Any()
    @Volatile private var connectivityManager: ConnectivityManager? = null
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var listener: ((WifiEvent) -> Unit)? = null

    private data class NetworkState(
        val ssid: String?,
        val bssid: String?,
        val validated: Boolean,
        val captivePortal: Boolean,
        val emittedValidated: Boolean = false,
        val emittedCaptivePortal: Boolean = false,
    )

    private val activeNetworks = ConcurrentHashMap<Long, Network>()
    private val lastSignatures = ConcurrentHashMap<Long, Pair<String, Long>>()
    private val lastNetworkStates = ConcurrentHashMap<Long, NetworkState>()

    @Volatile
    private var lastEvent: WifiEvent? = null

    /** 启动监听；重复调用会先清理旧回调。 */
    fun start(
        context: Context,
        onEvent: (WifiEvent) -> Unit,
    ) {
        synchronized(lifecycleLock) {
            stopLocked()
            val appCtx = context.applicationContext
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            listener = onEvent
            connectivityManager = cm

            val request =
                NetworkRequest
                    .Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()

            val cb =
                object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                    override fun onAvailable(network: Network) {
                        if (callback !== this) return
                        activeNetworks[network.networkHandle] = network
                        NetworkChecker.invalidateCache()
                        val caps = cm.getNetworkCapabilities(network)
                        val event = buildEvent(appCtx, cm, network, caps, "wifi_available")
                        lastNetworkStates[network.networkHandle] =
                            NetworkState(event.ssid, event.bssid, event.validated, event.captivePortal)
                        emitIfNeeded(event)
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) {
                        if (callback !== this) return
                        val handle = network.networkHandle
                        activeNetworks[handle] = network
                        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        val captivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                        val (currentSsid, currentBssid) = readWifiIdentity(appCtx, caps)

                        val prevState = lastNetworkStates[handle]
                        val effectiveSsid = currentSsid ?: prevState?.ssid
                        val effectiveBssid = currentBssid ?: prevState?.bssid
                        val identityOrCapsChanged =
                            prevState == null ||
                                prevState.ssid != effectiveSsid ||
                                prevState.bssid != effectiveBssid ||
                                prevState.validated != validated ||
                                prevState.captivePortal != captivePortal

                        // 仅在 SSID / BSSID / 连通性验证 / Portal 状态实际变化时失效缓存，避免 RSSI 抖动或瞬态空 WifiInfo 击穿缓存
                        if (identityOrCapsChanged) {
                            NetworkChecker.invalidateCache()
                        }

                        val previousBssid = prevState?.bssid
                        val shouldEmitPortal = captivePortal && prevState?.emittedCaptivePortal != true
                        val shouldEmitBssid =
                            previousBssid != null && currentBssid != null && previousBssid != currentBssid
                        val shouldEmitValidated = validated && prevState?.emittedValidated != true

                        lastNetworkStates[handle] =
                            NetworkState(
                                ssid = effectiveSsid,
                                bssid = effectiveBssid,
                                validated = validated,
                                captivePortal = captivePortal,
                                emittedValidated = validated && (prevState?.emittedValidated == true || shouldEmitValidated),
                                emittedCaptivePortal =
                                    captivePortal && (prevState?.emittedCaptivePortal == true || shouldEmitPortal),
                            )
                        // 按独立分支顺序派发多个同时发生的事件，避免单一 when 吞掉 bssid_changed 或 validated
                        if (shouldEmitPortal) {
                            emitIfNeeded(buildEvent(appCtx, cm, network, caps, "wifi_captive_portal"))
                        }
                        if (shouldEmitBssid) {
                            emitIfNeeded(buildEvent(appCtx, cm, network, caps, "wifi_bssid_changed"))
                        }
                        if (shouldEmitValidated) {
                            emitIfNeeded(buildEvent(appCtx, cm, network, caps, "wifi_validated"))
                        }
                    }

                    override fun onLost(network: Network) {
                        if (callback !== this) return
                        val handle = network.networkHandle
                        activeNetworks.remove(handle)
                        lastSignatures.remove(handle)
                        val prevState = lastNetworkStates.remove(handle)
                        NetworkChecker.invalidateCache()
                        val event =
                            WifiEvent(
                                event = "wifi_lost",
                                ssid = prevState?.ssid ?: lastEvent?.takeIf { it.networkHandle == handle }?.ssid,
                                bssid = prevState?.bssid ?: lastEvent?.takeIf { it.networkHandle == handle }?.bssid,
                                ip = null,
                                validated = false,
                                captivePortal = false,
                                networkHandle = handle,
                            )
                        emitIfNeeded(event, bypassSignatureDedup = true)
                    }
                }

            try {
                // 先设置 callback 再注册，确保立即到达的 onAvailable 回调不会因 callback == null 被误跳过
                callback = cb
                cm.registerNetworkCallback(request, cb)
                LogManager.logInfo(TAG, "WifiEventMonitor started")
            } catch (e: Exception) {
                callback = null
                LogManager.logWarn(TAG, "WifiEventMonitor register failed: ${e.message}")
            }
        }
    }

    /** 停止监听并清理活跃网络句柄映射。 */
    fun stop() {
        synchronized(lifecycleLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val cb = callback
        callback = null
        if (cb != null) {
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        connectivityManager = null
        listener = null
        activeNetworks.clear()
        lastSignatures.clear()
        lastNetworkStates.clear()
    }

    /** 按 `networkHandle` 查找当前活跃的 WiFi [Network] 实例。 */
    fun getNetwork(networkHandle: Long): Network? = activeNetworks[networkHandle]

    /** 获取当前最近一次捕获的 WiFi 状态（无缓存时尝试从活跃网络构建）。 */
    fun getCurrentWifi(context: Context): WifiEvent? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val entry = activeNetworks.entries.firstOrNull()
        if (cm != null && entry != null) {
            val caps = cm.getNetworkCapabilities(entry.value)
            return buildEvent(context.applicationContext, cm, entry.value, caps, "snapshot")
        }
        return lastEvent
    }

    /** 获取最近一次派发的 WiFi 事件。 */
    fun getLastEvent(): WifiEvent? = lastEvent

    // ── Helpers ──

    private fun buildEvent(
        context: Context,
        cm: ConnectivityManager,
        network: Network,
        caps: NetworkCapabilities?,
        eventType: String,
    ): WifiEvent {
        val lp: LinkProperties? = cm.getLinkProperties(network)
        val ipv4 =
            lp
                ?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull()
                ?.hostAddress
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val captivePortal = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        val (ssid, bssid) = readWifiIdentity(context, caps)
        return WifiEvent(
            event = eventType,
            ssid = ssid,
            bssid = bssid,
            ip = ipv4,
            validated = validated,
            captivePortal = captivePortal,
            networkHandle = network.networkHandle,
        )
    }

    /**
     * 直接从目标 WiFi 的 NetworkCapabilities.transportInfo 读取 SSID/BSSID，
     * 避免 Captive Portal 期间系统 activeNetwork 仍为蜂窝网络时读到 null。
     */
    private fun readWifiIdentity(
        context: Context,
        caps: NetworkCapabilities?,
    ): Pair<String?, String?> {
        return try {
            val transportWifi = caps?.transportInfo as? WifiInfo
            val transportSsid = NetworkChecker.normalizeSsid(transportWifi?.ssid)
            val transportBssid = NetworkChecker.normalizeBssid(transportWifi?.bssid)
            if (transportSsid != null && transportBssid != null) {
                return transportSsid to transportBssid
            }
            // 仅在 transportInfo 缺失 SSID 或 BSSID 时惰性回退到 WifiManager IPC
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val fallbackWifi = wm?.connectionInfo
            val ssid = transportSsid ?: NetworkChecker.normalizeSsid(fallbackWifi?.ssid)
            val bssid = transportBssid ?: NetworkChecker.normalizeBssid(fallbackWifi?.bssid)
            ssid to bssid
        } catch (_: SecurityException) {
            null to null
        }
    }

    private fun emitIfNeeded(
        event: WifiEvent,
        bypassSignatureDedup: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        val signature = "${event.event}|${event.bssid.orEmpty()}|${event.validated}|${event.captivePortal}"
        if (!bypassSignatureDedup) {
            val prev = lastSignatures[event.networkHandle]
            if (prev != null && prev.first == signature && now - prev.second < DEBOUNCE_WINDOW_MS) {
                return
            }
            lastSignatures[event.networkHandle] = signature to now
        }
        lastEvent = event
        LogManager.logDebug(
            TAG,
            "WiFi event=${event.event} ssid=${event.ssid ?: "unknown"} portal=${event.captivePortal} validated=${event.validated}",
        )
        listener?.invoke(event)
    }
}

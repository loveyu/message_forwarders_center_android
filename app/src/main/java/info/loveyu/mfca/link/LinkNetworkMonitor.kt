package info.loveyu.mfca.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.service.refreshStats
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class LinkNetworkMonitor(
    private val onResetAllFailureCounts: () -> Unit,
    private val onDisconnectAll: () -> Unit,
    private val onCheckAllLinkConditions: () -> Unit,
    private val onTriggerMqttKeepAliveProbe: (String) -> Unit,
    private val isInitialized: () -> Boolean,
    private val onRunAsync: (() -> Unit) -> Unit,
) {
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var isNetworkAvailable = false
    @Volatile
    var currentNetworkType = LinkManager.NetworkType.UNKNOWN
    @Volatile
    private var lastNetworkTypeUpdateTime = 0L
    @Volatile
    private var lastTransportType = LinkManager.NetworkType.UNKNOWN
    @Volatile
    private var lastWifiBssid: String? = null

    private val _networkStateVersion = MutableStateFlow(0)
    val networkStateVersion: StateFlow<Int> = _networkStateVersion.asStateFlow()

    fun signalStateChange() {
        _networkStateVersion.value++
    }

    fun startMonitoring(ctx: Context) {
        unregisterCallback(ctx)
        val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val transport = resolveTransportType(connectivityManager.getNetworkCapabilities(network))
                LogManager.logInfo("LINK", "Network available (net=$network, type=$transport)")
                isNetworkAvailable = true
                onResetAllFailureCounts()
                NetworkChecker.invalidateCache()
                lastWifiBssid = NetworkChecker.getCurrentBssid(ctx)
                updateNetworkType(ctx)
                ForwardService.triggerTick()
            }

            override fun onLost(network: Network) {
                NetworkChecker.invalidateCache()
                onResetAllFailureCounts()

                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val hasNetwork = cm.activeNetwork != null
                LogManager.logWarn("LINK", "Network lost (net=$network, active=$hasNetwork)")
                isNetworkAvailable = hasNetwork

                if (!hasNetwork && isInitialized()) {
                    // 避免在系统共享的 ConnectivityThread 上同步断连或停输入阻塞回调队列
                    onRunAsync {
                        onDisconnectAll()
                        InputManager.stopAllLinkBased()
                        InputManager.stopAllUdp2Raw()
                    }
                }

                if (!hasNetwork) {
                    lastWifiBssid = null
                }
                updateNetworkType(ctx)
                ForwardService.triggerTick()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val previousBssid = lastWifiBssid
                val previousSsid = if (previousBssid != null) NetworkChecker.getCurrentSsid(ctx) else null

                NetworkChecker.invalidateCache()

                val newType = resolveTransportType(networkCapabilities)
                val newBssid = if (newType == LinkManager.NetworkType.WIFI) NetworkChecker.getCurrentBssid(ctx) else null
                val newSsid = if (newType == LinkManager.NetworkType.WIFI) NetworkChecker.getCurrentSsid(ctx) else null
                val bssidChanged = newType == LinkManager.NetworkType.WIFI &&
                    previousBssid != null &&
                    newBssid != null &&
                    previousBssid != newBssid
                lastWifiBssid = newBssid

                if (bssidChanged) {
                    LogManager.logInfo("LINK", "WiFi BSSID changed: ${previousBssid} -> ${newBssid} (ssid=${newSsid ?: previousSsid ?: "unknown"})")
                    onTriggerMqttKeepAliveProbe("bssid_changed")
                    ForwardService.triggerTick()
                }

                if (newType == lastTransportType) return
                LogManager.logDebug("LINK", "Transport changed: $lastTransportType -> $newType")
                lastTransportType = newType
                onResetAllFailureCounts()
                onRunAsync { InputManager.stopAllUdp2Raw() }
                updateNetworkType(ctx)
                ForwardService.triggerTick()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                NetworkChecker.invalidateCache()
            }
        }

        try {
            // 仅监听系统默认路由网络，避免休眠期非默认/探测网络反复拉起释放造成假抖动刷屏
            connectivityManager.registerDefaultNetworkCallback(networkCallback!!)
            val activeNetwork = connectivityManager.activeNetwork
            isNetworkAvailable = activeNetwork != null
            lastWifiBssid = NetworkChecker.getCurrentBssid(ctx)
            updateNetworkType(ctx)
        } catch (e: Exception) {
            LogManager.logError("LINK", "Failed to register default network callback: ${e.message}")
        }
    }

    private fun resolveTransportType(capabilities: NetworkCapabilities?): LinkManager.NetworkType {
        if (capabilities == null) return LinkManager.NetworkType.UNKNOWN
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkManager.NetworkType.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkManager.NetworkType.MOBILE
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkManager.NetworkType.ETHERNET
            else -> LinkManager.NetworkType.UNKNOWN
        }
    }

    fun updateNetworkType(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastNetworkTypeUpdateTime < 1_000L) return
        lastNetworkTypeUpdateTime = now

        val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork
        val capabilities = network?.let { connectivityManager.getNetworkCapabilities(it) }

        currentNetworkType = if (capabilities != null) {
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkManager.NetworkType.WIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkManager.NetworkType.MOBILE
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkManager.NetworkType.ETHERNET
                else -> LinkManager.NetworkType.UNKNOWN
            }
        } else {
            LinkManager.NetworkType.UNKNOWN
        }
        lastTransportType = currentNetworkType
        lastWifiBssid = if (currentNetworkType == LinkManager.NetworkType.WIFI) NetworkChecker.getCurrentBssid(ctx) else null

        LogManager.logDebug("LINK", "Network type: $currentNetworkType")
        LogManager.logDebug("NETWORK", NetworkChecker.getDetailedNetworkInfo(ctx))

        _networkStateVersion.value++

        ForwardService.refreshStats()

        if (!isInitialized()) return

        // 将阻塞式断连/重连移出 Android 系统 ConnectivityThread
        networkActionExecutor.execute {
            try {
                if (network == null) {
                    onDisconnectAll()
                    return@execute
                }
                onCheckAllLinkConditions()
                InputManager.checkAllInputConditions()
            } catch (e: Exception) {
                LogManager.logWarn("LINK", "Async network condition check error: ${e.message}")
            }
        }
    }

    private val networkActionExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "link-net-monitor").apply { isDaemon = true }
        }

    fun unregisterCallback(ctx: Context) {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        networkCallback = null
    }
}

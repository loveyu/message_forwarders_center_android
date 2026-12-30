package info.loveyu.mfca.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.output.http.HttpOutput
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.service.refreshStats
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class LinkNetworkMonitor(
    private val onResetAllFailureCounts: () -> Unit,
    private val onDisconnectAll: () -> Unit,
    private val onCheckAllLinkConditions: () -> Unit,
    private val onTriggerMqttKeepAliveProbe: (String) -> Unit,
    private val onReconnectActiveLinks: () -> Unit = {},
    private val isInitialized: () -> Boolean,
    private val onRunAsync: (() -> Unit) -> Unit,
) {
    companion object {
        /**
         * 判断 onAvailable 回调是否代表真实底层物理网络切换（用于决定是否停 udp2raw 与重连活跃长连接）。
         * 仅在物理网络句柄或传输类型发生变化时返回 true，避免 VPN TUN 启停导致的假切网误拆连接。
         */
        internal fun shouldReconnectOnAvailable(
            prevPhysicalHandle: Long?,
            newPhysicalHandle: Long?,
            prevTransport: LinkManager.NetworkType,
            newTransport: LinkManager.NetworkType,
        ): Boolean {
            val switchedPhysicalHandle =
                prevPhysicalHandle != null && newPhysicalHandle != null && prevPhysicalHandle != newPhysicalHandle
            val switchedTransport =
                prevTransport != LinkManager.NetworkType.UNKNOWN &&
                    newTransport != LinkManager.NetworkType.UNKNOWN &&
                    prevTransport != newTransport
            return switchedPhysicalHandle || switchedTransport
        }
    }

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkEventEpoch = AtomicLong(0L)
    private val pendingReconnectActiveLinks = java.util.concurrent.atomic.AtomicBoolean(false)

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

    @Volatile
    private var lastActiveNetworkHandle: Long? = null

    @Volatile
    private var lastIpv4Signature: String? = null

    private val _networkStateVersion = MutableStateFlow(0)
    val networkStateVersion: StateFlow<Int> = _networkStateVersion.asStateFlow()

    fun signalStateChange() {
        _networkStateVersion.update { it + 1 }
    }

    fun startMonitoring(ctx: Context) {
        unregisterCallback(ctx)
        val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val callback =
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    if (networkCallback !== this) return
                    val eventEpoch = networkEventEpoch.incrementAndGet()
                    val (physicalNet, effectiveCaps) = NetworkChecker.resolveEffectivePhysicalNetwork(connectivityManager)
                    val isVpnCallback =
                        connectivityManager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    val caps = effectiveCaps ?: connectivityManager.getNetworkCapabilities(network)
                    val transport = resolveTransportType(caps)
                    val isPhysicalResolved =
                        effectiveCaps != null && !effectiveCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val effectiveHandle =
                        when {
                            isPhysicalResolved -> physicalNet?.networkHandle
                            isVpnCallback -> lastActiveNetworkHandle
                            else -> network.networkHandle
                        }
                    val shouldReconnect =
                        shouldReconnectOnAvailable(
                            prevPhysicalHandle = lastActiveNetworkHandle,
                            newPhysicalHandle = effectiveHandle,
                            prevTransport = lastTransportType,
                            newTransport = transport,
                        )
                    if (effectiveHandle != null) {
                        lastActiveNetworkHandle = effectiveHandle
                    }
                    LogManager.logInfo("LINK", "Network available (net=$network, vpn=$isVpnCallback, type=$transport, switched=$shouldReconnect)")
                    isNetworkAvailable = true
                    onResetAllFailureCounts()
                    NetworkChecker.invalidateCache()
                    lastWifiBssid = if (transport == LinkManager.NetworkType.WIFI) extractWifiBssid(ctx, caps) else null
                    updateNetworkType(
                        ctx = ctx,
                        eventEpoch = eventEpoch,
                        force = true,
                        evictHttpPool = !isVpnCallback || shouldReconnect,
                        stopUdp2Raw = shouldReconnect,
                        reconnectActiveLinks = shouldReconnect,
                    )
                    ForwardService.triggerTick()
                }

                override fun onLost(network: Network) {
                    if (networkCallback !== this) return
                    val eventEpoch = networkEventEpoch.incrementAndGet()
                    NetworkChecker.invalidateCache()
                    onResetAllFailureCounts()

                    val hasNetwork = connectivityManager.activeNetwork != null
                    isNetworkAvailable = hasNetwork
                    var switchedOnLost = false
                    if (!hasNetwork) {
                        lastWifiBssid = null
                        lastActiveNetworkHandle = null
                        lastIpv4Signature = null
                        LogManager.logWarn("LINK", "Network lost (net=$network, active=false)")
                    } else {
                        // 仍有活跃网络时核对物理句柄与传输是否已切换（如 WiFi 断开时系统已切到蜂窝），
                        // 避免更新缓存后吞掉紧随其后的 onAvailable 切网事件；VPN 断开且物理网未变则不触发重连。
                        val (physicalNet, physicalCaps) =
                            NetworkChecker.resolveEffectivePhysicalNetwork(connectivityManager)
                        val isPhysicalResolved =
                            physicalCaps != null && !physicalCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        val newHandle = if (isPhysicalResolved) physicalNet?.networkHandle else null
                        val newTransport = resolveTransportType(physicalCaps)
                        switchedOnLost =
                            shouldReconnectOnAvailable(
                                prevPhysicalHandle = lastActiveNetworkHandle,
                                newPhysicalHandle = newHandle,
                                prevTransport = lastTransportType,
                                newTransport = newTransport,
                            )
                        if (newHandle != null) {
                            lastActiveNetworkHandle = newHandle
                        }
                        if (switchedOnLost) {
                            LogManager.logInfo("LINK", "Network lost (net=$network, active=true, switched=true)")
                        } else {
                            // VPN TUN 销毁等非物理切网回调不产生 WARN 噪声
                            LogManager.logDebug("LINK", "Network lost (net=$network, active=true, switched=false)")
                        }
                    }
                    // 断连清理由 updateNetworkType 在单队列中按 epoch 复核后执行一次，避免双投递与复网竞态
                    updateNetworkType(
                        ctx = ctx,
                        eventEpoch = eventEpoch,
                        force = true,
                        evictHttpPool = true,
                        stopUdp2Raw = switchedOnLost,
                        reconnectActiveLinks = switchedOnLost,
                    )
                    ForwardService.triggerTick()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCallback !== this) return
                    val (resolvedPhysicalNet, effectiveCaps) =
                        if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            val pair = NetworkChecker.resolveEffectivePhysicalNetwork(connectivityManager)
                            pair.first to (pair.second ?: networkCapabilities)
                        } else {
                            network to networkCapabilities
                        }
                    val isPhysicalResolved =
                        effectiveCaps != null && !effectiveCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val prevHandle = lastActiveNetworkHandle
                    val newPhysicalHandle = if (isPhysicalResolved) resolvedPhysicalNet?.networkHandle else null
                    val handleSwitched =
                        newPhysicalHandle != null && prevHandle != null && prevHandle != newPhysicalHandle
                    if (newPhysicalHandle != null) {
                        lastActiveNetworkHandle = newPhysicalHandle
                    }
                    val newType = resolveTransportType(effectiveCaps)
                    val previousBssid = lastWifiBssid
                    val newBssid =
                        if (newType == LinkManager.NetworkType.WIFI) {
                            extractWifiBssid(ctx, effectiveCaps)
                        } else {
                            null
                        }
                    val newSsid =
                        if (newType == LinkManager.NetworkType.WIFI) {
                            extractWifiSsid(ctx, effectiveCaps)
                        } else {
                            null
                        }
                    val bssidChanged =
                        newType == LinkManager.NetworkType.WIFI &&
                            previousBssid != null &&
                            newBssid != null &&
                            previousBssid != newBssid
                    if (newType != LinkManager.NetworkType.WIFI) {
                        lastWifiBssid = null
                    } else if (newBssid != null) {
                        lastWifiBssid = newBssid
                    }

                    if (bssidChanged) {
                        NetworkChecker.invalidateCache()
                        LogManager.logInfo(
                            "LINK",
                            "WiFi BSSID changed: $previousBssid -> $newBssid (ssid=${newSsid ?: "unknown"})",
                        )
                        onRunAsync {
                            HttpOutput.evictIdleConnections()
                            onTriggerMqttKeepAliveProbe("bssid_changed")
                        }
                        ForwardService.triggerTick()
                    }

                    // 仅在传输类型变化或底层物理网络句柄切换时刷新，避免 RSSI 抖动击穿缓存并在系统回调线程做同步 IPC
                    if (newType == lastTransportType && !handleSwitched) return
                    val eventEpoch = networkEventEpoch.incrementAndGet()
                    NetworkChecker.invalidateCache()
                    LogManager.logDebug(
                        "LINK",
                        "Network changed in capabilities: transport $lastTransportType -> $newType, handleSwitched=$handleSwitched",
                    )
                    lastTransportType = newType
                    onResetAllFailureCounts()
                    updateNetworkType(
                        ctx = ctx,
                        eventEpoch = eventEpoch,
                        force = true,
                        evictHttpPool = true,
                        stopUdp2Raw = true,
                        reconnectActiveLinks = true,
                    )
                    ForwardService.triggerTick()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                    if (networkCallback !== this) return
                    // 忽略 VPN 虚拟网卡（如 tun0 172.19.0.1）的属性变化，避免污染物理 IPv4 签名与误触发缓存失效
                    if (connectivityManager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                        return
                    }
                    // 仅当 IPv4 地址签名变化时刷新缓存并触发 tick，忽略 IPv6 隐私地址轮换抖动
                    val sig =
                        linkProperties.linkAddresses
                            .asSequence()
                            .mapNotNull { it.address as? java.net.Inet4Address }
                            .mapNotNull { it.hostAddress }
                            .sorted()
                            .joinToString(",")
                    if (sig == lastIpv4Signature) return
                    lastIpv4Signature = sig
                    NetworkChecker.invalidateCache()
                    _networkStateVersion.update { it + 1 }
                    onRunAsync {
                        HttpOutput.evictIdleConnections()
                        ForwardService.refreshStats()
                    }
                    ForwardService.triggerTick()
                }
            }
        networkCallback = callback

        try {
            // 仅监听系统默认路由网络，避免休眠期非默认/探测网络反复拉起释放造成假抖动刷屏
            connectivityManager.registerDefaultNetworkCallback(callback)
            val activeNetwork = connectivityManager.activeNetwork
            isNetworkAvailable = activeNetwork != null
            val (physicalNet, activeCaps) = NetworkChecker.resolveEffectivePhysicalNetwork(connectivityManager)
            lastActiveNetworkHandle = physicalNet?.networkHandle
            lastWifiBssid = extractWifiBssid(ctx, activeCaps)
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

    private fun extractWifiBssid(ctx: Context, capabilities: NetworkCapabilities?): String? {
        val fromCaps = NetworkChecker.normalizeBssid((capabilities?.transportInfo as? WifiInfo)?.bssid)
        if (fromCaps != null) return fromCaps
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        return runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            NetworkChecker.normalizeBssid(wm?.connectionInfo?.bssid)
        }.getOrNull()
    }

    private fun extractWifiSsid(ctx: Context, capabilities: NetworkCapabilities?): String? {
        val fromCaps = NetworkChecker.normalizeSsid((capabilities?.transportInfo as? WifiInfo)?.ssid)
        if (fromCaps != null) return fromCaps
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        return runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            NetworkChecker.normalizeSsid(wm?.connectionInfo?.ssid)
        }.getOrNull()
    }

    fun updateNetworkType(
        ctx: Context,
        eventEpoch: Long = networkEventEpoch.get(),
        force: Boolean = false,
        evictHttpPool: Boolean = false,
        stopUdp2Raw: Boolean = false,
        reconnectActiveLinks: Boolean = false,
    ) {
        val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val (network, capabilities) = NetworkChecker.resolveEffectivePhysicalNetwork(connectivityManager)
        val resolvedType = resolveTransportType(capabilities)
        val availabilityFlipped = (network == null) != (currentNetworkType == LinkManager.NetworkType.UNKNOWN)
        val typeChanged = resolvedType != currentNetworkType
        val now = info.loveyu.mfca.util.MonotonicClock.elapsedRealtimeMs()
        if (!force && !availabilityFlipped && !typeChanged && lastNetworkTypeUpdateTime > 0L && now - lastNetworkTypeUpdateTime in 0 until 1_000L) {
            return
        }
        lastNetworkTypeUpdateTime = now

        currentNetworkType = resolvedType
        lastTransportType = resolvedType
        lastWifiBssid =
            if (resolvedType == LinkManager.NetworkType.WIFI) {
                extractWifiBssid(ctx, capabilities) ?: lastWifiBssid
            } else {
                null
            }

        LogManager.logDebug("LINK", "Network type: $currentNetworkType")
        _networkStateVersion.update { it + 1 }
        if (reconnectActiveLinks) {
            pendingReconnectActiveLinks.set(true)
        }

        // 统一在后台单队列中执行网络详情查询、统计刷新、HTTP 连接池驱逐及链路的断连/重连，避免阻塞 ConnectivityThread
        onRunAsync {
            LogManager.logDebug("NETWORK", NetworkChecker.getDetailedNetworkInfo(ctx))
            ForwardService.refreshStats()
            if (evictHttpPool) {
                HttpOutput.evictIdleConnections()
            }
            if (stopUdp2Raw) {
                InputManager.stopAllUdp2Raw()
            }
            if (!isInitialized() || !ForwardService.isRunning) return@onRunAsync
            if (network == null) {
                // 仅当未发生更新网络事件且当前仍无活跃网络时才执行断连，防止滞后断连误拆新连接
                if (networkEventEpoch.get() != eventEpoch || connectivityManager.activeNetwork != null) {
                    return@onRunAsync
                }
                pendingReconnectActiveLinks.set(false)
                onDisconnectAll()
                InputManager.stopAllLinkBased()
                InputManager.stopAllUdp2Raw()
                InputManager.checkAllInputConditions()
                return@onRunAsync
            }
            if (networkEventEpoch.get() != eventEpoch) return@onRunAsync
            if (pendingReconnectActiveLinks.getAndSet(false)) {
                onReconnectActiveLinks()
            }
            onCheckAllLinkConditions()
            InputManager.checkAllInputConditions()
        }
    }

    fun unregisterCallback(ctx: Context) {
        networkEventEpoch.incrementAndGet()
        pendingReconnectActiveLinks.set(false)
        val cb = networkCallback
        networkCallback = null
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cb?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
    }
}

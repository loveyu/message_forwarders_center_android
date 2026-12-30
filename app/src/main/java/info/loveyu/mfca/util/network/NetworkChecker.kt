package info.loveyu.mfca.util.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager

/**
 * 网络状态检查器
 *
 * when/deny 条件格式 (URI query string):
 *   network=wifi|mobile|ethernet|any  - 网络类型，逗号分隔支持多值(OR)，如 network=wifi,mobile
 *   ssid=MyWiFi,~MyWiFi-.*          - WiFi名称，支持正则(前缀~)
 *   bssid=AA:BB:CC:DD:EE:FF          - WiFi MAC地址
 *   ipRanges=192.168.1.0/24,10.0.0.10 - IP段，逗号分隔
 *
 * 示例:
 *   when: network=wifi
 *   when: network=wifi&ssid=MyHomeWiFi
 *   when: network=wifi&ipRanges=192.168.1.0/24
 *   deny: network=mobile
 */
object NetworkChecker {

    /**
     * 网络状态快照，缓存系统服务查询结果，避免每次 shouldEnable 都查询。
     * 纯事件驱动缓存：仅在 invalidateCache() 调用时失效（网络变更回调触发），
     * 网络稳定期间零系统服务查询。
     */
    internal data class NetworkSnapshot(
        val networkType: String?,
        val ssid: String?,
        val bssid: String?,
        val ipAddress: String?
    )

    @Volatile
    private var cachedSnapshot: NetworkSnapshot? = null
    private val cacheEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val cacheLock = Any()

    /**
     * 获取网络状态快照（纯事件驱动，无 TTL 过期；用纪元号+轻量锁防慢查询回写覆盖最新失效通知）
     */
    private fun getSnapshot(context: Context, forceRefresh: Boolean = false): NetworkSnapshot {
        if (!forceRefresh) {
            cachedSnapshot?.let { return it }
        }

        val epochBefore = cacheEpoch.get()
        val snapshot = querySnapshot(context)
        synchronized(cacheLock) {
            if (cacheEpoch.get() == epochBefore) {
                cachedSnapshot = snapshot
            }
        }
        return snapshot
    }

    fun refreshCache(context: Context) {
        getSnapshot(context, forceRefresh = true)
    }

    internal fun getCurrentSnapshot(
        context: Context,
        forceRefresh: Boolean = false,
    ): NetworkSnapshot = getSnapshot(context, forceRefresh)

    /**
     * 强制刷新快照（网络变更事件时调用）
     */
    fun invalidateCache() {
        synchronized(cacheLock) {
            cacheEpoch.incrementAndGet()
            cachedSnapshot = null
        }
    }

    fun getCurrentSsid(context: Context): String? = getSnapshot(context).ssid

    fun getCurrentBssid(context: Context): String? {
        val bssid = getSnapshot(context).bssid ?: return null
        return if (bssid == "02:00:00:00:00:00" || bssid.isBlank()) null else bssid
    }

    private fun querySnapshot(context: Context): NetworkSnapshot {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val (network, capabilities) = resolveEffectivePhysicalNetwork(connectivityManager)

        val networkType: String? = if (capabilities != null) {
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "unknown"
            }
        } else null

        var ssid: String? = null
        var bssid: String? = null
        var ipAddress: String? = null

        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            try {
                // Android 12+ 优先从 NetworkCapabilities.transportInfo 读取 WifiInfo，不足时回退 connectionInfo
                val transportWifi = capabilities.transportInfo as? WifiInfo
                @Suppress("DEPRECATION")
                val fallbackWifi = wifiManager.connectionInfo

                ssid =
                    normalizeSsid(transportWifi?.ssid)
                        ?: normalizeSsid(fallbackWifi?.ssid)
                bssid =
                    normalizeBssid(transportWifi?.bssid)
                        ?: normalizeBssid(fallbackWifi?.bssid)
                @Suppress("DEPRECATION")
                val ip =
                    transportWifi?.ipAddress?.takeIf { it != 0 }
                        ?: fallbackWifi?.ipAddress?.takeIf { it != 0 }
                if (ip != null) {
                    ipAddress = NetworkInterfaceScanner.formatIpAddress(ip)
                }
            } catch (_: SecurityException) {
                // permission denied
            }
        }

        // 非 WiFi 或 WiFi 未获取到 IP 时，优先从当前物理网络的 LinkProperties 提取 IPv4，再按当前网络类型回退网卡枚举
        if (ipAddress == null && network != null) {
            ipAddress = NetworkInterfaceScanner.queryIpv4FromLinkProperties(connectivityManager, network)
        }
        if (ipAddress == null && network != null) {
            ipAddress = NetworkInterfaceScanner.queryPrimaryIpFromInterfaces(networkType)
        }

        return NetworkSnapshot(networkType, ssid, bssid, ipAddress)
    }

    internal fun resolveEffectivePhysicalNetwork(
        cm: ConnectivityManager,
    ): Pair<android.net.Network?, NetworkCapabilities?> =
        NetworkInterfaceScanner.resolveEffectivePhysicalNetwork(cm)

    fun getAllLocalIpv4Addresses(): List<String> =
        NetworkInterfaceScanner.queryIpv4AddressesFromInterfaces()

    /** 获取本机所有非回环、非链路本地（排除 fe80::）的 IPv6 地址，去除网卡作用域后缀。 */
    fun getAllLocalIpv6Addresses(): List<String> =
        NetworkInterfaceScanner.queryIpv6AddressesFromInterfaces()

    internal fun normalizeSsid(raw: String?): String? {
        val cleaned = raw?.removeSurrounding("\"")?.trim() ?: return null
        return cleaned.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }

    internal fun normalizeBssid(raw: String?): String? {
        val cleaned = raw?.trim() ?: return null
        return cleaned.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" }
    }

    internal fun normalizeIpv6Address(raw: String?): String? {
        val cleaned = raw?.substringBefore('%')?.trim() ?: return null
        return cleaned.takeIf { it.isNotEmpty() }
    }

    internal fun isVirtualTunnelInterface(name: String?): Boolean =
        NetworkInterfaceScanner.isVirtualTunnelInterface(name)

    private fun normalizeCondition(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 检查链接是否应该启用
     */
    fun shouldEnable(context: Context, whenCondition: String?, denyCondition: String?): Boolean {
        val normalizedDeny = normalizeCondition(denyCondition)
        val normalizedWhen = normalizeCondition(whenCondition)
        if (normalizedDeny == null && normalizedWhen == null) return true
        val snapshot = getSnapshot(context)
        if (normalizedDeny != null && NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedDeny).matched) return false
        if (normalizedWhen != null && !NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedWhen).matched) return false
        return true
    }

    fun getEnableReason(
        context: Context,
        whenCondition: String?,
        denyCondition: String?,
        forceRefresh: Boolean = false,
    ): EnableResult {
        val normalizedDeny = normalizeCondition(denyCondition)
        val normalizedWhen = normalizeCondition(whenCondition)
        if (normalizedDeny == null && normalizedWhen == null) return EnableResult(enabled = true, reason = null)
        val snapshot = getSnapshot(context, forceRefresh)
        if (normalizedDeny != null) {
            val denyResult = NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedDeny)
            if (denyResult.matched) return EnableResult(enabled = false, reason = "Denied by condition: $normalizedDeny")
        }

        if (normalizedWhen != null) {
            val whenResult = NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedWhen)
            if (!whenResult.matched) return EnableResult(enabled = false, reason = "Condition not met: $normalizedWhen")
        }

        return EnableResult(enabled = true, reason = null)
    }

    data class EnableResult(val enabled: Boolean, val reason: String?)

    /**
     * 检查 IP 是否在 CIDR/精确地址段内
     */
    fun isIpInRange(ip: String, cidr: String): Boolean =
        NetworkInterfaceScanner.isIpInRange(ip, cidr)

    /**
     * 获取当前网络条件与 when/deny 的匹配详情（直接查询，用于 UI 展示）
     */
    fun getMatchedConditions(
        context: Context,
        whenCondition: String?,
        denyCondition: String?,
        forceRefresh: Boolean = false
    ): String {
        val sb = StringBuilder()
        val snapshot = getSnapshot(context, forceRefresh)

        val type = snapshot.networkType ?: "none"
        val typeDisplay = when (type) {
            "wifi" -> "WiFi"
            "mobile" -> "Mobile"
            "ethernet" -> "Ethernet"
            "unknown" -> "Unknown"
            else -> type
        }
        sb.append("Network: $typeDisplay")

        if (type == "wifi") {
            val ssid = snapshot.ssid ?: "unknown"
            val bssid = snapshot.bssid ?: "unknown"
            sb.append("\nSSID: $ssid")
            sb.append("\nBSSID: $bssid")
        }

        val ip = snapshot.ipAddress
        if (ip != null) {
            sb.append("\nIP: $ip")
        }

        // 复用单次快照评估 when / deny，避免 forceRefresh=true 时重复查询系统 IPC 产生快照撕裂
        val normalizedWhen = normalizeCondition(whenCondition)
        val normalizedDeny = normalizeCondition(denyCondition)
        if (normalizedWhen != null) {
            val result = NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedWhen)
            sb.append("\nWhen: $normalizedWhen -> ${if (result.matched) "MATCHED" else "NOT MATCHED"}")
            if (!result.matched && result.reason != null) {
                sb.append(" (${result.reason})")
            }
        }
        if (normalizedDeny != null) {
            val result = NetworkConditionChecker.checkConditionSnapshot(snapshot, normalizedDeny)
            sb.append("\nDeny: $normalizedDeny -> ${if (result.matched) "MATCHED (denied)" else "not matched"}")
        }

        return sb.toString()
    }

    /**
     * 获取当前网络类型描述（直接查询，用于 UI 展示）
     */
    fun getNetworkInfo(context: Context, forceRefresh: Boolean = false): String {
        val snapshot = getSnapshot(context, forceRefresh)
        val type = snapshot.networkType

        if (type == null) {
            return "No network"
        }

        val types = mutableListOf<String>()
        when (type) {
            "wifi" -> {
                types.add("WiFi")
                val ssid = snapshot.ssid
                if (ssid != null && ssid != "<unknown ssid>") {
                    types.add("(SSID: $ssid)")
                }
            }
            "mobile" -> types.add("Mobile")
            "ethernet" -> types.add("Ethernet")
        }

        return types.joinToString(" + ")
    }

    /**
     * 获取详细网络信息，包含 IP、SSID、BSSID、类型等
     * 使用快照缓存
     */
    fun getDetailedNetworkInfo(context: Context, forceRefresh: Boolean = false): String {
        val snapshot = getSnapshot(context, forceRefresh)
        val sb = StringBuilder()
        sb.append("Network Info:")

        val type = snapshot.networkType
        if (type == null) {
            sb.append("\n  No active network")
            return sb.toString()
        }

        val ipAddress = snapshot.ipAddress

        when (type) {
            "wifi" -> {
                val ssid = snapshot.ssid ?: "unknown"
                val bssid = snapshot.bssid ?: "unknown"
                sb.append("\n  [WiFi] SSID=$ssid BSSID=$bssid IP=$ipAddress")
            }
            "mobile" -> sb.append("\n  [Cellular] IP=$ipAddress")
            "ethernet" -> sb.append("\n  [Ethernet] IP=$ipAddress")
            else -> sb.append("\n  [$type] IP=$ipAddress")
        }

        return sb.toString()
    }
}

package info.loveyu.mfca.util.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import info.loveyu.mfca.util.LogManager
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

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
                    ipAddress = formatIpAddress(ip)
                }
            } catch (_: SecurityException) {
                // permission denied
            }
        }

        // 非 WiFi 或 WiFi 未获取到 IP 时，优先从当前物理网络的 LinkProperties 提取 IPv4，再回退物理网卡枚举
        if (ipAddress == null && network != null) {
            ipAddress = queryIpv4FromLinkProperties(connectivityManager, network)
        }
        if (ipAddress == null) {
            ipAddress = queryPrimaryIpFromInterfaces()
        }

        return NetworkSnapshot(networkType, ssid, bssid, ipAddress)
    }

    /**
     * 解析当前生效的物理网络：VPN 运行时 activeNetwork 会带 TRANSPORT_VPN（甚至合并底层传输），
     * 统一跳过 TRANSPORT_VPN 并按 VALIDATED 优先从真实物理网络选取，避免误用 VPN 网络或 TUN IP。
     */
    internal fun resolveEffectivePhysicalNetwork(
        cm: ConnectivityManager,
    ): Pair<android.net.Network?, NetworkCapabilities?> {
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (
            activeCaps != null &&
                !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        ) {
            return active to activeCaps
        }
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return active to activeCaps
        }
        @Suppress("DEPRECATION")
        val fallback =
            cm.allNetworks
                .mapNotNull { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                    if (
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    ) {
                        return@mapNotNull null
                    }
                    val rank =
                        when {
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                            else -> 0
                        }
                    val validated = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 100 else 0
                    Triple(net, caps, validated + rank * 2)
                }
                .maxByOrNull { it.third }
        return if (fallback != null) {
            fallback.first to fallback.second
        } else {
            active to activeCaps
        }
    }

    fun getAllLocalIpv4Addresses(): List<String> {
        return queryIpv4AddressesFromInterfaces()
    }

    /** 获取本机所有非回环、非链路本地（排除 fe80::）的 IPv6 地址，去除网卡作用域后缀。 */
    fun getAllLocalIpv6Addresses(): List<String> {
        return queryIpv6AddressesFromInterfaces()
    }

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

    private fun queryIpv4FromLinkProperties(
        cm: ConnectivityManager,
        network: android.net.Network,
    ): String? {
        return try {
            val lp = cm.getLinkProperties(network) ?: return null
            lp.linkAddresses
                .asSequence()
                .map { it.address }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    internal fun isVirtualTunnelInterface(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.startsWith("tun") ||
            lower.startsWith("tap") ||
            lower.startsWith("ppp") ||
            lower.startsWith("dummy") ||
            lower.startsWith("utun")
    }

    private fun queryPrimaryIpFromInterfaces(): String? {
        return queryIpv4AddressesFromInterfaces().firstOrNull()
    }

    private fun queryIpv4AddressesFromInterfaces(): List<String> {
        val preferred = linkedSetOf<String>()
        val others = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback || isVirtualTunnelInterface(ni.name)) continue
                val ifaceName = ni.name.orEmpty().lowercase()
                val isLanPreferred = ifaceName.startsWith("wlan") || ifaceName.startsWith("eth")
                val target = if (isLanPreferred) preferred else others
                val inetAddresses = ni.inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    val address = inetAddresses.nextElement()
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        address.hostAddress?.takeIf { it.isNotBlank() }?.let { target.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return buildList {
            addAll(preferred)
            addAll(others)
        }
    }

    private fun queryIpv6AddressesFromInterfaces(): List<String> {
        val results = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val inetAddresses = ni.inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    val address = inetAddresses.nextElement()
                    if (
                        address is Inet6Address &&
                            !address.isLoopbackAddress &&
                            !address.isLinkLocalAddress &&
                            !address.isAnyLocalAddress &&
                            !address.isMulticastAddress
                    ) {
                        normalizeIpv6Address(address.hostAddress)?.let { results.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results.toList()
    }

    /**
     * 检查链接是否应该启用
     */
    fun shouldEnable(context: Context, whenCondition: String?, denyCondition: String?): Boolean {
        if (denyCondition != null && NetworkConditionChecker.checkCondition(context, denyCondition, this::getSnapshot)) return false
        if (whenCondition != null && !NetworkConditionChecker.checkCondition(context, whenCondition, this::getSnapshot)) return false
        return true
    }

    fun getEnableReason(
        context: Context,
        whenCondition: String?,
        denyCondition: String?,
        forceRefresh: Boolean = false,
    ): EnableResult {
        if (denyCondition != null) {
            val denyResult = NetworkConditionChecker.checkConditionWithReason(context, denyCondition, this::getSnapshot, forceRefresh)
            if (denyResult.matched) return EnableResult(enabled = false, reason = "Denied by condition: $denyCondition")
        }

        if (whenCondition != null) {
            val whenResult = NetworkConditionChecker.checkConditionWithReason(context, whenCondition, this::getSnapshot, forceRefresh)
            if (!whenResult.matched) return EnableResult(enabled = false, reason = "Condition not met: $whenCondition")
        }

        return EnableResult(enabled = true, reason = null)
    }

    data class EnableResult(val enabled: Boolean, val reason: String?)

    private fun formatIpAddress(ipAddress: Int): String {
        return "${ipAddress and 0xFF}.${ipAddress shr 8 and 0xFF}.${ipAddress shr 16 and 0xFF}.${ipAddress shr 24 and 0xFF}"
    }

    /**
     * 检查 IP 是否在 CIDR/精确地址段内
     */
    fun isIpInRange(ip: String, cidr: String): Boolean {
        return try {
            if (!cidr.contains("/")) {
                // No prefix, exact match
                return ip == cidr
            }

            val parts = cidr.split("/")
            if (parts.size != 2) return false
            val networkAddress = parts[0]
            val prefixLength = parts[1].toIntOrNull() ?: return false
            if (prefixLength !in 0..32) return false

            val ipParts = ip.split(".").map { it.toIntOrNull() ?: return false }
            val netParts = networkAddress.split(".").map { it.toIntOrNull() ?: return false }

            if (ipParts.size != 4 || netParts.size != 4) return false
            if (ipParts.any { it !in 0..255 } || netParts.any { it !in 0..255 }) return false

            val ipInt = (ipParts[0] shl 24) or (ipParts[1] shl 16) or (ipParts[2] shl 8) or ipParts[3]
            val netInt = (netParts[0] shl 24) or (netParts[1] shl 16) or (netParts[2] shl 8) or netParts[3]

            val mask = if (prefixLength == 0) 0 else (-1 shl (32 - prefixLength))

            (ipInt and mask) == (netInt and mask)
        } catch (e: Exception) {
            LogManager.logWarn("NETWORK", "IP range check error: ${e.message}")
            false
        }
    }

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

        // Show when condition evaluation (need fresh check for reason display)
        if (whenCondition != null) {
            val result = NetworkConditionChecker.checkConditionWithReason(context, whenCondition, this::getSnapshot, forceRefresh)
            sb.append("\nWhen: $whenCondition -> ${if (result.matched) "MATCHED" else "NOT MATCHED"}")
            if (!result.matched && result.reason != null) {
                sb.append(" (${result.reason})")
            }
        }
        if (denyCondition != null) {
            val result = NetworkConditionChecker.checkConditionWithReason(context, denyCondition, this::getSnapshot, forceRefresh)
            sb.append("\nDeny: $denyCondition -> ${if (result.matched) "MATCHED (denied)" else "not matched"}")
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

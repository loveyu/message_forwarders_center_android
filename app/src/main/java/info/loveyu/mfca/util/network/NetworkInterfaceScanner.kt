package info.loveyu.mfca.util.network

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import info.loveyu.mfca.util.LogManager
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * 物理网络解析、本机网卡 IP 扫描与 CIDR 区间校验工具（供 [NetworkChecker] 复用）。
 */
internal object NetworkInterfaceScanner {

    /**
     * 解析当前生效的物理网络：VPN 运行时 activeNetwork 会带 TRANSPORT_VPN（甚至合并底层传输），
     * 跳过 TRANSPORT_VPN 并结合 FOREGROUND / VALIDATED / VPN 底层传输提示从真实物理网络选取，
     * 避免 Linger 旧 WiFi 污染蜂窝或有/无 VPN 选网不对称。
     */
    fun resolveEffectivePhysicalNetwork(
        cm: ConnectivityManager,
    ): Pair<Network?, NetworkCapabilities?> {
        val active = cm.activeNetwork ?: return null to null
        val activeCaps = cm.getNetworkCapabilities(active)
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return active to activeCaps
        }
        val vpnHintHasWifi = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val vpnHintHasCellular = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val vpnHintHasEthernet = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val vpnHintCount = listOf(vpnHintHasWifi, vpnHintHasCellular, vpnHintHasEthernet).count { it }

        @Suppress("DEPRECATION")
        val fallback =
            cm.allNetworks
                .mapNotNull { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                    if (
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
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
                    // 前台默认物理网优先（防止 Linger 旧 WiFi 仍带 VALIDATED 压过刚切上的蜂窝）
                    val foreground = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)) 200 else 0
                    val validated = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 100 else 0
                    val matchesVpnHint =
                        vpnHintCount == 1 &&
                            ((vpnHintHasWifi && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) ||
                                (vpnHintHasCellular && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) ||
                                (vpnHintHasEthernet && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)))
                    val hintBonus = if (matchesVpnHint) 150 else 0
                    Triple(net, caps, foreground + hintBonus + validated + rank * 2)
                }
                .maxByOrNull { it.third }
        return if (fallback != null) {
            fallback.first to fallback.second
        } else {
            active to activeCaps
        }
    }

    fun queryIpv4FromLinkProperties(
        cm: ConnectivityManager,
        network: Network,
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

    fun isVirtualTunnelInterface(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.startsWith("tun") ||
            lower.startsWith("tap") ||
            lower.startsWith("ppp") ||
            lower.startsWith("dummy") ||
            lower.startsWith("utun")
    }

    fun queryPrimaryIpFromInterfaces(networkType: String?): String? =
        queryIpv4AddressesFromInterfaces(networkType).firstOrNull()

    fun queryIpv4AddressesFromInterfaces(networkTypeFilter: String? = null): List<String> {
        val preferred = linkedSetOf<String>()
        val others = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback || isVirtualTunnelInterface(ni.name)) continue
                val ifaceName = ni.name.orEmpty().lowercase()
                val isWifiIface = ifaceName.startsWith("wlan")
                val isEthIface = ifaceName.startsWith("eth")
                when (networkTypeFilter) {
                    "wifi" -> if (!isWifiIface) continue
                    "ethernet" -> if (!isEthIface) continue
                    "mobile" -> if (isWifiIface || isEthIface) continue
                }
                val isLanPreferred = isWifiIface || isEthIface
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

    fun queryIpv6AddressesFromInterfaces(): List<String> {
        val results = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback || isVirtualTunnelInterface(ni.name)) continue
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
                        NetworkChecker.normalizeIpv6Address(address.hostAddress)?.let { results.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results.toList()
    }

    fun formatIpAddress(ipAddress: Int): String =
        "${ipAddress and 0xFF}.${ipAddress shr 8 and 0xFF}.${ipAddress shr 16 and 0xFF}.${ipAddress shr 24 and 0xFF}"

    fun isIpInRange(ip: String, cidr: String): Boolean {
        return try {
            if (!cidr.contains("/")) return ip == cidr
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
}

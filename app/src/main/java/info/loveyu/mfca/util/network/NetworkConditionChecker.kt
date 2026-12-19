package info.loveyu.mfca.util.network

import android.content.Context
import info.loveyu.mfca.config.models.NetworkGroupConfig
import info.loveyu.mfca.util.LogManager
import java.net.URLDecoder

internal data class ConditionResult(val matched: Boolean, val reason: String?)

internal object NetworkConditionChecker {
    @Volatile
    private var networkGroups: Map<String, NetworkGroupConfig> = emptyMap()

    fun setNetworkGroups(groups: Map<String, NetworkGroupConfig>) {
        networkGroups = groups
    }

    fun getNetworkGroups(): Map<String, NetworkGroupConfig> = networkGroups

    fun checkCondition(
        context: Context,
        condition: String,
        getSnapshot: (Context, Boolean) -> NetworkChecker.NetworkSnapshot,
        forceRefresh: Boolean = false,
    ): Boolean = checkConditionSnapshot(getSnapshot(context, forceRefresh), condition).matched

    fun checkConditionWithReason(
        context: Context,
        condition: String,
        getSnapshot: (Context, Boolean) -> NetworkChecker.NetworkSnapshot,
        forceRefresh: Boolean = false,
    ): ConditionResult = checkConditionSnapshot(getSnapshot(context, forceRefresh), condition)

    internal fun checkConditionSnapshot(
        snapshot: NetworkChecker.NetworkSnapshot,
        condition: String,
    ): ConditionResult {
        val params = parseCondition(condition)

        params["network"]?.let { network ->
            if (!checkNetworkType(snapshot, network)) {
                val currentType = snapshot.networkType ?: "none"
                return ConditionResult(false, "Network type mismatch: required=$network, current=$currentType")
            }
        }

        params["ipRanges"]?.let { ranges ->
            if (!checkIpRange(snapshot, ranges)) {
                val currentIp = snapshot.ipAddress ?: "unknown"
                return ConditionResult(false, "IP not in range: ranges=$ranges, current=$currentIp")
            }
        }

        params["ssid"]?.let { ssid ->
            if (!checkWifiSsid(snapshot, ssid)) {
                val currentSsid = snapshot.ssid ?: "unknown"
                return ConditionResult(false, "SSID mismatch: required=$ssid, current=$currentSsid")
            }
        }

        params["bssid"]?.let { bssid ->
            if (!checkWifiBssid(snapshot, bssid)) {
                val currentBssid = snapshot.bssid ?: "unknown"
                return ConditionResult(false, "BSSID mismatch: required=$bssid, current=$currentBssid")
            }
        }

        params["wifiGroup"]?.let { groupNames ->
            if (!checkWifiGroup(snapshot, groupNames)) {
                val currentSsid = snapshot.ssid ?: "unknown"
                val currentBssid = snapshot.bssid ?: "unknown"
                return ConditionResult(
                    false,
                    "WiFi group mismatch: required=$groupNames, current=($currentSsid / $currentBssid)",
                )
            }
        }

        return ConditionResult(true, null)
    }

    private fun parseCondition(condition: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val pairs = condition.split("&")
        for (pair in pairs) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2) {
                val key = URLDecoder.decode(kv[0].trim().replace("+", "%2B"), "UTF-8")
                val value = URLDecoder.decode(kv[1].trim().replace("+", "%2B"), "UTF-8")
                result[key] = value
            }
        }
        return result
    }

    private fun checkNetworkType(snapshot: NetworkChecker.NetworkSnapshot, type: String): Boolean {
        val types = type.lowercase().split(",").map { it.trim() }
        if (types.contains("any")) return true
        val currentType = snapshot.networkType ?: return false
        return types.any { t ->
            when (t) {
                "wifi" -> currentType == "wifi"
                "mobile" -> currentType == "mobile"
                "ethernet" -> currentType == "ethernet"
                else -> {
                    LogManager.logWarn("NETWORK", "Unknown network type in condition: '$t'")
                    false
                }
            }
        }
    }

    private fun checkIpRange(snapshot: NetworkChecker.NetworkSnapshot, ipRanges: String): Boolean {
        val currentIp = snapshot.ipAddress ?: return false
        val ranges = ipRanges.split(",").map { it.trim() }
        return ranges.any { range ->
            NetworkChecker.isIpInRange(currentIp, range)
        }
    }

    private fun checkWifiSsid(snapshot: NetworkChecker.NetworkSnapshot, ssidPattern: String): Boolean {
        if (snapshot.networkType != "wifi") return false
        val currentSsid = snapshot.ssid ?: ""
        if (currentSsid == "<unknown ssid>" || currentSsid.isEmpty()) {
            LogManager.logDebug("NETWORK", "SSID unavailable, treating SSID check as not matched")
            return false
        }
        val patterns = ssidPattern.split(",").map { it.trim() }
        return patterns.any { pattern ->
            if (pattern.startsWith("~")) {
                try {
                    Regex(pattern.removePrefix("~")).matches(currentSsid)
                } catch (e: Exception) {
                    LogManager.logWarn("NETWORK", "Invalid SSID regex '$pattern': ${e.message}")
                    false
                }
            } else {
                currentSsid == pattern
            }
        }
    }

    private fun checkWifiBssid(snapshot: NetworkChecker.NetworkSnapshot, bssidPattern: String): Boolean {
        if (snapshot.networkType != "wifi") return false
        val currentBssid = snapshot.bssid
        if (currentBssid == null || currentBssid == "02:00:00:00:00:00" || currentBssid.isBlank()) {
            LogManager.logDebug("NETWORK", "BSSID unavailable, treating BSSID check as not matched")
            return false
        }
        val bssids = bssidPattern.split(",").map { it.trim() }
        return bssids.any { it.equals(currentBssid, ignoreCase = true) }
    }

    /**
     * 校验是否命中任一指定 wifiGroup：
     * - 多个分组名（逗号分隔）为 OR；
     * - 组内 ssid 列表与 bssid 列表为 OR（ssid 支持 ~正则 前缀，bssid 忽略大小写）。
     */
    private fun checkWifiGroup(snapshot: NetworkChecker.NetworkSnapshot, groupNames: String): Boolean {
        if (snapshot.networkType != "wifi") return false
        val names = groupNames.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return false
        return names.any { name ->
            val group = networkGroups[name]
            if (group == null) {
                LogManager.logWarn("NETWORK", "Unknown wifiGroup in condition: '$name'")
                return@any false
            }
            val ssidMatched =
                group.ssid.isNotEmpty() && checkWifiSsid(snapshot, group.ssid.joinToString(","))
            val bssidMatched =
                group.bssid.isNotEmpty() && checkWifiBssid(snapshot, group.bssid.joinToString(","))
            ssidMatched || bssidMatched
        }
    }
}

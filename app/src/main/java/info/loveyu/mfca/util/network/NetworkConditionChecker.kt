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

    private val KNOWN_CONDITION_KEYS = setOf("network", "ipRanges", "ssid", "bssid", "wifiGroup")

    internal fun checkConditionSnapshot(
        snapshot: NetworkChecker.NetworkSnapshot,
        condition: String,
    ): ConditionResult {
        val params = parseCondition(condition)
        if (params.isEmpty()) {
            LogManager.logWarn("NETWORK", "Invalid or empty network condition: '$condition'")
            return ConditionResult(false, "Invalid network condition: $condition")
        }
        val unknownKeys = params.keys.filterNot { it in KNOWN_CONDITION_KEYS }
        if (unknownKeys.isNotEmpty()) {
            LogManager.logWarn("NETWORK", "Unknown network condition key(s) $unknownKeys in '$condition'")
            return ConditionResult(false, "Unknown condition key(s): ${unknownKeys.joinToString(",")}")
        }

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
                val rawKey = kv[0].trim()
                val rawVal = kv[1].trim()
                val key = runCatching { URLDecoder.decode(rawKey.replace("+", "%2B"), "UTF-8") }.getOrDefault(rawKey)
                val value = runCatching { URLDecoder.decode(rawVal.replace("+", "%2B"), "UTF-8") }.getOrDefault(rawVal)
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

    private const val MAX_REGEX_CACHE_SIZE = 64
    private val ssidRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    private fun getOrCompileRegex(pattern: String): Regex? {
        ssidRegexCache[pattern]?.let { return it }
        return try {
            val compiled = Regex(pattern)
            if (ssidRegexCache.size >= MAX_REGEX_CACHE_SIZE) {
                ssidRegexCache.clear()
            }
            ssidRegexCache[pattern] = compiled
            compiled
        } catch (e: Exception) {
            LogManager.logWarn("NETWORK", "Invalid SSID regex '~$pattern': ${e.message}")
            null
        }
    }

    private fun checkWifiSsid(snapshot: NetworkChecker.NetworkSnapshot, ssidPattern: String): Boolean {
        val patterns = ssidPattern.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return matchesSsidPatterns(snapshot, patterns)
    }

    private fun matchesSsidPatterns(snapshot: NetworkChecker.NetworkSnapshot, patterns: List<String>): Boolean {
        if (snapshot.networkType != "wifi") return false
        val currentSsid = snapshot.ssid ?: ""
        if (currentSsid == "<unknown ssid>" || currentSsid.isEmpty()) {
            LogManager.logDebug("NETWORK", "SSID unavailable, treating SSID check as not matched")
            return false
        }
        return patterns.any { pattern ->
            if (pattern.startsWith("~")) {
                getOrCompileRegex(pattern.removePrefix("~"))?.matches(currentSsid) ?: false
            } else {
                currentSsid == pattern
            }
        }
    }

    private fun checkWifiBssid(snapshot: NetworkChecker.NetworkSnapshot, bssidPattern: String): Boolean {
        val bssids = bssidPattern.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return matchesBssidPatterns(snapshot, bssids)
    }

    private fun matchesBssidPatterns(snapshot: NetworkChecker.NetworkSnapshot, bssids: List<String>): Boolean {
        if (snapshot.networkType != "wifi") return false
        val currentBssid = snapshot.bssid
        if (currentBssid == null || currentBssid == "02:00:00:00:00:00" || currentBssid.isBlank()) {
            LogManager.logDebug("NETWORK", "BSSID unavailable, treating BSSID check as not matched")
            return false
        }
        return bssids.any { it.equals(currentBssid, ignoreCase = true) }
    }

    /**
     * 校验是否命中任一指定 wifiGroup：
     * - 多个分组名（逗号分隔）为 OR；
     * - 组内 ssid 列表与 bssid 列表为 OR（ssid 支持 ~正则 前缀，bssid 忽略大小写）。
     * 直接传递原始列表，避免含逗号的 SSID 或正则量词（如 {1,3}）被 split 截断。
     */
    private fun checkWifiGroup(snapshot: NetworkChecker.NetworkSnapshot, groupNames: String): Boolean {
        val names = groupNames.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return matchesWifiGroupNames(snapshot, names)
    }

    private fun matchesWifiGroupNames(snapshot: NetworkChecker.NetworkSnapshot, names: List<String>): Boolean {
        if (snapshot.networkType != "wifi" || names.isEmpty()) return false
        return names.any { name ->
            val group = networkGroups[name]
            if (group == null) {
                LogManager.logWarn("NETWORK", "Unknown wifiGroup in condition: '$name'")
                return@any false
            }
            val ssidMatched =
                group.ssid.isNotEmpty() && matchesSsidPatterns(snapshot, group.ssid)
            val bssidMatched =
                group.bssid.isNotEmpty() && matchesBssidPatterns(snapshot, group.bssid)
            ssidMatched || bssidMatched
        }
    }

    /**
     * 校验单次 WiFi 事件（直接传入 ssid/bssid）是否命中限定的 wifiGroups 或 ssids。
     * - 两者均为空时表示不限制，直接返回 true；
     * - 同时配置 wifiGroups 与 ssids 时取并集（命中任一即通过）；
     * - ssids 支持精确匹配与 `~正则` 前缀，wifiGroups 复用顶层 networkGroups（匹配组内 ssid 或 bssid）。
     */
    internal fun matchesWifiFilter(
        ssid: String?,
        bssid: String?,
        wifiGroups: List<String>,
        ssids: List<String>,
    ): Boolean {
        if (wifiGroups.isEmpty() && ssids.isEmpty()) return true
        val snapshot = NetworkChecker.NetworkSnapshot("wifi", ssid, bssid, null)
        if (wifiGroups.isNotEmpty() && matchesWifiGroupNames(snapshot, wifiGroups)) return true
        return ssids.isNotEmpty() && matchesSsidPatterns(snapshot, ssids)
    }
}

package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class M2mStateStore(context: Context) {
    private val preferences = context.getSharedPreferences("vpn_state_store", Context.MODE_PRIVATE)

    fun isGlobalEnabled(defaultValue: Boolean = false): Boolean {
        return preferences.getBoolean(KEY_GLOBAL_ENABLED, defaultValue)
    }

    fun setGlobalEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_GLOBAL_ENABLED, enabled).apply()
    }

    fun getSwitchMode(): M2mSwitchMode {
        val raw = preferences.getString(KEY_SWITCH_MODE, null) ?: return M2mSwitchMode.auto
        return M2mSwitchMode.entries.firstOrNull { it.name == raw } ?: M2mSwitchMode.auto
    }

    fun getManualCandidateName(): String? {
        return preferences.getString(KEY_MANUAL_CANDIDATE, null)?.takeIf { it.isNotBlank() }
    }

    fun getManualNetworkFingerprint(): String? {
        return preferences.getString(KEY_MANUAL_NETWORK_FP, null)?.takeIf { it.isNotBlank() }
    }

    fun setManualSelection(candidateName: String, networkFingerprint: String) {
        preferences.edit()
            .putString(KEY_SWITCH_MODE, M2mSwitchMode.manual.name)
            .putString(KEY_MANUAL_CANDIDATE, candidateName)
            .putString(KEY_MANUAL_NETWORK_FP, networkFingerprint)
            .apply()
    }

    fun clearManualSelection() {
        preferences.edit()
            .putString(KEY_SWITCH_MODE, M2mSwitchMode.auto.name)
            .remove(KEY_MANUAL_CANDIDATE)
            .remove(KEY_MANUAL_NETWORK_FP)
            .apply()
    }

    fun getSwitchHistory(): List<M2mSwitchRecord> {
        return runCatching {
            val raw = preferences.getString(KEY_SWITCH_HISTORY, "[]") ?: "[]"
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val obj = array.optJSONObject(index) ?: continue
                    val modeRaw = obj.optString("mode", M2mSwitchMode.auto.name)
                    val mode = M2mSwitchMode.entries.firstOrNull { it.name == modeRaw }
                        ?: M2mSwitchMode.auto
                    add(
                        M2mSwitchRecord(
                            timestampMs = obj.optLong("timestampMs", 0L),
                            fromCandidate = obj.optString("fromCandidate").takeIf { it.isNotBlank() },
                            toCandidate = obj.optString("toCandidate").takeIf { it.isNotBlank() },
                            mode = mode,
                            reason = obj.optString("reason"),
                            networkSummary = obj.optString("networkSummary"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun appendSwitchRecord(record: M2mSwitchRecord) {
        synchronized(historyLock) {
            val updated = (listOf(record) + getSwitchHistory()).take(MAX_SWITCH_HISTORY)
            val array = JSONArray()
            updated.forEach { item ->
                array.put(
                    JSONObject().apply {
                        put("timestampMs", item.timestampMs)
                        put("fromCandidate", item.fromCandidate ?: "")
                        put("toCandidate", item.toCandidate ?: "")
                        put("mode", item.mode.name)
                        put("reason", item.reason)
                        put("networkSummary", item.networkSummary)
                    },
                )
            }
            preferences.edit().putString(KEY_SWITCH_HISTORY, array.toString()).apply()
        }
    }

    fun getSelectionHistory(): List<String> {
        return runCatching {
            val raw = preferences.getString(KEY_SELECTION_HISTORY, "[]") ?: "[]"
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index)
                    if (value.isNotBlank()) {
                        add(value)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun pushSelection(name: String) {
        synchronized(historyLock) {
            val values = LinkedHashSet<String>()
            values.add(name)
            getSelectionHistory().forEach { existing ->
                if (existing != name) {
                    values.add(existing)
                }
            }
            preferences.edit().putString(KEY_SELECTION_HISTORY, JSONArray(values.toList()).toString()).apply()
        }
    }

    fun getCustomAppMatchProfileNames(): List<String> {
        val raw = preferences.getString(KEY_CUSTOM_APP_MATCH_PROFILES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index).trim()
                    if (value.isNotEmpty()) add(value)
                }
            }.distinct()
        }.getOrDefault(emptyList())
    }

    fun addCustomAppMatchProfileName(profileName: String) {
        val trimmed = profileName.trim()
        if (trimmed.isEmpty()) return
        val next = (getCustomAppMatchProfileNames() + trimmed).distinct()
        preferences.edit().putString(KEY_CUSTOM_APP_MATCH_PROFILES, JSONArray(next).toString()).apply()
    }

    fun removeCustomAppMatchProfileName(profileName: String) {
        val next = getCustomAppMatchProfileNames().filterNot { it == profileName }
        preferences.edit().putString(KEY_CUSTOM_APP_MATCH_PROFILES, JSONArray(next).toString()).apply()
    }

    fun getSelectedAppMatchProfile(): String? =
        preferences.getString(KEY_SELECTED_APP_MATCH_PROFILE, null)?.takeIf { it.isNotBlank() }

    fun setSelectedAppMatchProfile(profileName: String?) {
        val editor = preferences.edit()
        if (profileName.isNullOrBlank()) {
            editor.remove(KEY_SELECTED_APP_MATCH_PROFILE)
        } else {
            editor.putString(KEY_SELECTED_APP_MATCH_PROFILE, profileName)
        }
        editor.apply()
    }

    fun getCandidateAppMatchProfileOverride(candidateName: String): String? {
        val key = candidateAppMatchProfileKey(candidateName)
        if (!preferences.contains(key)) return null
        return preferences.getString(key, null)
    }

    /**
     * 设置候选分应用匹配绑定覆盖。
     * - null：清除覆盖，跟随 YAML 的 inputs.m2m[].appMatchProfile
     * - ""：强制覆盖为「跟随全局」
     * - 非空：强制覆盖为指定方案名
     */
    fun setCandidateAppMatchProfileOverride(candidateName: String, profileName: String?) {
        val editor = preferences.edit()
        val key = candidateAppMatchProfileKey(candidateName)
        if (profileName == null) {
            editor.remove(key)
        } else {
            editor.putString(key, profileName)
        }
        editor.apply()
    }

    fun hasAppMatchProfileOverride(profileName: String): Boolean =
        preferences.contains(profileModeKey(profileName)) ||
            preferences.contains(profilePackagesKey(profileName))

    fun getAppMatchProfileMode(profileName: String, defaultValue: M2mAccessControlMode): M2mAccessControlMode {
        val value = preferences.getString(profileModeKey(profileName), null) ?: return defaultValue
        return when (value) {
            M2mAccessControlMode.include.name -> M2mAccessControlMode.include
            M2mAccessControlMode.exclude.name -> M2mAccessControlMode.exclude
            M2mAccessControlMode.proxyOnly.name -> M2mAccessControlMode.proxyOnly
            else -> M2mAccessControlMode.acceptAll
        }
    }

    fun getAppMatchProfilePackages(profileName: String, defaultValue: List<String>): List<String> {
        val raw = preferences.getString(profilePackagesKey(profileName), null) ?: return defaultValue
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index)
                    if (value.isNotBlank()) add(value)
                }
            }
        }.getOrDefault(defaultValue)
    }

    fun setAppMatchProfileOverride(profileName: String, mode: M2mAccessControlMode, packages: List<String>) {
        preferences.edit()
            .putString(profileModeKey(profileName), mode.name)
            .putString(profilePackagesKey(profileName), JSONArray(packages.distinct()).toString())
            .apply()
    }

    fun clearAppMatchProfileOverride(profileName: String) {
        preferences.edit()
            .remove(profileModeKey(profileName))
            .remove(profilePackagesKey(profileName))
            .apply()
    }

    fun getAccessControlMode(candidateName: String, defaultValue: M2mAccessControlMode): M2mAccessControlMode {
        val value = preferences.getString(modeKey(candidateName), null) ?: return defaultValue
        return when (value) {
            M2mAccessControlMode.include.name -> M2mAccessControlMode.include
            M2mAccessControlMode.exclude.name -> M2mAccessControlMode.exclude
            M2mAccessControlMode.proxyOnly.name -> M2mAccessControlMode.proxyOnly
            else -> M2mAccessControlMode.acceptAll
        }
    }

    fun getPackages(candidateName: String, defaultValue: List<String>): List<String> {
        val raw = preferences.getString(packagesKey(candidateName), null) ?: return defaultValue
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index)
                    if (value.isNotBlank()) {
                        add(value)
                    }
                }
            }
        }.getOrDefault(defaultValue)
    }

    fun setAccessControl(candidateName: String, mode: M2mAccessControlMode, packages: List<String>) {
        preferences.edit()
            .putString(modeKey(candidateName), mode.name)
            .putString(packagesKey(candidateName), JSONArray(packages.distinct()).toString())
            .apply()
    }

    fun getGlobalLocalPort(): Int? = getGlobalLocalPorts().firstOrNull()

    fun setGlobalLocalPort(port: Int?) = setGlobalLocalPorts(port?.let { listOf(it) } ?: emptyList())

    /** 读取对外固定代理端口列表；未配置时返回空列表（调用方回退默认端口 17890）。 */
    fun getGlobalLocalPorts(): List<Int> {
        val raw = preferences.getString(KEY_GLOBAL_LOCAL_PORTS, null)
        if (raw != null) {
            return raw.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1024..65535 }.distinct()
        }
        val legacy = preferences.getInt(KEY_GLOBAL_LOCAL_PORT, -1)
        return if (legacy in 1024..65535) listOf(legacy) else emptyList()
    }

    /** 保存对外固定代理端口列表；空列表表示清空覆盖并恢复默认端口。 */
    fun setGlobalLocalPorts(ports: List<Int>) {
        val normalized = ports.filter { it in 1024..65535 }.distinct()
        val editor = preferences.edit()
        if (normalized.isEmpty()) {
            editor.remove(KEY_GLOBAL_LOCAL_PORTS)
            editor.remove(KEY_GLOBAL_LOCAL_PORT)
        } else {
            editor.putString(KEY_GLOBAL_LOCAL_PORTS, normalized.joinToString(","))
            editor.putInt(KEY_GLOBAL_LOCAL_PORT, normalized.first())
        }
        editor.apply()
    }

    fun getLocalPort(candidateName: String): Int? {
        val value = preferences.getInt(portKey(candidateName), -1)
        return if (value < 0) null else value
    }

    fun setLocalPort(candidateName: String, port: Int?) {
        val editor = preferences.edit()
        if (port == null) editor.remove(portKey(candidateName)) else editor.putInt(portKey(candidateName), port)
        editor.apply()
    }

    fun getRuleMode(candidateName: String): M2mRuleMode? {
        val raw = preferences.getString(ruleModeKey(candidateName), null) ?: return null
        return M2mRuleMode.entries.firstOrNull { it.name == raw }
    }

    fun setRuleMode(candidateName: String, mode: M2mRuleMode?) {
        val editor = preferences.edit()
        if (mode == null) editor.remove(ruleModeKey(candidateName)) else editor.putString(ruleModeKey(candidateName), mode.name)
        editor.apply()
    }

    fun getLogLevel(candidateName: String): M2mLogLevel? {
        val raw = preferences.getString(logLevelKey(candidateName), null) ?: return null
        return M2mLogLevel.entries.firstOrNull { it.name == raw }
    }

    fun setLogLevel(candidateName: String, level: M2mLogLevel?) {
        val editor = preferences.edit()
        if (level == null) editor.remove(logLevelKey(candidateName)) else editor.putString(logLevelKey(candidateName), level.name)
        editor.apply()
    }

    fun getShowSystemApps(defaultValue: Boolean = false): Boolean {
        return preferences.getBoolean(KEY_SHOW_SYSTEM_APPS, defaultValue)
    }

    fun setShowSystemApps(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_SHOW_SYSTEM_APPS, enabled).apply()
    }

    fun getAppSortMode(): String? {
        return preferences.getString(KEY_APP_SORT_MODE, null)
    }

    fun setAppSortMode(mode: String?) {
        val editor = preferences.edit()
        if (mode == null) editor.remove(KEY_APP_SORT_MODE) else editor.putString(KEY_APP_SORT_MODE, mode)
        editor.apply()
    }

    fun getDownloadProxy(): String? = preferences.getString(KEY_DOWNLOAD_PROXY, null)

    fun setDownloadProxy(proxy: String?) {
        val editor = preferences.edit()
        if (proxy == null) editor.remove(KEY_DOWNLOAD_PROXY) else editor.putString(KEY_DOWNLOAD_PROXY, proxy)
        editor.apply()
    }

    fun getGlobalExcludePackages(): List<String> {
        val raw = preferences.getString(KEY_GLOBAL_EXCLUDE_PACKAGES, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index).trim()
                    if (value.isNotEmpty()) {
                        add(value)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun setGlobalExcludePackages(packages: List<String>) {
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        preferences.edit().putString(KEY_GLOBAL_EXCLUDE_PACKAGES, JSONArray(cleaned).toString()).apply()
    }

    fun getGeoUrlOverride(type: String): String? = preferences.getString(geoUrlKey(type), null)

    fun setGeoUrlOverride(type: String, url: String?) {
        val editor = preferences.edit()
        if (url == null) editor.remove(geoUrlKey(type)) else editor.putString(geoUrlKey(type), url)
        editor.apply()
    }

    fun getOrCreateApiSecret(): String {
        var secret = preferences.getString(KEY_API_SECRET, null)
        if (secret == null) {
            secret = UUID.randomUUID().toString().replace("-", "")
            preferences.edit().putString(KEY_API_SECRET, secret).apply()
        }
        return secret
    }

    fun getUdpRelay(candidateName: String, defaultValue: Boolean = false): Boolean {
        return preferences.getBoolean(udpRelayKey(candidateName), defaultValue)
    }

    fun setUdpRelay(candidateName: String, enabled: Boolean?) {
        val editor = preferences.edit()
        if (enabled == null) editor.remove(udpRelayKey(candidateName)) else editor.putBoolean(udpRelayKey(candidateName), enabled)
        editor.apply()
    }

    fun getIpv6(candidateName: String, defaultValue: Boolean = false): Boolean {
        return preferences.getBoolean(ipv6Key(candidateName), defaultValue)
    }

    fun setIpv6(candidateName: String, enabled: Boolean?) {
        val editor = preferences.edit()
        if (enabled == null) editor.remove(ipv6Key(candidateName)) else editor.putBoolean(ipv6Key(candidateName), enabled)
        editor.apply()
    }

    fun getDnsHijack(candidateName: String, defaultValue: Boolean = true): Boolean {
        return preferences.getBoolean(dnsHijackKey(candidateName), defaultValue)
    }

    fun setDnsHijack(candidateName: String, enabled: Boolean?) {
        val editor = preferences.edit()
        if (enabled == null) editor.remove(dnsHijackKey(candidateName)) else editor.putBoolean(dnsHijackKey(candidateName), enabled)
        editor.apply()
    }

    companion object {
        private const val KEY_GLOBAL_ENABLED = "global_enabled"
        private const val KEY_SELECTION_HISTORY = "selection_history"
        private const val KEY_SWITCH_MODE = "switch_mode"
        private const val KEY_MANUAL_CANDIDATE = "manual_candidate"
        private const val KEY_MANUAL_NETWORK_FP = "manual_network_fingerprint"
        private val historyLock = Any()
        private const val KEY_SWITCH_HISTORY = "switch_history"
        private const val MAX_SWITCH_HISTORY = 20
        private const val KEY_SHOW_SYSTEM_APPS = "show_system_apps"
        private const val KEY_APP_SORT_MODE = "app_sort_mode"
        private const val KEY_DOWNLOAD_PROXY = "download_proxy"
        private const val KEY_GLOBAL_EXCLUDE_PACKAGES = "global_exclude_packages"
        private const val KEY_GLOBAL_LOCAL_PORT = "global_local_port"
        private const val KEY_GLOBAL_LOCAL_PORTS = "global_local_ports"
        private const val KEY_SELECTED_APP_MATCH_PROFILE = "selected_app_match_profile"
        private const val KEY_CUSTOM_APP_MATCH_PROFILES = "custom_app_match_profiles"
        private const val KEY_API_SECRET = "api_secret"

        private fun candidateAppMatchProfileKey(candidateName: String): String =
            "candidate_app_match_profile_${sanitize(candidateName)}"

        private fun profileModeKey(profileName: String): String = "profile_mode_${sanitize(profileName)}"

        private fun profilePackagesKey(profileName: String): String = "profile_packages_${sanitize(profileName)}"

        private fun modeKey(candidateName: String): String = "mode_${sanitize(candidateName)}"

        private fun packagesKey(candidateName: String): String = "packages_${sanitize(candidateName)}"

        private fun portKey(candidateName: String): String = "port_${sanitize(candidateName)}"

        private fun ruleModeKey(candidateName: String): String = "rule_mode_${sanitize(candidateName)}"

        private fun logLevelKey(candidateName: String): String = "log_level_${sanitize(candidateName)}"

        private fun udpRelayKey(candidateName: String): String = "udp_relay_${sanitize(candidateName)}"

        private fun ipv6Key(candidateName: String): String = "ipv6_${sanitize(candidateName)}"

        private fun dnsHijackKey(candidateName: String): String = "dns_hijack_${sanitize(candidateName)}"

        private fun geoUrlKey(type: String): String = "geo_url_${sanitize(type)}"

        private val SANITIZE_KEY_REGEX = Regex("[^a-zA-Z0-9._-]")

        private fun sanitize(value: String): String = value.replace(SANITIZE_KEY_REGEX, "_")
    }
}

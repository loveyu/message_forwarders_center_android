package info.loveyu.mfca.util

import android.content.Context
import android.content.SharedPreferences
import info.loveyu.mfca.constants.ApiConstants
import org.json.JSONObject

class Preferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mfca_prefs", Context.MODE_PRIVATE)

    var port: Int
        get() = prefs.getInt("port", ApiConstants.DEFAULT_PORT)
        set(value) = prefs.edit().putInt("port", value).apply()

    var forwardTarget: String
        get() = prefs.getString("forward_target", "") ?: ""
        set(value) = prefs.edit().putString("forward_target", value).apply()

    var autoStart: Boolean
        get() = prefs.getBoolean("auto_start", false)
        set(value) = prefs.edit().putBoolean("auto_start", value).apply()

    /** 记录用户主动停止服务时的系统 BOOT_COUNT，用于在同一次开机周期内避免看门狗误拉起。 */
    var userStoppedBootCount: Int
        get() = prefs.getInt("user_stopped_boot_count", -1)
        set(value) = prefs.edit().putInt("user_stopped_boot_count", value).apply()

    var receivingEnabled: Boolean
        get() = prefs.getBoolean("receiving_enabled", true)
        set(value) = prefs.edit().putBoolean("receiving_enabled", value).apply()

    var forwardingEnabled: Boolean
        get() = prefs.getBoolean("forwarding_enabled", true)
        set(value) = prefs.edit().putBoolean("forwarding_enabled", value).apply()

    var configFilePath: String
        get() = prefs.getString("config_file_path", "") ?: ""
        set(value) = prefs.edit().putString("config_file_path", value).apply()

    var logLevel: String
        get() = prefs.getString("log_level", "INFO") ?: "INFO"
        set(value) = prefs.edit().putString("log_level", value).apply()

    var logToFile: Boolean
        get() = prefs.getBoolean("log_to_file", false)
        set(value) = prefs.edit().putBoolean("log_to_file", value).apply()

    var logToLogcatAll: Boolean
        get() = prefs.getBoolean("log_to_logcat_all", false)
        set(value) = prefs.edit().putBoolean("log_to_logcat_all", value).apply()

    var maxLogLines: Int
        get() = prefs.getInt("max_log_lines", 1000)
        set(value) = prefs.edit().putInt("max_log_lines", value).apply()

    var themeMode: String
        get() = prefs.getString("theme_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("theme_mode", value).apply()

    var showTabLabel: Boolean
        get() = prefs.getBoolean("show_tab_label", true)
        set(value) = prefs.edit().putBoolean("show_tab_label", value).apply()

    var batteryOptPrompted: Boolean
        get() = prefs.getBoolean("battery_opt_prompted", false)
        set(value) = prefs.edit().putBoolean("battery_opt_prompted", value).apply()

    /** 记录已完成原生电池优化引导的版本号（修复旧版被 OEM 安全中心劫持后永久锁死问题）。 */
    var batteryOptPromptedVersion: Int
        get() = prefs.getInt("battery_opt_prompted_version", 0)
        set(value) = prefs.edit().putInt("battery_opt_prompted_version", value).apply()

    var insecureConfigDownload: Boolean
        get() = prefs.getBoolean("insecure_config_download", false)
        set(value) = prefs.edit().putBoolean("insecure_config_download", value).apply()

    // ── 远程调试 API 持久化配置 ──

    var debugApiPort: Int
        get() = prefs.getInt("debug_api_port", 0)
        set(value) = prefs.edit().putInt("debug_api_port", value).apply()

    var debugApiToken: String
        get() = prefs.getString("debug_api_token", "") ?: ""
        set(value) = prefs.edit().putString("debug_api_token", value).apply()

    var debugApiExpiresAtMs: Long
        get() = prefs.getLong("debug_api_expires_at_ms", 0L)
        set(value) = prefs.edit().putLong("debug_api_expires_at_ms", value).apply()

    var debugTraceEnabled: Boolean
        get() = prefs.getBoolean("debug_trace_enabled", true)
        set(value) = prefs.edit().putBoolean("debug_trace_enabled", value).apply()

    var debugTraceMaxRecords: Int
        get() = prefs.getInt("debug_trace_max_records", 500)
        set(value) = prefs.edit().putInt("debug_trace_max_records", value).apply()

    // ── 终端与 Termux / 专用包集成配置 ──

    var shellDefaultRuntime: String
        get() = prefs.getString("shell_default_runtime", "local") ?: "local"
        set(value) = prefs.edit().putString("shell_default_runtime", value).apply()

    var termuxPackageName: String
        get() = prefs.getString("termux_package_name", "com.termux") ?: "com.termux"
        set(value) = prefs.edit().putString("termux_package_name", value).apply()

    var termuxServiceClass: String
        get() = prefs.getString("termux_service_class", "") ?: ""
        set(value) = prefs.edit().putString("termux_service_class", value).apply()

    var termuxRunCommandAction: String
        get() = prefs.getString("termux_run_command_action", "com.termux.RUN_COMMAND") ?: "com.termux.RUN_COMMAND"
        set(value) = prefs.edit().putString("termux_run_command_action", value).apply()

    var termuxPermission: String
        get() = prefs.getString("termux_permission", "com.termux.permission.RUN_COMMAND") ?: "com.termux.permission.RUN_COMMAND"
        set(value) = prefs.edit().putString("termux_permission", value).apply()

    var termuxWorkDir: String
        get() = prefs.getString("termux_work_dir", "") ?: ""
        set(value) = prefs.edit().putString("termux_work_dir", value).apply()

    fun saveFullConfig(configJson: String) {
        prefs.edit().putString("full_config", configJson).apply()
    }

    fun loadFullConfig(): String? {
        return prefs.getString("full_config", null)
    }

    fun hasConfig(): Boolean {
        return prefs.contains("full_config") && prefs.getString("full_config", null)?.isNotBlank() == true
    }

    fun loadConfigFromJson(jsonString: String): Boolean {
        return try {
            val json = JSONObject(jsonString)
            port = json.optInt("port", port)
            forwardTarget = json.optString("forwardTarget", forwardTarget)
            autoStart = json.optBoolean("autoStart", autoStart)
            receivingEnabled = json.optBoolean("receivingEnabled", receivingEnabled)
            forwardingEnabled = json.optBoolean("forwardingEnabled", forwardingEnabled)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun toJsonString(): String {
        return JSONObject().apply {
            put("port", port)
            put("forwardTarget", forwardTarget)
            put("autoStart", autoStart)
            put("receivingEnabled", receivingEnabled)
            put("forwardingEnabled", forwardingEnabled)
        }.toString()
    }
}

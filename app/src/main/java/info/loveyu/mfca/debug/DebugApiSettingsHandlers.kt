package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.service.setForwardingEnabled
import info.loveyu.mfca.service.setReceivingEnabled
import info.loveyu.mfca.service.setWakeLockEnabled
import info.loveyu.mfca.service.setWifiLockEnabled
import info.loveyu.mfca.ui.theme.ThemeModeManager
import info.loveyu.mfca.util.AppStatusManager
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.cache.IconCacheManager
import info.loveyu.mfca.util.config.ConfigBackupManager
import info.loveyu.mfca.util.config.ConfigDownloader
import info.loveyu.mfca.util.http.HttpDownloader
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API 设置页与配置下载/备份处理器。
 *
 * 与 SettingsActivity / ConfigActivity 复用同一套持久化与运行时管理器，保证行为一致。
 */
internal class DebugApiSettingsHandlers(
    private val context: Context,
    private val controlHandlers: DebugApiControlHandlers,
) {
    companion object {
        private val VALID_THEMES = setOf("auto", "light", "dark")
        private const val MIN_LOG_LINES = 100
        private const val MAX_LOG_LINES = 20_000
        private const val MIN_EXTEND_MINUTES = 1
        private const val MAX_EXTEND_MINUTES = 24 * 60
    }

    private val preferences = Preferences(context)

    // ── 系统设置读取与局部更新 ──

    fun handleGetSettings(): ApiResult {
        return ApiResult.ok(buildSettingsSnapshot())
    }

    fun handleUpdateSettings(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")

        val updated = mutableListOf<String>()

        if (json.has("autoStart")) {
            val enabled = json.optBoolean("autoStart")
            AppStatusManager.setAutoStart(context, enabled)
            updated.add("autoStart")
        }

        if (json.has("showTabLabel")) {
            preferences.showTabLabel = json.optBoolean("showTabLabel")
            updated.add("showTabLabel")
        }

        if (json.has("insecureConfigDownload")) {
            val enabled = json.optBoolean("insecureConfigDownload")
            preferences.insecureConfigDownload = enabled
            updated.add("insecureConfigDownload")
        }

        if (json.has("themeMode")) {
            val mode = json.optString("themeMode", "").trim().lowercase()
            if (mode !in VALID_THEMES) {
                return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 themeMode: $mode（可选: auto, light, dark）",
                )
            }
            ThemeModeManager.setThemeMode(mode, context)
            updated.add("themeMode")
        }

        if (json.has("logLevel")) {
            val rawLevel = json.optString("logLevel", "").trim()
            val level =
                LogLevel.entries.firstOrNull { it.name.equals(rawLevel, ignoreCase = true) }
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 logLevel: $rawLevel（可选: DEBUG, INFO, WARN, ERROR）",
                    )
            LogManager.setLogLevel(level, preferences)
            updated.add("logLevel")
        }

        if (json.has("logToFile")) {
            LogManager.setFileLoggingEnabled(json.optBoolean("logToFile"), preferences)
            updated.add("logToFile")
        }

        if (json.has("logToLogcatAll")) {
            LogManager.setAllLogcatEnabled(json.optBoolean("logToLogcatAll"), preferences)
            updated.add("logToLogcatAll")
        }

        if (json.has("maxLogLines")) {
            val maxLines = json.optInt("maxLogLines", -1)
            if (maxLines !in MIN_LOG_LINES..MAX_LOG_LINES) {
                return ApiResult.error(
                    Status.BAD_REQUEST,
                    "maxLogLines 必须在 $MIN_LOG_LINES..$MAX_LOG_LINES 之间",
                )
            }
            preferences.maxLogLines = maxLines
            LogManager.loadSettings(preferences)
            updated.add("maxLogLines")
        }

        if (json.has("receivingEnabled")) {
            val target = json.optBoolean("receivingEnabled")
            if (ForwardService.isReceivingEnabled != target) {
                val service = ForwardService.serviceInstance
                if (service != null) {
                    service.setReceivingEnabled(target)
                } else {
                    ForwardService.isReceivingEnabled = target
                    preferences.receivingEnabled = target
                    AppStatusManager.updateStatus(context) { it.copy(isReceivingEnabled = target) }
                }
            }
            updated.add("receivingEnabled")
        }

        if (json.has("forwardingEnabled")) {
            val target = json.optBoolean("forwardingEnabled")
            if (ForwardService.isForwardingEnabled != target) {
                val service = ForwardService.serviceInstance
                if (service != null) {
                    service.setForwardingEnabled(target)
                } else {
                    ForwardService.isForwardingEnabled = target
                    preferences.forwardingEnabled = target
                    AppStatusManager.updateStatus(context) { it.copy(isForwardingEnabled = target) }
                }
            }
            updated.add("forwardingEnabled")
        }

        if (json.has("wakeLockEnabled")) {
            val target = json.optBoolean("wakeLockEnabled")
            if (ForwardService.isWakeLockEnabled != target) {
                val service = ForwardService.serviceInstance
                if (service != null) {
                    service.setWakeLockEnabled(target)
                } else {
                    ForwardService.isWakeLockEnabled = target
                    AppStatusManager.updateStatus(context) { it.copy(isWakeLockEnabled = target) }
                }
            }
            updated.add("wakeLockEnabled")
        }

        if (json.has("wifiLockEnabled")) {
            val target = json.optBoolean("wifiLockEnabled")
            if (ForwardService.isWifiLockEnabled != target) {
                val service = ForwardService.serviceInstance
                if (service != null) {
                    service.setWifiLockEnabled(target)
                } else {
                    ForwardService.isWifiLockEnabled = target
                    AppStatusManager.updateStatus(context) { it.copy(isWifiLockEnabled = target) }
                }
            }
            updated.add("wifiLockEnabled")
        }

        if (json.has("debugApiExtendMinutes")) {
            val minutes = json.optInt("debugApiExtendMinutes", -1)
            if (minutes !in MIN_EXTEND_MINUTES..MAX_EXTEND_MINUTES) {
                return ApiResult.error(
                    Status.BAD_REQUEST,
                    "debugApiExtendMinutes 必须在 $MIN_EXTEND_MINUTES..$MAX_EXTEND_MINUTES 之间",
                )
            }
            DebugApiManager.extend(minutes * 60_000L)
            updated.add("debugApiExtendMinutes")
        }

        if (json.has("debugTraceEnabled")) {
            RuleTraceRecorder.setCaptureEnabled(context, json.optBoolean("debugTraceEnabled"))
            updated.add("debugTraceEnabled")
        }

        if (json.has("debugTraceMaxRecords")) {
            val max = json.optInt("debugTraceMaxRecords", -1)
            if (max !in 50..5000) {
                return ApiResult.error(
                    Status.BAD_REQUEST,
                    "debugTraceMaxRecords 必须在 50..5000 之间",
                )
            }
            RuleTraceRecorder.setMaxRecords(context, max)
            updated.add("debugTraceMaxRecords")
        }

        if (updated.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "未提供任何可更新的设置字段")
        }

        LogManager.logInfo("DEBUG_API", "通过调试 API 更新设置: ${updated.joinToString(",")}")
        val data =
            JSONObject().apply {
                put("updated", JSONArray(updated))
                put("settings", buildSettingsSnapshot())
            }
        return ApiResult.ok(data)
    }

    // ── 配置远程下载与备份管理 ──

    fun handleListBackups(): ApiResult {
        val backups = ConfigBackupManager.listBackups(context)
        val items =
            JSONArray(
                backups.map { b ->
                    JSONObject().apply {
                        put("fileName", b.file.name)
                        put("displayName", b.displayName)
                        put("timestampMs", b.timestamp.time)
                        put("sizeBytes", b.file.length())
                    }
                },
            )
        return ApiResult.ok(
            JSONObject().apply {
                put("count", backups.size)
                put("items", items)
            },
        )
    }

    fun handleRestoreBackup(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val fileName = json.optString("fileName", "").trim()
        if (fileName.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 fileName")
        }
        val target =
            ConfigBackupManager.listBackups(context).firstOrNull { it.file.name == fileName }
                ?: return ApiResult.error(Status.NOT_FOUND, "未找到备份文件: $fileName")

        val yamlContent =
            ConfigBackupManager.restoreBackup(target)
                ?: return ApiResult.error(Status.INTERNAL_ERROR, "读取备份文件失败: $fileName")

        val apply = json.optBoolean("apply", true)
        val persist = json.optBoolean("persist", true)
        if (!apply) {
            if (persist) {
                preferences.saveFullConfig(yamlContent)
            }
            return ApiResult.ok(
                JSONObject().apply {
                    put("fileName", fileName)
                    put("restored", true)
                    put("persisted", persist)
                    put("applied", false)
                    put("yaml", yamlContent)
                },
            )
        }

        val applyResult =
            controlHandlers.handleApplyConfig(
                query = mapOf("persist" to persist.toString()),
                body = yamlContent,
            )
        if (applyResult.body.optBoolean("ok", false)) {
            applyResult.body.optJSONObject("data")?.put("restoredFrom", fileName)
        }
        return applyResult
    }

    fun handleDownloadConfig(body: String): ApiResult {
        val json =
            if (body.isBlank()) {
                JSONObject()
            } else {
                parseJsonObjectOrNull(body)
                    ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
            }
        val rawUrl = json.optString("url", "").trim()
        val savedUrl = preferences.configFilePath.trim().ifEmpty { ForwardService.currentConfigUrl.trim() }
        val url =
            when {
                rawUrl.isEmpty() -> savedUrl
                isRedactedUrlEcho(rawUrl, savedUrl) -> {
                    LogManager.logWarn("DEBUG_API", "下载配置收到脱敏 URL 回传，自动回退本地已保存配置 URL")
                    savedUrl
                }
                hasRedactedUrlPlaceholder(rawUrl) -> {
                    return ApiResult.error(
                        Status.BAD_REQUEST,
                        "URL 包含脱敏占位符（***），请填写完整 URL 或留空以复用本地已保存配置 URL",
                    )
                }
                else -> rawUrl
            }
        if (url.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少 url 参数且本地未保存默认 configUrl")
        }
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return ApiResult.error(Status.BAD_REQUEST, "远程调试下载配置仅支持 http:// 或 https:// URL")
        }

        val insecure =
            if (json.has("insecure") && !json.isNull("insecure")) {
                json.optBoolean("insecure")
            } else {
                preferences.insecureConfigDownload
            }
        val apply = json.optBoolean("apply", true)
        val persist = json.optBoolean("persist", true)
        val backup = json.optBoolean("backup", true)

        val downloadedYaml =
            try {
                ConfigDownloader.downloadConfigSync(context, url, insecure)
            } catch (e: Exception) {
                return ApiResult.error(
                    Status.INTERNAL_ERROR,
                    "下载配置失败: ${e.message ?: e::class.java.simpleName}",
                )
            }

        val validation = controlHandlers.validateYamlDetailed(downloadedYaml)
        if (!validation.valid) {
            return ApiResult.error(Status.BAD_REQUEST, "下载的配置校验失败", validation.toJson())
        }

        var backupFileName: String? = null
        if (backup) {
            val previousYaml = preferences.loadFullConfig()
            if (!previousYaml.isNullOrBlank()) {
                backupFileName = ConfigBackupManager.backupCurrentConfig(context, previousYaml)?.file?.name
            }
        }

        if (!apply) {
            if (persist) {
                preferences.saveFullConfig(downloadedYaml)
                preferences.configFilePath = url
            }
            return ApiResult.ok(
                JSONObject().apply {
                    put("downloaded", true)
                    put("url", info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url))
                    put("insecure", insecure)
                    put("length", downloadedYaml.length)
                    put("persisted", persist)
                    put("applied", false)
                    if (backupFileName != null) put("backupFile", backupFileName)
                    put("validation", validation.toJson())
                    put("yaml", downloadedYaml)
                },
            )
        }

        val applyResult =
            controlHandlers.handleApplyConfig(
                query = mapOf("persist" to persist.toString(), "configUrl" to url),
                body = downloadedYaml,
            )
        if (applyResult.body.optBoolean("ok", false)) {
            applyResult.body.optJSONObject("data")?.apply {
                put("downloaded", true)
                put("url", info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url))
                put("insecure", insecure)
                if (backupFileName != null) put("backupFile", backupFileName)
            }
        }
        return applyResult
    }

    // ── 快照组装 ──

    private fun buildSettingsSnapshot(): JSONObject {
        val status = AppStatusManager.loadStatus(context)
        val backupsCount = ConfigBackupManager.listBackups(context).size
        val (iconCount, iconBytes) = IconCacheManager.getInstance(context).getCacheStats()
        val debugState = DebugApiManager.state.value

        return JSONObject().apply {
            put("autoStart", status.autoStart)
            put("showTabLabel", preferences.showTabLabel)
            put("insecureConfigDownload", preferences.insecureConfigDownload)
            put("themeMode", ThemeModeManager.themeMode.value)
            put("logLevel", LogManager.getLogLevel().name)
            put("logToFile", LogManager.isFileLoggingEnabled())
            put("logToLogcatAll", LogManager.isAllLogcatEnabled())
            put("maxLogLines", preferences.maxLogLines)
            put("receivingEnabled", ForwardService.isReceivingEnabled)
            put("forwardingEnabled", ForwardService.isForwardingEnabled)
            put("wakeLockEnabled", ForwardService.isWakeLockEnabled)
            put("wifiLockEnabled", ForwardService.isWifiLockEnabled)
            put("configUrl", info.loveyu.mfca.util.SensitiveRedactor.redactUrl(preferences.configFilePath))
            put("backupCount", backupsCount)
            put(
                "iconCache",
                JSONObject().apply {
                    put("count", iconCount)
                    put("sizeBytes", iconBytes)
                },
            )
            put(
                "debugApi",
                JSONObject().apply {
                    put("running", debugState.isRunning)
                    put("port", debugState.port)
                    put("expiresAtMs", debugState.expiresAtMs)
                    put("remainingSec", debugState.remainingMs() / 1000L)
                    put("lanAddresses", JSONArray(debugState.lanAddresses))
                },
            )
            put("debugTraceEnabled", RuleTraceRecorder.captureEnabled)
            put("debugTraceMaxRecords", RuleTraceRecorder.maxRecords)
        }
    }
}

/**
 * 判断客户端提交的 URL 是否只是本地已保存 URL 经脱敏后的展示值回传，
 * 避免 Web/CLI 直接提交展示值覆盖本地完整凭据 URL。
 */
internal fun isRedactedUrlEcho(candidate: String?, savedUrl: String?): Boolean {
    val trimmed = candidate?.trim().orEmpty()
    val saved = savedUrl?.trim().orEmpty()
    if (trimmed.isEmpty() || saved.isEmpty()) return false
    val redactedSaved = info.loveyu.mfca.util.SensitiveRedactor.redactUrl(saved)
    return trimmed == redactedSaved && trimmed != saved
}

/** 判断 URL 是否包含脱敏占位符（如 userinfo 或 query 参数被替换为 `***`），防止误提交或持久化残缺凭据。 */
internal fun hasRedactedUrlPlaceholder(candidate: String?): Boolean {
    val trimmed = candidate?.trim().orEmpty()
    if (!trimmed.contains("***")) return false
    return trimmed.contains("://***@") || trimmed.contains(":***@") || trimmed.contains("=***")
}

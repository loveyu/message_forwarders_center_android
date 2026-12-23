package info.loveyu.mfca.tools

import info.loveyu.mfca.util.LogManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 持久化的程序运行状态检查项。 */
internal data class AppCheckTarget(
    val id: String,
    val name: String,
    val packageName: String,
    val checkNotification: Boolean = true,
    val filePathTemplate: String = "",
    val maxFileAgeSeconds: Long = 0L,
    val tcpHost: String = "",
    val tcpPort: Int = 0,
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("name", name)
            put("packageName", packageName)
            put("checkNotification", checkNotification)
            put("filePathTemplate", filePathTemplate)
            put("maxFileAgeSeconds", maxFileAgeSeconds)
            put("tcpHost", tcpHost)
            put("tcpPort", tcpPort)
            put("enabled", enabled)
        }

    companion object {
        fun fromJson(obj: JSONObject): AppCheckTarget? {
            val pkg = obj.optString("packageName", "").trim()
            val name = obj.optString("name", "").trim()
            if (pkg.isEmpty() && name.isEmpty()) return null
            val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
            return AppCheckTarget(
                id = id,
                name = name.ifEmpty { pkg },
                packageName = pkg,
                checkNotification = obj.optBoolean("checkNotification", true),
                filePathTemplate = obj.optString("filePathTemplate", "").trim(),
                maxFileAgeSeconds = obj.optLong("maxFileAgeSeconds", 0L).coerceAtLeast(0L),
                tcpHost = obj.optString("tcpHost", "").trim(),
                tcpPort = obj.optInt("tcpPort", 0).coerceIn(0, 65535),
                enabled = obj.optBoolean("enabled", true),
            )
        }
    }
}

/** 单条程序运行状态检查结果。 */
internal data class AppCheckTargetResult(
    val target: AppCheckTarget,
    val status: String,
    val summary: String,
    val installed: Boolean,
    val versionName: String?,
    val appEnabled: Boolean,
    val forceStopped: Boolean,
    val ongoingNotificationCount: Int,
    val activeNotificationCount: Int,
    val notificationTitles: List<String>,
    val resolvedFilePath: String?,
    val fileExists: Boolean?,
    val fileSizeBytes: Long?,
    val fileLastModifiedMs: Long?,
    val fileAgeSeconds: Long?,
    val fileFresh: Boolean?,
    val tcpReachable: Boolean?,
    val tcpLatencyMs: Long?,
    val tcpError: String?,
    val checkedAtMs: Long,
    val invalidTarget: Boolean = false,
    val probeWarning: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("target", target.toJson())
            put("status", status)
            put("summary", summary)
            put("invalidTarget", invalidTarget)
            put("probeWarning", probeWarning ?: JSONObject.NULL)
            put("installed", installed)
            put("versionName", versionName ?: JSONObject.NULL)
            put("appEnabled", appEnabled)
            put("forceStopped", forceStopped)
            put("ongoingNotificationCount", ongoingNotificationCount)
            put("activeNotificationCount", activeNotificationCount)
            put("notificationTitles", JSONArray(notificationTitles))
            put("resolvedFilePath", resolvedFilePath ?: JSONObject.NULL)
            put("fileExists", fileExists ?: JSONObject.NULL)
            put("fileSizeBytes", fileSizeBytes ?: JSONObject.NULL)
            put("fileLastModifiedMs", fileLastModifiedMs ?: JSONObject.NULL)
            put("fileAgeSeconds", fileAgeSeconds ?: JSONObject.NULL)
            put("fileFresh", fileFresh ?: JSONObject.NULL)
            put("tcpReachable", tcpReachable ?: JSONObject.NULL)
            put("tcpLatencyMs", tcpLatencyMs ?: JSONObject.NULL)
            put("tcpError", tcpError ?: JSONObject.NULL)
            put("checkedAtMs", checkedAtMs)
        }
}

/** 当前系统通知栏中持有常驻（ongoing）通知的应用摘要。 */
internal data class OngoingAppItem(
    val packageName: String,
    val appName: String,
    val systemApp: Boolean,
    val ongoingCount: Int,
    val totalCount: Int,
    val titles: List<String>,
    val latestPostTimeMs: Long,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("packageName", packageName)
            put("appName", appName)
            put("systemApp", systemApp)
            put("ongoingCount", ongoingCount)
            put("totalCount", totalCount)
            put("titles", JSONArray(titles))
            put("latestPostTimeMs", latestPostTimeMs)
        }
}

/** 已安装应用轻量摘要，供新增程序检查项时搜索选择包名。 */
internal data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val versionName: String?,
    val systemApp: Boolean,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("packageName", packageName)
            put("appName", appName)
            put("versionName", versionName ?: JSONObject.NULL)
            put("systemApp", systemApp)
        }
}

/** 一次批量程序状态检查的完整输出。 */
internal data class AppCheckRunResult(
    val checkedAtMs: Long,
    val notificationAccessEnabled: Boolean,
    val notificationServiceConnected: Boolean,
    val results: List<AppCheckTargetResult>,
    val ongoingApps: List<OngoingAppItem>,
    val storagePermissionGranted: Boolean = true,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("checkedAtMs", checkedAtMs)
            put("notificationAccessEnabled", notificationAccessEnabled)
            put("notificationServiceConnected", notificationServiceConnected)
            put("storagePermissionGranted", storagePermissionGranted)
            put("results", JSONArray().apply { results.forEach { put(it.toJson()) } })
            put("ongoingApps", JSONArray().apply { ongoingApps.forEach { put(it.toJson()) } })
        }
}

/** 程序运行状态检查清单原子文件读写。 */
internal object AppCheckTargetStore {
    private const val TAG = "APP_CHECK"

    fun readTargets(file: File): List<AppCheckTarget> {
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    AppCheckTarget.fromJson(obj)?.let { add(it) }
                }
            }
        } catch (e: Exception) {
            LogManager.logWarn(TAG, "读取程序检查清单失败，回退空清单: ${e.message}")
            emptyList()
        }
    }

    fun writeTargetsAtomic(file: File, targets: List<AppCheckTarget>) {
        val arr = JSONArray()
        targets.forEach { arr.put(it.toJson()) }
        val bytes = arr.toString(2).toByteArray(Charsets.UTF_8)
        val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                FileOutputStream(file).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                tmp.delete()
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            LogManager.logWarn(TAG, "保存程序检查清单失败: ${e.message}")
            throw IOException("保存程序检查清单失败: ${e.message}", e)
        }
    }

    /** 将本地检查清单转为可直接粘贴到主配置的 `inputs.appMonitor` YAML 片段。 */
    fun buildAppMonitorYamlSnippet(targets: List<AppCheckTarget>): String =
        buildString {
            appendLine("inputs:")
            appendLine("  appMonitor:")
            appendLine("    - name: app_monitor")
            appendLine("      checkInterval: 5m")
            appendLine("      targets:")
            targets.forEach { t ->
                appendLine("        - id: ${yamlQuote(t.packageName.ifBlank { t.id })}")
                appendLine("          name: ${yamlQuote(t.name)}")
                if (t.packageName.isNotBlank()) appendLine("          packageName: ${yamlQuote(t.packageName)}")
                if (!t.enabled) appendLine("          enabled: false")
                if (!t.checkNotification) appendLine("          checkNotification: false")
                if (t.filePathTemplate.isNotBlank()) {
                    appendLine("          filePathTemplate: ${yamlQuote(t.filePathTemplate)}")
                    if (t.maxFileAgeSeconds > 0L) appendLine("          maxFileAgeSeconds: ${t.maxFileAgeSeconds}")
                }
                if (t.tcpPort in 1..65535) {
                    if (t.tcpHost.isNotBlank()) appendLine("          tcpHost: ${yamlQuote(t.tcpHost)}")
                    appendLine("          tcpPort: ${t.tcpPort}")
                }
                appendLine("          emitEvent: onChange")
                appendLine("          failureThreshold: 2")
                appendLine("          notifyOnError: true")
            }
        }.trimEnd()

    private fun yamlQuote(raw: String): String {
        val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }
}

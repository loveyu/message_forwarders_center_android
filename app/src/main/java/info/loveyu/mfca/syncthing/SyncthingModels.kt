package info.loveyu.mfca.syncthing

import org.json.JSONArray
import org.json.JSONObject

/** Syncthing 运行模式（自动跟随主配置条件 / 手动强制开启 / 手动强制停止）。 */
internal enum class SyncthingControlMode(val key: String, val label: String) {
    AUTO("auto", "跟随配置/条件"),
    FORCE_START("force_start", "手动常开"),
    FORCE_STOP("force_stop", "手动停止"),
    ;

    companion object {
        fun fromKey(raw: String?): SyncthingControlMode {
            val normalized = raw?.trim()?.lowercase()
            return entries.firstOrNull { it.key == normalized } ?: AUTO
        }
    }
}

/** 单个同步目录的轻量状态摘要。 */
internal data class SyncthingFolderSummary(
    val id: String,
    val label: String,
    val path: String,
    val paused: Boolean,
    val state: String,
    val needItems: Long,
    val globalFiles: Long,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("label", label)
            put("path", path)
            put("paused", paused)
            put("state", state)
            put("needItems", needItems)
            put("globalFiles", globalFiles)
        }
}

/** Syncthing 插件运行状态快照（由独立进程快照文件 + 可选本地 REST API 组合而成）。 */
internal data class SyncthingStatus(
    val installed: Boolean,
    val hasBackupSo: Boolean,
    val loaded: Boolean,
    val running: Boolean,
    val pid: Int,
    val version: String?,
    val deviceId: String?,
    val guiPort: Int,
    val guiUrl: String,
    val soPath: String,
    val soSizeBytes: Long,
    val homeDir: String,
    val logFile: String,
    val controlMode: SyncthingControlMode,
    val conditionMatched: Boolean,
    val conditionReason: String?,
    val connectedDevices: Int,
    val totalDevices: Int,
    val folders: List<SyncthingFolderSummary>,
    val error: String?,
    val updatedAtMs: Long,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("installed", installed)
            put("hasBackupSo", hasBackupSo)
            put("loaded", loaded)
            put("running", running)
            put("pid", pid)
            put("version", version ?: JSONObject.NULL)
            put("deviceId", deviceId ?: JSONObject.NULL)
            put("guiPort", guiPort)
            put("guiUrl", guiUrl)
            put("soPath", soPath)
            put("soSizeBytes", soSizeBytes)
            put("homeDir", homeDir)
            put("logFile", logFile)
            put("controlMode", controlMode.key)
            put("conditionMatched", conditionMatched)
            put("conditionReason", conditionReason ?: JSONObject.NULL)
            put("connectedDevices", connectedDevices)
            put("totalDevices", totalDevices)
            put("folderCount", folders.size)
            put("folders", JSONArray(folders.map { it.toJsonObject() }))
            put("error", error ?: JSONObject.NULL)
            put("updatedAtMs", updatedAtMs)
        }
}

/** 备份导出结果。 */
internal data class SyncthingBackupExportResult(
    val outputPath: String,
    val sizeBytes: Long,
    val encrypted: Boolean,
    val includedIndexDb: Boolean,
    val fileCount: Int,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("outputPath", outputPath)
            put("sizeBytes", sizeBytes)
            put("encrypted", encrypted)
            put("includedIndexDb", includedIndexDb)
            put("fileCount", fileCount)
        }
}

/** 备份导入结果。 */
internal data class SyncthingBackupImportResult(
    val sourcePath: String,
    val encrypted: Boolean,
    val restoredIndexDb: Boolean,
    val guiPort: Int,
    val backupDir: String?,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("sourcePath", sourcePath)
            put("encrypted", encrypted)
            put("restoredIndexDb", restoredIndexDb)
            put("guiPort", guiPort)
            put("backupDir", backupDir ?: JSONObject.NULL)
        }
}

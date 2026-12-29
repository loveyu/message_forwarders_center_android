package info.loveyu.mfca.ui.syncthing

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import info.loveyu.mfca.syncthing.SyncthingBackupManager
import info.loveyu.mfca.syncthing.SyncthingDashboardSnapshot
import info.loveyu.mfca.syncthing.SyncthingDeviceConfig
import info.loveyu.mfca.syncthing.SyncthingFolderConfig
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.syncthing.SyncthingRestAdminClient
import info.loveyu.mfca.syncthing.SyncthingStatus
import info.loveyu.mfca.ui.tools.SyncthingExportDialog
import info.loveyu.mfca.ui.tools.SyncthingImportDialog
import info.loveyu.mfca.ui.tools.SyncthingInstallDialog
import info.loveyu.mfca.ui.tools.SyncthingResetIndexDialog

internal enum class SyncthingManageTab(val label: String) {
    FOLDERS("目录"),
    DEVICES("设备"),
    CHANGES("变更"),
    STATUS("状态"),
    ;

    companion object {
        fun parseOrDefault(raw: String?): SyncthingManageTab {
            val key = raw?.trim()?.lowercase() ?: return FOLDERS
            return when (key) {
                "folders", "folder", "0" -> FOLDERS
                "devices", "device", "1" -> DEVICES
                "changes", "recent", "2" -> CHANGES
                "status", "settings", "3" -> STATUS
                else -> FOLDERS
            }
        }
    }
}

internal data class FolderEditorState(val config: SyncthingFolderConfig, val isNew: Boolean)

internal data class DeviceEditorState(
    val config: SyncthingDeviceConfig,
    val sharedFolderIds: Set<String>,
    val isNew: Boolean,
)

internal data class DestructiveFolderOp(val folder: SyncthingFolderDetail, val isRevert: Boolean)

internal data class SyncthingModalState(
    val showQr: Boolean = false,
    val showMaintenanceSheet: Boolean = false,
    val folderEditor: FolderEditorState? = null,
    val deviceEditor: DeviceEditorState? = null,
    val ignoresFolder: SyncthingFolderDetail? = null,
    val errorsFolder: SyncthingFolderDetail? = null,
    val destructiveFolderOp: DestructiveFolderOp? = null,
    val showOptions: Boolean = false,
    val showExport: Boolean = false,
    val showImport: Boolean = false,
    val showInstall: Boolean = false,
    val showResetIndex: Boolean = false,
    val showRollbackConfirm: Boolean = false,
)

/** 集中渲染 Syncthing 管理页的所有编辑/维护弹窗，保持主屏文件简洁。 */
@Composable
internal fun SyncthingManageDialogHost(
    context: Context,
    status: SyncthingStatus?,
    dashboard: SyncthingDashboardSnapshot?,
    busy: Boolean,
    modal: SyncthingModalState,
    onUpdateModal: ((SyncthingModalState) -> SyncthingModalState) -> Unit,
    onRunAction: (String, () -> Result<Any?>) -> Unit,
) {
    val myDeviceId = dashboard?.overview?.myId?.ifBlank { status?.deviceId.orEmpty() } ?: status?.deviceId.orEmpty()

    if (modal.showQr && myDeviceId.isNotBlank()) {
        SyncthingDeviceQrDialog(
            deviceId = myDeviceId,
            deviceName = dashboard?.overview?.localDeviceName.orEmpty(),
            onDismiss = { onUpdateModal { it.copy(showQr = false) } },
        )
    }
    if (modal.showMaintenanceSheet && status != null) {
        SyncthingMaintenanceActionDialog(
            status = status,
            onDismiss = { onUpdateModal { it.copy(showMaintenanceSheet = false) } },
            onInstall = { onUpdateModal { it.copy(showMaintenanceSheet = false, showInstall = true) } },
            onRollback = {
                onUpdateModal { it.copy(showMaintenanceSheet = false, showRollbackConfirm = true) }
            },
            onImport = { onUpdateModal { it.copy(showMaintenanceSheet = false, showImport = true) } },
            onExport = { onUpdateModal { it.copy(showMaintenanceSheet = false, showExport = true) } },
            onResetIndex = { onUpdateModal { it.copy(showMaintenanceSheet = false, showResetIndex = true) } },
        )
    }
    modal.folderEditor?.let { ed ->
        SyncthingFolderEditorDialog(
            initial = ed.config,
            isNew = ed.isNew,
            busy = busy,
            availableDevices = dashboard?.devices.orEmpty(),
            onDismiss = { onUpdateModal { it.copy(folderEditor = null) } },
            onSave = { updated ->
                if (busy) return@SyncthingFolderEditorDialog
                onUpdateModal { it.copy(folderEditor = null) }
                onRunAction(if (ed.isNew) "添加目录" else "保存目录") {
                    SyncthingRestAdminClient.upsertFolder(context, updated, ed.isNew, myDeviceId)
                }
            },
            onDelete =
                if (ed.isNew) null
                else {
                    {
                        if (!busy) {
                            onUpdateModal { it.copy(folderEditor = null) }
                            onRunAction("移除目录") { SyncthingRestAdminClient.deleteFolder(context, ed.config.id) }
                        }
                    }
                },
        )
    }
    modal.deviceEditor?.let { ed ->
        SyncthingDeviceEditorDialog(
            initial = ed.config,
            initialSharedFolderIds = ed.sharedFolderIds,
            isNew = ed.isNew,
            busy = busy,
            availableFolders = dashboard?.folders.orEmpty(),
            onDismiss = { onUpdateModal { it.copy(deviceEditor = null) } },
            onSave = { updated, shared ->
                if (busy) return@SyncthingDeviceEditorDialog
                onUpdateModal { it.copy(deviceEditor = null) }
                onRunAction(if (ed.isNew) "添加设备" else "保存设备") {
                    SyncthingRestAdminClient.upsertDevice(context, updated, shared, ed.isNew)
                }
            },
            onDelete =
                if (ed.isNew) null
                else {
                    {
                        if (!busy) {
                            onUpdateModal { it.copy(deviceEditor = null) }
                            onRunAction("移除设备") { SyncthingRestAdminClient.deleteDevice(context, ed.config.deviceId) }
                        }
                    }
                },
        )
    }
    modal.destructiveFolderOp?.let { op ->
        AlertDialog(
            onDismissRequest = { onUpdateModal { it.copy(destructiveFolderOp = null) } },
            title = { Text(if (op.isRevert) "确认还原本地更改" else "确认覆盖远端更改") },
            text = {
                Text(
                    if (op.isRevert) {
                        "将永久丢弃并回滚目录「${op.folder.displayLabel}」中的所有本地新增和修改文件，以对齐远端版本。此操作不可撤销，确定继续吗？"
                    } else {
                        "将以本机目录「${op.folder.displayLabel}」为准强制覆盖其他远端设备的变更。此操作不可撤销，确定继续吗？"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        onUpdateModal { it.copy(destructiveFolderOp = null) }
                        onRunAction(if (op.isRevert) "还原本地更改" else "覆盖远端更改") {
                            if (op.isRevert) SyncthingRestAdminClient.revertFolder(context, op.folder.config.id)
                            else SyncthingRestAdminClient.overrideFolder(context, op.folder.config.id)
                        }
                    },
                ) { Text(if (op.isRevert) "确认还原" else "确认覆盖", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { onUpdateModal { it.copy(destructiveFolderOp = null) } }) { Text("取消") } },
        )
    }
    modal.ignoresFolder?.let { f ->
        SyncthingIgnoresDialog(
            folder = f,
            busy = busy,
            onDismiss = { onUpdateModal { it.copy(ignoresFolder = null) } },
            onSave = { lines ->
                if (busy) return@SyncthingIgnoresDialog
                onUpdateModal { it.copy(ignoresFolder = null) }
                onRunAction("保存忽略规则") { SyncthingRestAdminClient.saveFolderIgnores(context, f.config.id, lines) }
            },
        )
    }
    modal.errorsFolder?.let { f ->
        SyncthingFolderErrorsDialog(folder = f, onDismiss = { onUpdateModal { it.copy(errorsFolder = null) } })
    }
    if (modal.showOptions && dashboard != null) {
        SyncthingOptionsDialog(
            initial = dashboard.options,
            busy = busy,
            onDismiss = { onUpdateModal { it.copy(showOptions = false) } },
            onSave = { updated ->
                if (busy) return@SyncthingOptionsDialog
                onUpdateModal { it.copy(showOptions = false) }
                onRunAction("保存核心选项") { SyncthingRestAdminClient.saveOptions(context, updated, myDeviceId) }
            },
        )
    }
    if (modal.showExport) {
        SyncthingExportDialog(
            onDismiss = { onUpdateModal { it.copy(showExport = false) } },
            onConfirm = { path, pwd, includeIndex ->
                onUpdateModal { it.copy(showExport = false) }
                onRunAction("导出备份") { SyncthingBackupManager.exportBackup(context, path, pwd, includeIndex) }
            },
        )
    }
    if (modal.showImport) {
        SyncthingImportDialog(
            onDismiss = { onUpdateModal { it.copy(showImport = false) } },
            onConfirm = { path, pwd ->
                onUpdateModal { it.copy(showImport = false) }
                onRunAction("导入备份") { SyncthingBackupManager.importBackup(context, path, pwd, SyncthingPluginManager.activeGuiPort()) }
            },
        )
    }
    if (modal.showInstall) {
        SyncthingInstallDialog(
            initialSource = SyncthingPluginManager.activeCoreUrl(),
            onDismiss = { onUpdateModal { it.copy(showInstall = false) } },
            onConfirm = { src ->
                onUpdateModal { it.copy(showInstall = false) }
                onRunAction("安装插件") { SyncthingPluginManager.installOrUpdatePlugin(context, src) }
            },
        )
    }
    if (modal.showResetIndex) {
        SyncthingResetIndexDialog(
            onDismiss = { onUpdateModal { it.copy(showResetIndex = false) } },
            onConfirm = {
                onUpdateModal { it.copy(showResetIndex = false) }
                onRunAction("重置索引库") { SyncthingBackupManager.resetIndexDatabase(context) }
            },
        )
    }
    if (modal.showRollbackConfirm) {
        AlertDialog(
            onDismissRequest = { onUpdateModal { it.copy(showRollbackConfirm = false) } },
            title = { Text("确认回滚 Syncthing 插件") },
            text = { Text("将使用上次更新前保留的备份 (.so.bak) 覆盖当前插件并重启服务，回滚后备份文件将被移除。确定继续吗？") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        onUpdateModal { it.copy(showRollbackConfirm = false) }
                        onRunAction("回滚插件") { SyncthingPluginManager.rollbackPlugin(context) }
                    },
                ) { Text("确认回滚", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { onUpdateModal { it.copy(showRollbackConfirm = false) } }) { Text("取消") } },
        )
    }
}

package info.loveyu.mfca.ui.syncthing

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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

internal data class SyncthingModalState(
    val showQr: Boolean = false,
    val showMaintenanceSheet: Boolean = false,
    val folderEditor: FolderEditorState? = null,
    val deviceEditor: DeviceEditorState? = null,
    val ignoresFolder: SyncthingFolderDetail? = null,
    val errorsFolder: SyncthingFolderDetail? = null,
    val showOptions: Boolean = false,
    val showExport: Boolean = false,
    val showImport: Boolean = false,
    val showInstall: Boolean = false,
    val showResetIndex: Boolean = false,
)

/** 集中渲染 Syncthing 管理页的所有编辑/维护弹窗，保持主屏文件简洁。 */
@Composable
internal fun SyncthingManageDialogHost(
    context: Context,
    status: SyncthingStatus?,
    dashboard: SyncthingDashboardSnapshot?,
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
                onUpdateModal { it.copy(showMaintenanceSheet = false) }
                onRunAction("回滚插件") { SyncthingPluginManager.rollbackPlugin(context) }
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
            availableDevices = dashboard?.devices.orEmpty(),
            onDismiss = { onUpdateModal { it.copy(folderEditor = null) } },
            onSave = { updated ->
                onUpdateModal { it.copy(folderEditor = null) }
                onRunAction(if (ed.isNew) "添加目录" else "保存目录") {
                    SyncthingRestAdminClient.upsertFolder(context, updated, ed.isNew, myDeviceId)
                }
            },
            onDelete =
                if (ed.isNew) null
                else {
                    {
                        onUpdateModal { it.copy(folderEditor = null) }
                        onRunAction("移除目录") { SyncthingRestAdminClient.deleteFolder(context, ed.config.id) }
                    }
                },
        )
    }
    modal.deviceEditor?.let { ed ->
        SyncthingDeviceEditorDialog(
            initial = ed.config,
            initialSharedFolderIds = ed.sharedFolderIds,
            isNew = ed.isNew,
            availableFolders = dashboard?.folders.orEmpty(),
            onDismiss = { onUpdateModal { it.copy(deviceEditor = null) } },
            onSave = { updated, shared ->
                onUpdateModal { it.copy(deviceEditor = null) }
                onRunAction(if (ed.isNew) "添加设备" else "保存设备") {
                    SyncthingRestAdminClient.upsertDevice(context, updated, shared, ed.isNew)
                }
            },
            onDelete =
                if (ed.isNew) null
                else {
                    {
                        onUpdateModal { it.copy(deviceEditor = null) }
                        onRunAction("移除设备") { SyncthingRestAdminClient.deleteDevice(context, ed.config.deviceId) }
                    }
                },
        )
    }
    modal.ignoresFolder?.let { f ->
        SyncthingIgnoresDialog(
            folder = f,
            onDismiss = { onUpdateModal { it.copy(ignoresFolder = null) } },
            onSave = { lines ->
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
            onDismiss = { onUpdateModal { it.copy(showOptions = false) } },
            onSave = { updated ->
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
}

@Composable
private fun SyncthingMaintenanceActionDialog(
    status: SyncthingStatus,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
    onRollback: () -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onResetIndex: () -> Unit,
) {
    val canOperateData = !status.running
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件与数据迁移") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                MaintenanceOptionRow(if (status.installed) "更新插件 (.so)" else "安装插件 (.so)", "从下载链接或本地文件安装", true, onInstall)
                if (status.hasBackupSo) {
                    HorizontalDivider()
                    MaintenanceOptionRow("回滚上一版本插件", "恢复上次替换前保留的 .so.bak", true, onRollback)
                }
                HorizontalDivider()
                MaintenanceOptionRow("导入备份 ZIP", if (canOperateData) "兼容 syncthing-android 导出包" else "需先停止 Syncthing 服务", canOperateData, onImport)
                HorizontalDivider()
                MaintenanceOptionRow("导出备份 ZIP", if (canOperateData) "导出配置、密钥与可选索引库" else "需先停止 Syncthing 服务", canOperateData, onExport)
                HorizontalDivider()
                MaintenanceOptionRow("重置索引数据库", if (canOperateData) "清理 index-v2 并在下次启动重扫" else "需先停止 Syncthing 服务", canOperateData, onResetIndex)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun MaintenanceOptionRow(title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit) {
    val alphaColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Column(
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = alphaColor)
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 顶栏更多菜单（全局批量操作与高级入口，避免在页面中重复平铺按钮）。 */
@Composable
internal fun SyncthingOverflowMenu(
    expanded: Boolean,
    running: Boolean,
    onDismiss: () -> Unit,
    onOpenWebGui: () -> Unit,
    onShowQr: () -> Unit,
    onRescanAll: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (running) {
            DropdownMenuItem(text = { Text("全部重新扫描") }, onClick = { onDismiss(); onRescanAll() })
            DropdownMenuItem(text = { Text("全部暂停") }, onClick = { onDismiss(); onPauseAll() })
            DropdownMenuItem(text = { Text("全部恢复") }, onClick = { onDismiss(); onResumeAll() })
            DropdownMenuItem(text = { Text("本机二维码") }, onClick = { onDismiss(); onShowQr() })
            DropdownMenuItem(text = { Text("打开 Web GUI") }, onClick = { onDismiss(); onOpenWebGui() })
        }
        DropdownMenuItem(text = { Text("日志中心") }, onClick = { onDismiss(); onOpenLogs() })
    }
}

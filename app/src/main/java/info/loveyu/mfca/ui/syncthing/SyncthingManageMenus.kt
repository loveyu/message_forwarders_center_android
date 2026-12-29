package info.loveyu.mfca.ui.syncthing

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
import info.loveyu.mfca.syncthing.SyncthingStatus

/** 插件安装/回滚、备份导入导出与索引重置二级操作菜单弹窗。 */
@Composable
internal fun SyncthingMaintenanceActionDialog(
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
    Column(modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp)) {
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

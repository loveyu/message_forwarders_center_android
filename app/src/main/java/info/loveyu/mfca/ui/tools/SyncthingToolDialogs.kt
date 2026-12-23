package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingPaths

/** 备份导出弹窗（支持可选密码加密，默认不加密；要求服务已停止）。 */
@Composable
internal fun SyncthingExportDialog(
    onDismiss: () -> Unit,
    onConfirm: (outputPath: String, password: String?, includeIndexDb: Boolean) -> Unit,
) {
    var path by remember { mutableStateOf(SyncthingPaths.defaultExportPath()) }
    var password by remember { mutableStateOf("") }
    var includeIndexDb by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出 Syncthing 数据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "导出前必须已停止 Syncthing 服务。兼容 syncthing-android 标准 ZIP 格式，密码留空则不加密。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("导出文件路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("ZIP 加密密码（可选，留空不加密）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Checkbox(checked = includeIndexDb, onCheckedChange = { includeIndexDb = it })
                    Text("包含索引数据库（index-v2，导入时免重新扫描）", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(path.trim(), password.ifEmpty { null }, includeIndexDb) }) {
                Text("开始导出")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 备份导入弹窗（兼容 syncthing-android 的未加密/AES-256 加密 ZIP）。 */
@Composable
internal fun SyncthingImportDialog(
    onDismiss: () -> Unit,
    onConfirm: (sourcePath: String, password: String?) -> Unit,
) {
    var path by remember { mutableStateOf(SyncthingPaths.defaultImportPath()) }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入 Syncthing 数据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "兼容 syncthing-android 导出的 config.zip。导入前必须先停止服务；原有数据将自动备份为 home.bak，并自动接管本地 Web GUI 端口。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("备份 ZIP 路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("解压密码（未加密留空）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(path.trim(), password.ifEmpty { null }) }) {
                Text("确认导入")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 安装/更新 libsyncthing_plugin.so 弹窗。 */
@Composable
internal fun SyncthingInstallDialog(
    initialSource: String,
    onDismiss: () -> Unit,
    onConfirm: (source: String) -> Unit,
) {
    var source by remember { mutableStateOf(initialSource) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("安装 / 更新 Syncthing 插件") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "支持 https:// 下载链接或本地路径（如 sdcard://libsyncthing_plugin.so.gz）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("插件地址或路径") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = source.isNotBlank(), onClick = { onConfirm(source.trim()) }) {
                Text("安装")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 重置本地 Syncthing 索引库二次确认弹窗。 */
@Composable
internal fun SyncthingResetIndexDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认重置索引库") },
        text = { Text("将删除本地 Syncthing 索引数据库（index-v2），下次启动会重新扫描全部同步目录，但不会删除用户文件。确定继续吗？") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认重置") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

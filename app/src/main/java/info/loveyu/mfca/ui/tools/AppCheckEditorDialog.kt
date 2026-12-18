package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.AppCheckTarget
import info.loveyu.mfca.tools.AppRuntimeCheckTool
import info.loveyu.mfca.tools.InstalledAppItem
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AppCheckTargetEditorDialog(
    initial: AppCheckTarget?,
    onDismiss: () -> Unit,
    onSave: (AppCheckTarget) -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var packageName by remember { mutableStateOf(initial?.packageName ?: "") }
    var checkNotif by remember { mutableStateOf(initial?.checkNotification ?: true) }
    var filePath by remember { mutableStateOf(initial?.filePathTemplate ?: "") }
    var maxAge by remember {
        mutableStateOf(if ((initial?.maxFileAgeSeconds ?: 0L) > 0L) initial!!.maxFileAgeSeconds.toString() else "")
    }
    var tcpHost by remember { mutableStateOf(initial?.tcpHost ?: "") }
    var tcpPort by remember {
        mutableStateOf(if ((initial?.tcpPort ?: 0) > 0) initial!!.tcpPort.toString() else "")
    }
    var showAppPicker by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新增检查项" else "编辑检查项") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = { showAppPicker = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("从已安装应用选择包名")
                }
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true)
                OutlinedTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    label = { Text("应用包名（可选）") },
                    singleLine = true,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = checkNotif, onCheckedChange = { checkNotif = it })
                    Text("检查常驻前台通知", style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(
                    value = filePath,
                    onValueChange = { filePath = it },
                    label = { Text("文件路径模板（支持 {yyyyMMdd}）") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = maxAge,
                    onValueChange = { maxAge = it.filter(Char::isDigit) },
                    label = { Text("文件最大未更新秒数（可选）") },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = tcpHost,
                        onValueChange = { tcpHost = it },
                        label = { Text("TCP 主机") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = tcpPort,
                        onValueChange = { tcpPort = it.filter(Char::isDigit) },
                        label = { Text("端口") },
                        singleLine = true,
                        modifier = Modifier.width(96.dp),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() || packageName.isNotBlank(),
                onClick = {
                    onSave(
                        AppCheckTarget(
                            id = initial?.id ?: UUID.randomUUID().toString(),
                            name = name.trim().ifEmpty { packageName.trim() },
                            packageName = packageName.trim(),
                            checkNotification = checkNotif,
                            filePathTemplate = filePath.trim(),
                            maxFileAgeSeconds = maxAge.toLongOrNull() ?: 0L,
                            tcpHost = tcpHost.trim(),
                            tcpPort = tcpPort.toIntOrNull()?.coerceIn(0, 65535) ?: 0,
                            enabled = initial?.enabled ?: true,
                        ),
                    )
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    if (showAppPicker) {
        InstalledAppPickerDialog(
            onDismiss = { showAppPicker = false },
            onSelect = { app ->
                packageName = app.packageName
                if (name.isBlank()) name = app.appName
                showAppPicker = false
            },
        )
    }
}

@Composable
private fun InstalledAppPickerDialog(
    onDismiss: () -> Unit,
    onSelect: (InstalledAppItem) -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var includeSystem by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }

    LaunchedEffect(includeSystem) {
        apps = withContext(Dispatchers.IO) { AppRuntimeCheckTool.listInstalledApps(context, includeSystem = includeSystem) }
    }

    val filtered =
        remember(apps, query) {
            val q = query.trim().lowercase()
            if (q.isEmpty()) apps
            else apps.filter { it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择已安装应用") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("搜索应用名或包名") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = includeSystem, onCheckedChange = { includeSystem = it })
                    Text("包含系统应用 (${filtered.size})", style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(filtered, key = { it.packageName }) { app ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clickable { onSelect(app) }.padding(vertical = 8.dp),
                        ) {
                            Text(app.appName, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

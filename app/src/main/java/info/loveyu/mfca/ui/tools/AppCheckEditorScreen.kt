@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.tools

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.AppCheckTarget
import java.util.UUID

/** 全屏程序检查项编辑页：分基础信息与可展开高级探针，底部保存栏随软键盘上浮不遮挡。 */
@Composable
internal fun AppCheckEditorScreen(
    initial: AppCheckTarget?,
    onDismiss: () -> Unit,
    onSave: (AppCheckTarget) -> Unit,
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name ?: "") }
    var packageName by remember(initial?.id) { mutableStateOf(initial?.packageName ?: "") }
    var checkNotif by remember(initial?.id) { mutableStateOf(initial?.checkNotification ?: true) }
    var enableFileProbe by remember(initial?.id) {
        mutableStateOf(!initial?.filePathTemplate.isNullOrBlank())
    }
    var filePath by remember(initial?.id) { mutableStateOf(initial?.filePathTemplate ?: "") }
    var maxAge by remember(initial?.id) {
        mutableStateOf(if ((initial?.maxFileAgeSeconds ?: 0L) > 0L) initial!!.maxFileAgeSeconds.toString() else "")
    }
    var enableTcpProbe by remember(initial?.id) { mutableStateOf((initial?.tcpPort ?: 0) > 0) }
    var tcpHost by remember(initial?.id) { mutableStateOf(initial?.tcpHost ?: "") }
    var tcpPort by remember(initial?.id) {
        mutableStateOf(if ((initial?.tcpPort ?: 0) > 0) initial!!.tcpPort.toString() else "")
    }
    var showAppPicker by remember { mutableStateOf(false) }

    if (showAppPicker) {
        InstalledAppPickerScreen(
            onBack = { showAppPicker = false },
            onSelect = { app ->
                packageName = app.packageName
                if (name.isBlank()) name = app.appName
                showAppPicker = false
            },
        )
        return
    }

    BackHandler(onBack = onDismiss)

    val canSave = name.isNotBlank() || packageName.isNotBlank()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (initial == null) "新增检查项" else "编辑检查项") },
                navigationIcon = {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(onClick = onDismiss) { Text("取消") }
                    Button(
                        enabled = canSave,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            onSave(
                                AppCheckTarget(
                                    id = initial?.id ?: UUID.randomUUID().toString(),
                                    name = name.trim().ifEmpty { packageName.trim() },
                                    packageName = packageName.trim(),
                                    checkNotification = checkNotif,
                                    filePathTemplate = if (enableFileProbe) filePath.trim() else "",
                                    maxFileAgeSeconds = if (enableFileProbe) maxAge.toLongOrNull() ?: 0L else 0L,
                                    tcpHost = if (enableTcpProbe) tcpHost.trim() else "",
                                    tcpPort = if (enableTcpProbe) tcpPort.toIntOrNull()?.coerceIn(0, 65535) ?: 0 else 0,
                                    enabled = initial?.enabled ?: true,
                                ),
                            )
                        },
                    ) { Text("保存检查项") }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EditorSectionCard {
                Text("基础信息", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().clickable { showAppPicker = true },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (packageName.isBlank()) "从已安装应用选择" else "更换已安装应用",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = packageName.ifBlank { "点此搜索并自动填充包名与名称" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = if (packageName.isBlank()) null else FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("显示名称") },
                    placeholder = { Text("例如：GPSLogger / Termux") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    label = { Text("应用包名（可选）") },
                    placeholder = { Text("例如：com.mendhak.gpslogger") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                EditorSwitchRow(
                    title = "检查常驻前台通知",
                    subtitle = "若应用已关闭系统通知权限，可关掉此项改为仅检测强停/文件/端口",
                    checked = checkNotif,
                    onCheckedChange = { checkNotif = it },
                )
            }

            EditorSectionCard {
                EditorSwitchRow(
                    title = "文件新鲜度检测",
                    subtitle = "检测日志或轨迹文件是否存在及近期是否持续更新",
                    checked = enableFileProbe,
                    onCheckedChange = { enableFileProbe = it },
                )
                if (enableFileProbe) {
                    OutlinedTextField(
                        value = filePath,
                        onValueChange = { filePath = it },
                        label = { Text("文件路径模板") },
                        placeholder = { Text("/storage/emulated/0/Documents/GpsLogger/{yyyyMMdd}.gpx") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(
                            onClick = { if (!filePath.startsWith("/")) filePath = "/storage/emulated/0/$filePath" },
                            label = { Text("+ /storage/emulated/0/") },
                        )
                        AssistChip(
                            onClick = { filePath += "{yyyyMMdd}" },
                            label = { Text("+ {yyyyMMdd}") },
                        )
                    }
                    OutlinedTextField(
                        value = maxAge,
                        onValueChange = { maxAge = it.filter(Char::isDigit) },
                        label = { Text("最大允许未更新秒数（0 表示仅查存在）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("0" to "仅存在", "1800" to "30分钟", "3600" to "1小时", "86400" to "24小时").forEach { (sec, label) ->
                            AssistChip(
                                onClick = { maxAge = if (sec == "0") "" else sec },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }

            EditorSectionCard {
                EditorSwitchRow(
                    title = "本地 TCP 端口探活",
                    subtitle = "检测本机或局域网服务端口是否可达（如 Termux / 插件服务）",
                    checked = enableTcpProbe,
                    onCheckedChange = { enableTcpProbe = it },
                )
                if (enableTcpProbe) {
                    OutlinedTextField(
                        value = tcpHost,
                        onValueChange = { tcpHost = it },
                        label = { Text("TCP 主机") },
                        placeholder = { Text("默认 127.0.0.1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = tcpPort,
                        onValueChange = { tcpPort = it.filter(Char::isDigit) },
                        label = { Text("TCP 端口（1-65535）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

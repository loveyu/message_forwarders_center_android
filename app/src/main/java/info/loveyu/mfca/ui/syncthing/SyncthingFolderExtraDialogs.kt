package info.loveyu.mfca.ui.syncthing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingFolderErrorItem
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingRestAdminClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val COMMON_IGNORE_PRESETS = listOf("(?d).DS_Store", "(?d)Thumbs.db", "*.tmp", "*.part", ".trashed-*")

/** 目录 `.stignore` 忽略规则编辑弹窗。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingIgnoresDialog(
    folder: SyncthingFolderDetail,
    busy: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    val context = LocalContext.current
    var text by remember(folder.config.id) { mutableStateOf("") }
    var loading by remember(folder.config.id) { mutableStateOf(true) }
    var loadError by remember(folder.config.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(folder.config.id) {
        loading = true
        loadError = null
        val res = withContext(Dispatchers.IO) { SyncthingRestAdminClient.fetchFolderIgnores(context, folder.config.id) }
        res.fold(
            onSuccess = { lines -> text = lines.joinToString("\n") },
            onFailure = { e -> loadError = e.message ?: "读取失败" },
        )
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("忽略规则 · ${folder.displayLabel}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "每行一条 `.stignore` 匹配规则（支持 `(?d)` 允许随目录清理、`(?i)` 忽略大小写、`!` 排除）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (loadError != null) {
                    Text(loadError.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    COMMON_IGNORE_PRESETS.forEach { preset ->
                        AssistChip(
                            enabled = !loading && loadError == null && !busy,
                            onClick = {
                                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                if (preset !in lines) {
                                    text = if (text.isBlank()) preset else "${text.trimEnd()}\n$preset"
                                }
                            },
                            label = { Text("+ $preset", style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    enabled = !loading && loadError == null && !busy,
                    label = { Text(".stignore 内容") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && loadError == null && !busy,
                onClick = {
                    val lines =
                        if (text.isBlank()) {
                            emptyList()
                        } else {
                            text.split('\n').map { it.trimEnd('\r') }
                        }
                    onSave(lines)
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 目录拉取错误详情查看弹窗。 */
@Composable
internal fun SyncthingFolderErrorsDialog(
    folder: SyncthingFolderDetail,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var items by remember(folder.config.id) { mutableStateOf<List<SyncthingFolderErrorItem>>(emptyList()) }
    var loading by remember(folder.config.id) { mutableStateOf(true) }

    LaunchedEffect(folder.config.id) {
        loading = true
        items = withContext(Dispatchers.IO) { SyncthingRestAdminClient.fetchFolderErrors(context, folder.config.id).getOrDefault(emptyList()) }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("同步错误 · ${folder.displayLabel}") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else if (items.isEmpty()) {
                    Text("当前无拉取错误记录。", style = MaterialTheme.typography.bodySmall)
                } else {
                    items.forEachIndexed { idx, err ->
                        if (idx > 0) HorizontalDivider()
                        Text(err.path, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace))
                        Text(err.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private val VERSIONING_TYPES = listOf("", "trashcan", "simple", "staggered")

/** 目录文件版本控制配置区块（复用自目录编辑弹窗）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingVersioningSection(
    versioningType: String,
    versioningParam: String,
    onSelectType: (String, String) -> Unit,
    onParamChange: (String) -> Unit,
) {
    Text("文件版本控制", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        VERSIONING_TYPES.forEach { vt ->
            FilterChip(
                selected = versioningType == vt,
                onClick = {
                    val defaultParam =
                        when (vt) {
                            "trashcan" -> "30"
                            "simple" -> "5"
                            "staggered" -> "31536000"
                            else -> ""
                        }
                    onSelectType(vt, defaultParam)
                },
                label = { Text(SyncthingFormatHelper.versioningTypeLabel(vt)) },
            )
        }
    }
    if (versioningType.isNotEmpty()) {
        val paramLabel =
            when (versioningType) {
                "trashcan" -> "自动清理天数（0 为不清理）"
                "simple" -> "保留旧版本份数"
                "staggered" -> "最长保留秒数（0 为永久）"
                else -> "参数"
            }
        OutlinedTextField(
            value = versioningParam,
            onValueChange = { onParamChange(it.filter(Char::isDigit)) },
            label = { Text(paramLabel) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun EditorSwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

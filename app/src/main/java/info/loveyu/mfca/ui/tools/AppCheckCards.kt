package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.AppCheckTargetResult
import info.loveyu.mfca.tools.OngoingAppItem

@Composable
internal fun AppCheckResultCard(
    item: AppCheckTargetResult,
    onClick: () -> Unit,
    onToggleEnabled: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusLabel =
        when {
            !item.target.enabled -> "已禁用"
            item.invalidTarget -> "已失效"
            item.status == "healthy" -> "正常"
            item.status == "warning" -> "告警"
            item.status == "stopped" -> "异常/未运行"
            else -> item.status
        }
    val containerColor =
        when {
            !item.target.enabled -> MaterialTheme.colorScheme.surfaceContainerLow
            item.status == "healthy" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            item.status == "warning" -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(item.target.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                SmallBadge(statusLabel, highlight = item.target.enabled && item.status == "healthy")
            }
            if (item.target.packageName.isNotBlank()) {
                Text(
                    text = "${item.target.packageName}${item.versionName?.let { " (v$it)" } ?: ""}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(item.summary, style = MaterialTheme.typography.bodySmall)
            item.probeWarning?.takeIf { it.isNotBlank() }?.let { warn ->
                Text(
                    text = "探针提示: $warn",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            item.resolvedFilePath?.let { path ->
                val ageInfo =
                    when {
                        item.fileExists == null -> "权限不足"
                        item.fileAgeSeconds != null -> "${item.fileAgeSeconds}s 前更新"
                        else -> "不存在"
                    }
                Text("文件: $path ($ageInfo)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (item.target.tcpPort > 0) {
                val host = item.target.tcpHost.ifBlank { "127.0.0.1" }
                val tcpDesc = if (item.tcpReachable == true) "可达 (${item.tcpLatencyMs}ms)" else "不可达 (${item.tcpError ?: "失败"})"
                Text("TCP $host:${item.target.tcpPort} · $tcpDesc", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (item.notificationTitles.isNotEmpty()) {
                Text("通知: ${item.notificationTitles.joinToString(" | ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onToggleEnabled) { Text(if (item.target.enabled) "禁用" else "启用") }
                TextButton(onClick = onEdit) { Text("编辑") }
                TextButton(onClick = onDelete) { Text("删除") }
            }
        }
    }
}

@Composable
internal fun OngoingAppCard(
    item: OngoingAppItem,
    alreadyAdded: Boolean,
    onClick: () -> Unit,
    onAdd: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.appName, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "${item.packageName} · 常驻×${item.ongoingCount}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.titles.isNotEmpty()) {
                    Text(item.titles.joinToString(" | "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
            }
            OutlinedButton(onClick = onAdd, enabled = !alreadyAdded) {
                Text(if (alreadyAdded) "已添加" else "加入检查")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppCheckFilterSheet(
    query: String,
    hideSystemApps: Boolean,
    hiddenSystemCount: Int,
    onQueryChange: (String) -> Unit,
    onHideSystemChange: (Boolean) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("常驻应用筛选", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onReset) { Text("重置") }
            }
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                label = { Text("关键字（应用名 / 包名）") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "隐藏系统应用" + if (hiddenSystemCount > 0) "（已隐藏 $hiddenSystemCount）" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = hideSystemApps, onCheckedChange = onHideSystemChange)
            }
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("完成") }
        }
    }
}

@Composable
internal fun AppCheckDeleteConfirmDialog(
    targetName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认删除检查项") },
        text = { Text("删除「$targetName」后将无法恢复，确认继续吗？") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("删除") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun EditorSectionCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun EditorSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

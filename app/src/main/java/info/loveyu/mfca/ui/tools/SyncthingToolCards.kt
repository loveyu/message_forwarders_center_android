package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingControlMode
import info.loveyu.mfca.syncthing.SyncthingEnvHelper
import info.loveyu.mfca.syncthing.SyncthingFolderSummary
import info.loveyu.mfca.syncthing.SyncthingStatus
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingStatusCard(status: SyncthingStatus, onCopyId: (String) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("运行状态", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                SmallBadge(
                    text =
                        when {
                            status.running -> "运行中"
                            status.installed -> "已停止"
                            else -> "未安装插件"
                        },
                    highlight = status.running,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SmallBadge("版本 ${status.version ?: "-"}")
                SmallBadge("PID ${if (status.pid > 0) status.pid else "-"}")
                SmallBadge("端口 ${status.guiPort}")
                SmallBadge(
                    text = if (status.effectiveProxy.isNotBlank()) "代理 ${status.effectiveProxy.removePrefix("socks5://")}" else "直连",
                    highlight = status.effectiveProxy.isNotBlank(),
                )
                SmallBadge("设备 ${status.connectedDevices}/${status.totalDevices}", highlight = status.connectedDevices > 0)
                SmallBadge("插件 ${formatPluginSize(status.soSizeBytes)}")
            }
            if (!status.deviceId.isNullOrBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("本机 Device ID", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                text = status.deviceId,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { onCopyId(status.deviceId) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("复制") }
                    }
                }
            }
            if (!status.conditionReason.isNullOrBlank()) {
                Text(
                    "条件状态: ${status.conditionReason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!status.error.isNullOrBlank()) {
                Text("错误: ${status.error}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingControlCard(
    status: SyncthingStatus,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onOpenWebGui: () -> Unit,
    onSelectMode: (SyncthingControlMode) -> Unit,
    onToggleProxy: (Boolean) -> Unit,
) {
    val hasConfiguredProxy = status.configuredProxy.isNotBlank()
    val canToggleProxy = !busy && (hasConfiguredProxy || status.proxyEnabled)
    val proxyHint =
        when {
            !hasConfiguredProxy && !status.proxyEnabled ->
                "未配置 syncthing.proxy（在 YAML 配置为 m2m 或代理地址后可手动开启）"
            !hasConfiguredProxy && status.proxyEnabled ->
                "开关已开启，但配置中未设置 syncthing.proxy，当前直连物理网络"
            status.proxyEnabled && status.effectiveProxy.isNotBlank() ->
                "已开启 · 生效代理: ${status.effectiveProxy}"
            status.proxyEnabled && SyncthingEnvHelper.isM2mProxyTarget(status.configuredProxy) ->
                "已开启 · 目标 m2m（内置代理未运行，暂走直连）"
            else ->
                "已关闭（默认直连）· 配置目标: ${status.configuredProxy}"
        }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("运行控制", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!status.running) {
                    Button(enabled = !busy && status.installed, onClick = onStart) { Text("启动") }
                } else {
                    Button(enabled = !busy, onClick = onOpenWebGui) { Text("打开 Web GUI") }
                    OutlinedButton(enabled = !busy, onClick = onStop) { Text("停止") }
                    OutlinedButton(enabled = !busy, onClick = onRestart) { Text("重启") }
                }
            }
            Text("运行策略", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SyncthingControlMode.entries.forEach { mode ->
                    FilterChip(
                        selected = status.controlMode == mode,
                        enabled = !busy,
                        onClick = { onSelectMode(mode) },
                        label = { Text(mode.label) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("代理开关", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(proxyHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = status.proxyEnabled,
                    enabled = canToggleProxy,
                    onCheckedChange = onToggleProxy,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingMaintenanceCard(
    status: SyncthingStatus,
    busy: Boolean,
    onInstall: () -> Unit,
    onRollback: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onResetIndex: () -> Unit,
    onViewLogs: () -> Unit,
) {
    val canOperateData = !busy && !status.running
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("插件与数据迁移", style = MaterialTheme.typography.titleMedium)
            if (status.running) {
                Text(
                    "导入备份、导出备份与重置索引需先停止 Syncthing 服务",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = onInstall) { Text(if (status.installed) "更新插件" else "安装插件") }
                if (status.hasBackupSo) {
                    OutlinedButton(enabled = !busy, onClick = onRollback) { Text("回滚插件") }
                }
                OutlinedButton(enabled = canOperateData, onClick = onImport) { Text("导入备份") }
                OutlinedButton(enabled = canOperateData, onClick = onExport) { Text("导出备份") }
                OutlinedButton(enabled = canOperateData, onClick = onResetIndex) { Text("重置索引库") }
                OutlinedButton(enabled = !busy, onClick = onViewLogs) { Text("日志中心") }
            }
        }
    }
}

@Composable
internal fun SyncthingFolderCard(folder: SyncthingFolderSummary) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = folder.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SmallBadge(folder.state, highlight = folder.state == "idle")
            }
            Text(
                text = folder.path,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "全局文件: ${folder.globalFiles} · 待同步: ${folder.needItems}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatPluginSize(bytes: Long): String {
    if (bytes <= 0L) return "-"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb) else "${bytes / 1024} KB"
}

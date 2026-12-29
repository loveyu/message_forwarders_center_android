package info.loveyu.mfca.ui.syncthing

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingControlMode
import info.loveyu.mfca.syncthing.SyncthingDashboardSnapshot
import info.loveyu.mfca.syncthing.SyncthingEnvHelper
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingStatus
import info.loveyu.mfca.ui.tools.PermissionHintBanner
import info.loveyu.mfca.ui.tools.SmallBadge
import java.util.Locale

/** 状态与设置标签页（精简为：合并运行概览与策略卡 + 设置项列表卡，消除重复大按钮）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncthingStatusTab(
    status: SyncthingStatus?,
    dashboard: SyncthingDashboardSnapshot?,
    busy: Boolean,
    hasAllFilesAccess: Boolean,
    onGrantAllFiles: () -> Unit,
    onShowLocalQr: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onOpenWebGui: () -> Unit,
    onSelectMode: (SyncthingControlMode) -> Unit,
    onToggleProxy: (Boolean) -> Unit,
    onClearErrors: () -> Unit,
    onEditOptions: () -> Unit,
    onOpenMaintenance: () -> Unit,
    onViewLogs: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!hasAllFilesAccess) {
            item {
                PermissionHintBanner(
                    text = "未授予所有文件访问权限（MANAGE_EXTERNAL_STORAGE），Syncthing 将无法同步 /sdcard 目录。",
                    onGrant = onGrantAllFiles,
                )
            }
        }
        val sysErrors = dashboard?.systemErrors.orEmpty()
        if (sysErrors.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "系统通知与错误 (${sysErrors.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(enabled = !busy, onClick = onClearErrors) { Text("清除") }
                        }
                        sysErrors.take(5).forEach { err ->
                            Text(
                                text = "• ${SyncthingFormatHelper.formatShortIsoTime(err.whenTime)} ${err.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        }
        if (status != null) {
            item {
                UnifiedRuntimeCard(
                    status = status,
                    dashboard = dashboard,
                    busy = busy,
                    onStart = onStart,
                    onStop = onStop,
                    onRestart = onRestart,
                    onSelectMode = onSelectMode,
                    onToggleProxy = onToggleProxy,
                )
            }
            item {
                SettingsEntryListCard(
                    status = status,
                    dashboard = dashboard,
                    busy = busy,
                    onEditOptions = onEditOptions,
                    onShowLocalQr = onShowLocalQr,
                    onOpenMaintenance = onOpenMaintenance,
                    onViewLogs = onViewLogs,
                    onOpenWebGui = onOpenWebGui,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnifiedRuntimeCard(
    status: SyncthingStatus,
    dashboard: SyncthingDashboardSnapshot?,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onSelectMode: (SyncthingControlMode) -> Unit,
    onToggleProxy: (Boolean) -> Unit,
) {
    val overview = dashboard?.overview
    val hasConfiguredProxy = status.configuredProxy.isNotBlank()
    val canToggleProxy = !busy && (hasConfiguredProxy || status.proxyEnabled)
    val proxySummary =
        when {
            !hasConfiguredProxy && !status.proxyEnabled -> "未配置 syncthing.proxy（默认直连）"
            status.proxyEnabled && status.effectiveProxy.isNotBlank() -> "生效代理: ${status.effectiveProxy}"
            status.proxyEnabled && SyncthingEnvHelper.isM2mProxyTarget(status.configuredProxy) -> "目标 m2m（未运行，暂走直连）"
            else -> "已关闭（直连）· 配置目标: ${status.configuredProxy}"
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val badgeText = when { status.running -> "运行中"; status.installed -> "已停止"; else -> "未安装插件" }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("运行状态", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                SmallBadge(text = badgeText, highlight = status.running)
            }
            val metaLine1 =
                listOfNotNull(
                    status.version?.let { "版本 $it" },
                    if (status.pid > 0) "PID ${status.pid}" else null,
                    "端口 ${status.guiPort}",
                    if (status.running) "设备 ${status.connectedDevices}/${status.totalDevices}" else null,
                ).joinToString(" · ")
            if (metaLine1.isNotBlank()) {
                Text(metaLine1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (status.running && overview != null) {
                Text(
                    text =
                        "运行 ${SyncthingFormatHelper.formatUptime(overview.uptimeSec)} · " +
                            "监听 ${overview.listenersOk}/${overview.listenersTotal} · " +
                            "发现 ${overview.discoveryOk}/${overview.discoveryTotal} · " +
                            "内存 ${SyncthingFormatHelper.formatBytes(overview.allocBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text =
                        "流量: ↓ ${SyncthingFormatHelper.formatRate(overview.totalInBps)} (${SyncthingFormatHelper.formatBytes(overview.totalInBytes)})" +
                            "  ↑ ${SyncthingFormatHelper.formatRate(overview.totalOutBps)} (${SyncthingFormatHelper.formatBytes(overview.totalOutBytes)})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!status.conditionReason.isNullOrBlank()) {
                Text("条件: ${status.conditionReason}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!status.error.isNullOrBlank()) {
                Text("错误: ${status.error}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!status.running) {
                    Button(enabled = !busy && status.installed, onClick = onStart) { Text("启动服务") }
                } else {
                    OutlinedButton(enabled = !busy, onClick = onStop) { Text("停止") }
                    OutlinedButton(enabled = !busy, onClick = onRestart) { Text("重启") }
                }
            }
            HorizontalDivider()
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
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("通过代理同步", style = MaterialTheme.typography.bodyMedium)
                    Text(proxySummary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = status.proxyEnabled, enabled = canToggleProxy, onCheckedChange = onToggleProxy)
            }
        }
    }
}

@Composable
private fun SettingsEntryListCard(
    status: SyncthingStatus,
    dashboard: SyncthingDashboardSnapshot?,
    busy: Boolean,
    onEditOptions: () -> Unit,
    onShowLocalQr: () -> Unit,
    onOpenMaintenance: () -> Unit,
    onViewLogs: () -> Unit,
    onOpenWebGui: () -> Unit,
) {
    val opts = dashboard?.options
    val optsSubtitle =
        if (opts != null) {
            "${opts.localDeviceName.ifBlank { "未命名" }} · 全球发现${if (opts.globalAnnounceEnabled) "开" else "关"} · 中继${if (opts.relaysEnabled) "开" else "关"}"
        } else {
            "启动服务后可修改本机名称、发现、中继与限速"
        }
    val pluginSize = if (status.soSizeBytes > 0L) String.format(Locale.US, "%.1f MB", status.soSizeBytes / (1024.0 * 1024.0)) else "未安装"

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column {
            if (status.running && opts != null) {
                SettingsRowItem("Syncthing 核心选项", optsSubtitle, enabled = !busy, onClick = onEditOptions)
                HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))
            }
            if (!status.deviceId.isNullOrBlank()) {
                SettingsRowItem("本机 Device ID 与二维码", status.deviceId.take(23) + "…", enabled = true, onClick = onShowLocalQr)
                HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))
            }
            SettingsRowItem(
                title = "插件与数据迁移",
                subtitle = "插件 $pluginSize · 更新/回滚、备份导入导出与索引重置",
                enabled = !busy,
                onClick = onOpenMaintenance,
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))
            SettingsRowItem("运行日志", "在统一日志中心查看 Syncthing 输出", enabled = !busy, onClick = onViewLogs)
            if (status.running) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))
                SettingsRowItem("打开原生 Web GUI", "127.0.0.1:${status.guiPort}（高级完整配置）", enabled = !busy, onClick = onOpenWebGui)
            }
        }
    }
}

@Composable
private fun SettingsRowItem(title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

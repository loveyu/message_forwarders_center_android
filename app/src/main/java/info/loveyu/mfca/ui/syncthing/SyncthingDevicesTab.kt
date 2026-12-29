package info.loveyu.mfca.ui.syncthing

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingDeviceDetail
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingPendingDevice
import info.loveyu.mfca.syncthing.SyncthingSystemOverview
import info.loveyu.mfca.ui.tools.SmallBadge

/** 设备标签页（参考 Syncthing-Fork：本机条目点按展示二维码，远端卡片点按编辑，操作收进 `⋮` 菜单）。 */
@Composable
internal fun SyncthingDevicesTab(
    running: Boolean,
    busy: Boolean,
    overview: SyncthingSystemOverview?,
    devices: List<SyncthingDeviceDetail>,
    pendingDevices: List<SyncthingPendingDevice>,
    folders: List<SyncthingFolderDetail>,
    onCopyDeviceId: (String) -> Unit,
    onShowLocalQr: () -> Unit,
    onAcceptPendingDevice: (SyncthingPendingDevice) -> Unit,
    onDismissPendingDevice: (SyncthingPendingDevice) -> Unit,
    onTogglePauseDevice: (SyncthingDeviceDetail) -> Unit,
    onEditDevice: (SyncthingDeviceDetail) -> Unit,
) {
    if (!running) {
        SyncthingNotRunningHint("启动 Syncthing 服务后即可查看和管理同步设备。")
        return
    }
    val folderNameById = folders.associate { it.config.id to it.displayLabel }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (overview != null && overview.myId.isNotBlank()) {
            item { LocalDeviceCompactCard(overview = overview, onShowQr = onShowLocalQr) }
        }
        if (pendingDevices.isNotEmpty()) {
            item { Text("待接受新设备 (${pendingDevices.size})", style = MaterialTheme.typography.titleSmall) }
            items(pendingDevices, key = { it.deviceId }) { pending ->
                PendingDeviceCard(
                    pending = pending,
                    busy = busy,
                    onAccept = { onAcceptPendingDevice(pending) },
                    onDismiss = { onDismissPendingDevice(pending) },
                )
            }
        }
        if (devices.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Text(
                        text = "尚未添加远端设备，点击右上角“+”添加或扫码配对。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(devices, key = { it.config.deviceId }) { dev ->
                RemoteDeviceCard(
                    device = dev,
                    folderNameById = folderNameById,
                    busy = busy,
                    onCopyId = { onCopyDeviceId(dev.config.deviceId) },
                    onTogglePause = { onTogglePauseDevice(dev) },
                    onEdit = { onEditDevice(dev) },
                )
            }
        }
    }
}

@Composable
private fun LocalDeviceCompactCard(overview: SyncthingSystemOverview, onShowQr: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onShowQr),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "本机 · ${overview.localDeviceName.ifBlank { "FlowGate" }}",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onShowQr,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("二维码 / 复制") }
            }
            Text(
                text = formatBalancedDeviceId(overview.myId),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "实时速率: ↓ ${SyncthingFormatHelper.formatRate(overview.totalInBps)}  ↑ ${SyncthingFormatHelper.formatRate(overview.totalOutBps)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PendingDeviceCard(
    pending: SyncthingPendingDevice,
    busy: Boolean,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "新设备请求连接：${pending.name.ifBlank { pending.deviceId.take(7) }}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = "${formatBalancedDeviceId(pending.deviceId)}\n地址: ${pending.address.ifBlank { "-" }}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = onAccept) { Text("添加设备") }
                OutlinedButton(enabled = !busy, onClick = onDismiss) { Text("忽略") }
            }
        }
    }
}

@Composable
private fun RemoteDeviceCard(
    device: SyncthingDeviceDetail,
    folderNameById: Map<String, String>,
    busy: Boolean,
    onCopyId: () -> Unit,
    onTogglePause: () -> Unit,
    onEdit: () -> Unit,
) {
    val cfg = device.config
    var menuOpen by remember(cfg.deviceId) { mutableStateOf(false) }
    val statusText =
        when {
            device.paused -> "已暂停"
            device.connected && device.completionPercent < 100 -> "同步中 ${device.completionPercent}%"
            device.connected -> "已连接"
            else -> "未连接"
        }
    val sharedLabels = device.sharedFolderIds.map { folderNameById[it] ?: it }
    val flags =
        buildList {
            if (cfg.introducer) add("介绍人")
            if (cfg.autoAcceptFolders) add("自动接受")
            if (cfg.untrusted) add("加密")
        }

    Card(
        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onEdit),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = device.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SmallBadge(text = statusText, highlight = device.connected && !device.paused)
                Box {
                    IconButton(enabled = !busy, onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.MoreVert, contentDescription = "设备操作")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(if (cfg.paused) "恢复同步" else "暂停同步") },
                            onClick = { menuOpen = false; onTogglePause() },
                        )
                        DropdownMenuItem(text = { Text("复制 Device ID") }, onClick = { menuOpen = false; onCopyId() })
                        DropdownMenuItem(text = { Text("编辑设备") }, onClick = { menuOpen = false; onEdit() })
                    }
                }
            }
            Column(modifier = Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (device.connected && device.completionPercent < 100) {
                    LinearProgressIndicator(progress = { device.completionPercent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                if (device.connected) {
                    val connSummary =
                        buildList {
                            add("↓ ${SyncthingFormatHelper.formatRate(device.inBps)} (${SyncthingFormatHelper.formatBytes(device.inBytesTotal)})")
                            add("↑ ${SyncthingFormatHelper.formatRate(device.outBps)} (${SyncthingFormatHelper.formatBytes(device.outBytesTotal)})")
                        }.joinToString("  ")
                    Text(text = connSummary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val addrLine =
                        buildList {
                            if (device.address.isNotBlank()) add(device.address)
                            if (device.connectionType.isNotBlank()) add(if (device.isLocal) "LAN · ${device.connectionType}" else device.connectionType)
                            if (device.clientVersion.isNotBlank()) add(device.clientVersion)
                        }.joinToString(" · ")
                    if (addrLine.isNotBlank()) {
                        Text(
                            text = addrLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = "上次在线: ${SyncthingFormatHelper.formatShortIsoTime(device.lastSeen)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val footerParts =
                    buildList {
                        if (sharedLabels.isNotEmpty()) add("共享 (${sharedLabels.size}): ${sharedLabels.joinToString("、")}")
                        if (flags.isNotEmpty()) add(flags.joinToString("/"))
                    }
                if (footerParts.isNotEmpty()) {
                    Text(
                        text = footerParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 将标准 8 段 Device ID 均分为 4 段 + 4 段两行，避免末尾孤立 6 字符折行。 */
internal fun formatBalancedDeviceId(deviceId: String): String {
    val parts = deviceId.trim().split('-')
    return if (parts.size == 8) {
        "${parts.take(4).joinToString("-")}\n${parts.drop(4).joinToString("-")}"
    } else {
        deviceId.trim()
    }
}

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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.syncthing.SyncthingDeviceDetail
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingPendingFolder
import info.loveyu.mfca.ui.tools.SmallBadge

/** 目录标签页（参考 Syncthing-Fork 精简卡片：点击卡片即编辑，低频操作收进右上角菜单）。 */
@Composable
internal fun SyncthingFoldersTab(
    running: Boolean,
    busy: Boolean,
    folders: List<SyncthingFolderDetail>,
    pendingFolders: List<SyncthingPendingFolder>,
    devices: List<SyncthingDeviceDetail>,
    onAcceptPendingFolder: (SyncthingPendingFolder) -> Unit,
    onDismissPendingFolder: (SyncthingPendingFolder) -> Unit,
    onScanFolder: (String) -> Unit,
    onTogglePauseFolder: (SyncthingFolderDetail) -> Unit,
    onEditFolder: (SyncthingFolderDetail) -> Unit,
    onEditIgnores: (SyncthingFolderDetail) -> Unit,
    onRevertFolder: (SyncthingFolderDetail) -> Unit,
    onOverrideFolder: (SyncthingFolderDetail) -> Unit,
    onViewErrors: (SyncthingFolderDetail) -> Unit,
) {
    if (!running) {
        SyncthingNotRunningHint("启动 Syncthing 服务后即可查看和管理同步目录。")
        return
    }
    val deviceNameById = devices.associate { it.config.deviceId to it.displayName }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (pendingFolders.isNotEmpty()) {
            item { Text("待接受共享目录 (${pendingFolders.size})", style = MaterialTheme.typography.titleSmall) }
            items(pendingFolders, key = { "${it.folderId}:${it.offeredByDeviceId}" }) { pending ->
                PendingFolderCard(
                    pending = pending,
                    busy = busy,
                    onAccept = { onAcceptPendingFolder(pending) },
                    onDismiss = { onDismissPendingFolder(pending) },
                )
            }
        }
        if (folders.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Text(
                        text = "暂无同步目录，点击右上角“+”添加同步目录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(folders, key = { it.config.id }) { folder ->
                FolderDetailCard(
                    folder = folder,
                    deviceNameById = deviceNameById,
                    busy = busy,
                    onScan = { onScanFolder(folder.config.id) },
                    onTogglePause = { onTogglePauseFolder(folder) },
                    onEdit = { onEditFolder(folder) },
                    onIgnores = { onEditIgnores(folder) },
                    onRevert = { onRevertFolder(folder) },
                    onOverride = { onOverrideFolder(folder) },
                    onViewErrors = { onViewErrors(folder) },
                )
            }
        }
    }
}

@Composable
private fun PendingFolderCard(
    pending: SyncthingPendingFolder,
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
                text = "设备「${pending.offeredByDeviceName}」共享目录：${pending.label}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = "ID: ${pending.folderId} · ${SyncthingFormatHelper.formatShortIsoTime(pending.time)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = onAccept) { Text("添加目录") }
                OutlinedButton(enabled = !busy, onClick = onDismiss) { Text("忽略") }
            }
        }
    }
}

@Composable
private fun FolderDetailCard(
    folder: SyncthingFolderDetail,
    deviceNameById: Map<String, String>,
    busy: Boolean,
    onScan: () -> Unit,
    onTogglePause: () -> Unit,
    onEdit: () -> Unit,
    onIgnores: () -> Unit,
    onRevert: () -> Unit,
    onOverride: () -> Unit,
    onViewErrors: () -> Unit,
) {
    val cfg = folder.config
    var menuOpen by remember(cfg.id) { mutableStateOf(false) }
    val stateText = if (folder.state == "syncing") "同步中 ${folder.completionPercent}%" else SyncthingFormatHelper.folderStateLabel(folder.state, cfg.paused)
    val hasIssue = folder.error.isNotBlank() || folder.invalid.isNotBlank() || folder.pullErrors > 0 || folder.watchError.isNotBlank()
    val sharedNames = cfg.devices.mapNotNull { deviceNameById[it.deviceId] }
    val summaryLine =
        "${SyncthingFormatHelper.folderTypeLabel(cfg.type)} · 本地 ${folder.localFiles} / 全局 ${folder.globalFiles} (${SyncthingFormatHelper.formatBytes(folder.globalBytes)})" +
            if (folder.ignorePatterns) " · 含忽略" else ""

    Card(
        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onEdit),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = folder.displayLabel,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SmallBadge(text = stateText, highlight = !cfg.paused && folder.state == "idle" && !hasIssue)
                Box {
                    IconButton(enabled = !busy, onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.MoreVert, contentDescription = "目录操作")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (!cfg.paused) {
                            DropdownMenuItem(text = { Text("立即扫描") }, onClick = { menuOpen = false; onScan() })
                        }
                        DropdownMenuItem(
                            text = { Text(if (cfg.paused) "恢复同步" else "暂停同步") },
                            onClick = { menuOpen = false; onTogglePause() },
                        )
                        DropdownMenuItem(text = { Text("忽略规则 (.stignore)") }, onClick = { menuOpen = false; onIgnores() })
                        if (folder.pullErrors > 0) {
                            DropdownMenuItem(text = { Text("查看同步错误 (${folder.pullErrors})") }, onClick = { menuOpen = false; onViewErrors() })
                        }
                        DropdownMenuItem(text = { Text("编辑目录") }, onClick = { menuOpen = false; onEdit() })
                    }
                }
            }
            Column(modifier = Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = cfg.path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            if (folder.state == "syncing" || folder.state == "scanning") {
                if (folder.state == "syncing") LinearProgressIndicator(progress = { folder.completionPercent / 100f }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (folder.needTotalItems > 0L) {
                    Text(
                        text = "待同步: ${folder.needTotalItems} 项 (${SyncthingFormatHelper.formatBytes(folder.needBytes)})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                val metaParts =
                    buildList {
                        if (sharedNames.isNotEmpty()) add("共享: ${sharedNames.joinToString("、")}")
                        if (folder.lastFileName.isNotBlank()) {
                            val op = if (folder.lastFileDeleted) "删" else "更"
                            add("$op: ${folder.lastFileName}")
                        }
                    }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (hasIssue) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val issueText =
                                listOf(folder.invalid, folder.error, folder.watchError).firstOrNull { it.isNotBlank() }
                                    ?: "拉取失败 ${folder.pullErrors} 项"
                            Text(
                                text = issueText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            if (folder.pullErrors > 0) {
                                TextButton(enabled = !busy, onClick = onViewErrors) { Text("查看") }
                            }
                        }
                    }
                }
                if (cfg.type == "receiveonly" && folder.receiveOnlyTotalItems > 0L) {
                    FolderActionAlertRow("存在 ${folder.receiveOnlyTotalItems} 项本地更改", "还原更改", busy, onRevert)
                } else if (cfg.type == "sendonly" && folder.needTotalItems > 0L) {
                    FolderActionAlertRow("远端存在差异", "覆盖远端", busy, onOverride)
                }
            }
        }
    }
}

@Composable
private fun FolderActionAlertRow(message: String, actionLabel: String, busy: Boolean, onAction: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text = message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
        TextButton(enabled = !busy, onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
internal fun SyncthingNotRunningHint(text: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

package info.loveyu.mfca.ui.syncthing

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import info.loveyu.mfca.syncthing.SyncthingDiskChange
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.ui.tools.SmallBadge
import info.loveyu.mfca.ui.tools.copyToolText
import java.io.File

/** 最近变更标签页（参考 Syncthing-Fork）：展示本地与远端文件增删改历史，支持按目录筛选与打开本地文件。 */
@Composable
internal fun SyncthingChangesTab(
    running: Boolean,
    changes: List<SyncthingDiskChange>,
    folders: List<SyncthingFolderDetail>,
) {
    if (!running) {
        SyncthingNotRunningHint("启动 Syncthing 服务后即可查看最近文件同步变更。")
        return
    }
    val context = LocalContext.current
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    val folderPathMap = remember(folders) { folders.associate { it.config.id to it.config.path } }
    val folderOptions =
        remember(changes, folders) {
            val fromChanges = changes.map { it.folderId to it.folderLabel }.distinctBy { it.first }
            fromChanges.ifEmpty { folders.map { it.config.id to it.displayLabel } }
        }
    val filtered =
        remember(changes, selectedFolderId) {
            if (selectedFolderId == null) changes else changes.filter { it.folderId == selectedFolderId }
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = selectedFolderId == null,
                    onClick = { selectedFolderId = null },
                    label = { Text("全部 (${changes.size})") },
                )
                folderOptions.forEach { (fid, flabel) ->
                    FilterChip(
                        selected = selectedFolderId == fid,
                        onClick = { selectedFolderId = if (selectedFolderId == fid) null else fid },
                        label = { Text(flabel) },
                    )
                }
            }
        }
        if (filtered.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Text(
                        text = "暂无近期磁盘变更记录（仅记录当前 Syncthing 运行周期内的文件增删改，可点右上角刷新）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(filtered, key = { "${it.id}:${it.folderId}:${it.path}" }) { item ->
                val baseDir = folderPathMap[item.folderId].orEmpty()
                val fullPath = if (baseDir.isNotBlank()) File(baseDir, item.path).absolutePath else item.path
                val isLocalEvent = item.eventType.startsWith("Local", ignoreCase = true)
                Card(
                    modifier =
                        Modifier.fillMaxWidth().clickable {
                            if (item.action != "deleted" && item.itemType == "file" && baseDir.isNotBlank()) {
                                openLocalFileOrCopy(context, baseDir, item.path)
                            } else {
                                copyToolText(context, "文件路径", fullPath)
                            }
                        },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SmallBadge(
                                text = SyncthingFormatHelper.diskActionLabel(item.action),
                                highlight = item.action == "added" || item.action == "modified",
                            )
                            SmallBadge(if (isLocalEvent) "本地" else "远端")
                            Text(
                                text = item.folderLabel,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = SyncthingFormatHelper.formatShortIsoTime(item.time).substringAfter(' '),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = item.path,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (item.modifiedBy.isNotBlank()) {
                            Text(
                                text = "来源设备: ${item.modifiedBy} · ${SyncthingFormatHelper.formatShortIsoTime(item.time)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 校验目标文件规范化后仍落在同步根目录之内，防范事件路径中的 `..` 穿越。 */
internal fun isPathWithinBaseDir(baseDir: File, candidate: File): Boolean {
    val baseCanon = runCatching { baseDir.canonicalPath }.getOrNull() ?: return false
    val targetCanon = runCatching { candidate.canonicalPath }.getOrNull() ?: return false
    val prefix = if (baseCanon.endsWith(File.separator)) baseCanon else "$baseCanon${File.separator}"
    return targetCanon == baseCanon || targetCanon.startsWith(prefix)
}

private fun openLocalFileOrCopy(context: Context, baseDirPath: String, relPath: String) {
    val baseDir = File(baseDirPath)
    val file = File(baseDir, relPath)
    if (!isPathWithinBaseDir(baseDir, file)) {
        Toast.makeText(context, "文件路径越界，已拒绝打开", Toast.LENGTH_SHORT).show()
        return
    }
    if (!file.exists() || !file.isFile) {
        copyToolText(context, "文件路径", file.absolutePath)
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(Intent.createChooser(intent, "打开文件"))
    }.onFailure {
        copyToolText(context, "文件路径", file.absolutePath)
        Toast.makeText(context, "无法直接打开，已复制路径", Toast.LENGTH_SHORT).show()
    }
}

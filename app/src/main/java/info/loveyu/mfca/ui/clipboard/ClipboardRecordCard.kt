@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.URL_REGEX

@Composable
fun ClipboardRecordCard(
    record: ClipboardRecord,
    urls: List<String>,
    isPureUrl: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit = {},
    onOpenDetail: () -> Unit,
    onOpenPreview: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenLink: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit,
) {
    val displayInfo = remember(record.content, record.contentType) { getDisplayInfo(record.content, record.contentType) }
    var showMenu by remember { mutableStateOf(false) }

    val cardColor =
        if (record.pinned) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }

    Card(
        modifier =
            Modifier.fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = { showMenu = true }),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = cardColor),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 10.dp, end = 4.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (displayInfo.isAllWhitespace) {
                        ClipboardRecordWhitespaceRow(record, displayInfo.whitespaceSummary)
                    } else {
                        ClipboardRecordRichRow(
                            record = record,
                            preview = displayInfo.trimmedContent,
                            isShort = displayInfo.isShort,
                            isPureUrl = isPureUrl,
                            urls = urls,
                        )
                    }
                }
                IconButton(onClick = onCopy, modifier = Modifier.size(38.dp)) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = "复制",
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ClipboardRecordContextMenu(
                expanded = showMenu,
                record = record,
                urls = urls,
                onDismiss = { showMenu = false },
                onCopy = onCopy,
                onShare = onShare,
                onOpenDetail = onOpenDetail,
                onOpenPreview = onOpenPreview,
                onTogglePin = onTogglePin,
                onOpenLink = onOpenLink,
                onDelete = onDelete,
            )
        }
    }
}

@Composable
private fun ClipboardRecordContextMenu(
    expanded: Boolean,
    record: ClipboardRecord,
    urls: List<String>,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onOpenDetail: () -> Unit,
    onOpenPreview: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenLink: () -> Unit,
    onDelete: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("复制") },
            onClick = { onDismiss(); onCopy() },
            leadingIcon = { Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp)) },
        )
        DropdownMenuItem(
            text = { Text("分享") },
            onClick = { onDismiss(); onShare() },
            leadingIcon = { Icon(Icons.Default.Share, null, Modifier.size(18.dp)) },
        )
        DropdownMenuItem(
            text = { Text("详情") },
            onClick = { onDismiss(); onOpenDetail() },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp)) },
        )
        if (ClipboardPreviewActivity.hasPreview(record.contentType)) {
            DropdownMenuItem(
                text = { Text("预览") },
                onClick = { onDismiss(); onOpenPreview() },
                leadingIcon = { Icon(Icons.Default.Visibility, null, Modifier.size(18.dp)) },
            )
        }
        DropdownMenuItem(
            text = { Text(if (record.pinned) "取消置顶" else "置顶") },
            onClick = { onDismiss(); onTogglePin() },
            leadingIcon = { Icon(Icons.Default.PushPin, null, Modifier.size(18.dp)) },
        )
        if (urls.isNotEmpty()) {
            DropdownMenuItem(
                text = { Text(if (urls.size == 1) "打开链接" else "打开链接 (${urls.size})") },
                onClick = { onDismiss(); onOpenLink() },
                leadingIcon = { Icon(Icons.Default.Link, null, Modifier.size(18.dp)) },
            )
        }
        DropdownMenuItem(
            text = { Text("删除", color = MaterialTheme.colorScheme.error) },
            onClick = { onDismiss(); onDelete() },
            leadingIcon = {
                Icon(Icons.Default.Delete, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            },
        )
    }
}

private data class DisplayInfo(
    val trimmedContent: String,
    val isAllWhitespace: Boolean,
    val isShort: Boolean,
    val whitespaceSummary: String,
)

private fun getDisplayInfo(content: String, contentType: String): DisplayInfo {
    if (content.isNotEmpty() && content.trim().isEmpty()) {
        return DisplayInfo("", isAllWhitespace = true, isShort = true, whitespaceSummary = buildWhitespaceSummary(content))
    }
    val nonBlankLines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val compactLines =
        if (contentType == "json" && nonBlankLines.size > 1 && (nonBlankLines.first() == "{" || nonBlankLines.first() == "[")) {
            // 跳过仅含单个开括号的首行，把有效键值对展示在 3 行预览内
            nonBlankLines.drop(1)
        } else {
            nonBlankLines
        }
    val trimmed = compactLines.take(4).joinToString("\n").take(320)
    val short = compactLines.size <= 1 && trimmed.length <= 42
    return DisplayInfo(trimmed, isAllWhitespace = false, isShort = short, whitespaceSummary = "")
}

private fun buildWhitespaceSummary(content: String): String {
    val total = content.length
    val spaces = content.count { it == ' ' }
    val tabs = content.count { it == '\t' }
    val newlines = content.count { it == '\n' }
    val others = total - spaces - tabs - newlines
    val parts = buildList {
        if (newlines > 0) add("${newlines}换行")
        if (spaces > 0) add("${spaces}空格")
        if (tabs > 0) add("${tabs}制表符")
        if (others > 0) add("${others}其他")
    }
    return "空白字符($total)" + if (parts.isNotEmpty()) " · ${parts.joinToString(" ")}" else ""
}

fun isSingleUrl(content: String): Boolean = URL_REGEX.matches(content.trim())

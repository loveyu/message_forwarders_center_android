@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.NotificationImportant
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.MarkdownContent
import info.loveyu.mfca.ui.component.SyntaxLanguage
import info.loveyu.mfca.ui.component.buildLinkedContent
import info.loveyu.mfca.ui.component.formatAbsoluteTime
import info.loveyu.mfca.ui.component.formatRelativeTime
import info.loveyu.mfca.ui.component.rememberAsyncHighlightedCode

// ── 头部概览与状态切换卡片 ──

/** 剪贴板详情头部卡片：类型徽标、更新时间、体量摘要及可一键切换的置顶/通知栏常驻胶囊。 */
@Composable
internal fun ClipboardDetailHeaderCard(
    record: ClipboardRecord,
    onTogglePin: () -> Unit,
    onToggleNotification: () -> Unit,
) {
    val timeSummary =
        remember(record.updatedAt, record.createdAt) {
            val rel = formatRelativeTime(record.updatedAt)
            val abs = formatAbsoluteTime(record.updatedAt)
            val base = if (rel == abs) abs else "$rel · $abs"
            if (record.createdAt != record.updatedAt) "$base (已更新)" else base
        }
    val sizeSummary =
        remember(record.content) {
            val lines = if (record.content.isEmpty()) 0 else record.content.count { it == '\n' } + 1
            val bytes = record.content.toByteArray(Charsets.UTF_8).size
            val byteLabel =
                if (bytes >= 1024) String.format(java.util.Locale.US, "%.1f KB", bytes / 1024f) else "$bytes B"
            if (lines > 1) "$lines 行 · ${record.content.length} 字 · $byteLabel"
            else "${record.content.length} 字 · $byteLabel"
        }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ContentTypeBadge(contentType = record.contentType)
                    Text(
                        text = sizeSummary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = timeSummary,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ToggleStatusChip(
                    label = if (record.pinned) "已置顶" else "置顶列表",
                    active = record.pinned,
                    icon = Icons.Default.PushPin,
                    activeBg = MaterialTheme.colorScheme.primaryContainer,
                    activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = onTogglePin,
                )
                ToggleStatusChip(
                    label = if (record.notificationPinned) "已固定通知栏" else "固定到通知栏",
                    active = record.notificationPinned,
                    icon = Icons.Default.NotificationImportant,
                    activeBg = MaterialTheme.colorScheme.tertiaryContainer,
                    activeFg = MaterialTheme.colorScheme.onTertiaryContainer,
                    onClick = onToggleNotification,
                )
            }
        }
    }
}

// ── 正文内容卡片 ──

/** 剪贴板正文卡片：Markdown 默认原生双主题渲染、JSON/YAML 自动双主题高亮，普通文本支持内联 URL 点击与等宽切换。 */
@Composable
internal fun ClipboardDetailContentCard(
    record: ClipboardRecord,
    isMonospace: Boolean,
    isFormattedView: Boolean,
    onToggleMonospace: () -> Unit,
    onToggleFormattedView: () -> Unit,
    onCopyContent: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val isJson = remember(record.content, record.contentType) {
        record.contentType == "json" && info.loveyu.mfca.clipboard.isStrictJson(record.content)
    }
    val isYaml = record.contentType == "yaml"
    val isMarkdown = record.contentType == "markdown"
    val isSyntaxHighlighted = isJson || isYaml
    val displayText =
        remember(record.content, isJson, isFormattedView) {
            if (isJson && isFormattedView) prettifyJson(record.content) else record.content
        }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "正文内容",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isMarkdown) {
                        ToggleStatusChip(
                            label = if (isFormattedView) "渲染" else "原文",
                            active = isFormattedView,
                            icon = if (isFormattedView) Icons.Default.Visibility else Icons.Default.DataObject,
                            activeBg = MaterialTheme.colorScheme.primaryContainer,
                            activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                            onClick = onToggleFormattedView,
                        )
                    } else if (isJson) {
                        ToggleStatusChip(
                            label = if (isFormattedView) "格式化" else "原文",
                            active = isFormattedView,
                            icon = Icons.Default.DataObject,
                            activeBg = MaterialTheme.colorScheme.primaryContainer,
                            activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                            onClick = onToggleFormattedView,
                        )
                    }
                    if (!isSyntaxHighlighted && (!isMarkdown || !isFormattedView)) {
                        ToggleStatusChip(
                            label = "等宽",
                            active = isMonospace,
                            icon = Icons.Default.DataObject,
                            activeBg = MaterialTheme.colorScheme.primaryContainer,
                            activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                            onClick = onToggleMonospace,
                        )
                    }
                    ToggleStatusChip(
                        label = "复制",
                        active = false,
                        icon = Icons.Default.ContentCopy,
                        activeBg = MaterialTheme.colorScheme.primaryContainer,
                        activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                        onClick = { onCopyContent(displayText) },
                    )
                }
            }

            if (isMarkdown && isFormattedView) {
                MarkdownContent(
                    content = record.content,
                    onOpenUrl = onOpenUrl,
                    onCopyCode = onCopyCode,
                )
            } else if (isSyntaxHighlighted) {
                val lang = if (isJson) SyntaxLanguage.JSON else SyntaxLanguage.YAML
                val highlighted = rememberAsyncHighlightedCode(displayText, lang)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = highlighted,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.5.sp,
                                    lineHeight = 19.sp,
                                ),
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            } else {
                val linkColor = MaterialTheme.colorScheme.primary
                val annotated =
                    remember(displayText, linkColor) {
                        buildLinkedContent(displayText, linkColor, onOpenUrl)
                    }
                SelectionContainer {
                    Text(
                        text = annotated,
                        style =
                            if (isMonospace) {
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    lineHeight = 20.sp,
                                )
                            } else {
                                MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = 15.sp,
                                    lineHeight = 23.sp,
                                )
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleStatusChip(
    label: String,
    active: Boolean,
    icon: ImageVector,
    activeBg: Color,
    activeFg: Color,
    onClick: () -> Unit,
) {
    val bg = if (active) activeBg else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (active) activeFg else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(13.dp), tint = fg)
            Spacer(Modifier.size(4.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = fg)
        }
    }
}

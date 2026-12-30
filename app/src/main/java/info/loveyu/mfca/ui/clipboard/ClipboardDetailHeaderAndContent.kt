package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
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
import info.loveyu.mfca.ui.component.rememberAsyncHighlightedCode
import info.loveyu.mfca.util.formatStrictJsonOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    // 单次解析同时完成严格 JSON 校验与缩进美化，超过 16KB 切后台线程避免阻塞主线程首帧
    val prettyJsonOrNull by
        produceState<String?>(
            initialValue =
                if (record.contentType == "json" && record.content.length <= 16_384) {
                    formatStrictJsonOrNull(record.content)
                } else {
                    null
                },
            record.content,
            record.contentType,
        ) {
            if (record.contentType == "json" && record.content.length > 16_384) {
                value = withContext(Dispatchers.Default) { formatStrictJsonOrNull(record.content) }
            }
        }
    val isJson = prettyJsonOrNull != null
    val isYaml = record.contentType == "yaml"
    val isMarkdown = record.contentType == "markdown"
    val isSyntaxHighlighted = isJson || isYaml
    val displayText = if (isJson && isFormattedView) prettyJsonOrNull ?: record.content else record.content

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
                    remember(displayText, linkColor, onOpenUrl) {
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

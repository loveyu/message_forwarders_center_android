package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.NotificationImportant
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.MarkdownParser
import info.loveyu.mfca.ui.component.SyntaxLanguage
import info.loveyu.mfca.ui.component.formatRelativeTime
import info.loveyu.mfca.ui.component.rememberHighlightedCode

@Composable
internal fun typeBadgeColors(contentType: String): Pair<Color, Color> {
    return when (contentType) {
        "html" -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        "json" -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        "yaml" -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
}

@Composable
internal fun ClipboardRecordWhitespaceRow(record: ClipboardRecord, summary: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text =
                buildAnnotatedString {
                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) { append(summary) }
                },
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatCardTime(record.updatedAt),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** 统一剪贴板卡片内容与元信息行：支持单行紧凑态、代码语法高亮预览及置顶/类型/链接摘要。 */
@Composable
internal fun ClipboardRecordRichRow(
    record: ClipboardRecord,
    preview: String,
    isShort: Boolean,
    isPureUrl: Boolean,
    urls: List<String>,
) {
    val hasFooterBadges =
        record.contentType != "text" ||
            record.pinned ||
            record.notificationPinned ||
            urls.isNotEmpty() ||
            record.contentLength >= 200

    if (isShort && !hasFooterBadges) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = preview,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatCardTime(record.updatedAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        return
    }

    val isCodePreview =
        record.contentType == "yaml" ||
            (record.contentType == "json" && isLikelyJsonContent(record.content))
    if (isCodePreview) {
        val lang = if (record.contentType == "json") SyntaxLanguage.JSON else SyntaxLanguage.YAML
        val highlighted = rememberHighlightedCode(preview, lang)
        Text(
            text = highlighted,
            style =
                MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                ),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    } else {
        val displayPreview =
            if (record.contentType == "markdown") {
                remember(preview) { MarkdownParser.toPlainSummary(preview) }
            } else {
                preview
            }
        Text(
            text = displayPreview,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = if (isPureUrl) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (record.pinned) {
                Icon(
                    Icons.Default.PushPin,
                    contentDescription = "已置顶",
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            if (record.notificationPinned) {
                Icon(
                    Icons.Default.NotificationImportant,
                    contentDescription = "通知栏置顶",
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (record.contentType != "text") {
                val (bgColor, fgColor) = typeBadgeColors(record.contentType)
                Surface(shape = RoundedCornerShape(6.dp), color = bgColor) {
                    Text(
                        text = record.contentType.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        color = fgColor,
                    )
                }
            }
            if (urls.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        Icons.Default.Link,
                        contentDescription = "链接",
                        modifier = Modifier.size(13.dp),
                        tint = if (isPureUrl) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (urls.size > 1) {
                        Text(
                            text = "${urls.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (record.contentLength >= 200) {
                Text(
                    text = formatCompactLength(record.contentLength),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
        Text(
            text = formatCardTime(record.updatedAt),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatCompactLength(chars: Int): String =
    if (chars >= 1000) String.format(java.util.Locale.US, "%.1fK字", chars / 1000f) else "${chars}字"

private val BASH_ASSOC_ARRAY_PREFIX_REGEX = Regex("""^"[^"\n]*"\s*]\s*=""")

/** 列表预览截断内容快速判断：排除旧版误标为 json 的 `[PROD]...` / `["k"]=...` / `{ k: ... }` 非 JSON 文本。 */
internal fun isLikelyJsonContent(raw: String): Boolean {
    val trimmed = raw.trimStart()
    if (trimmed.length < 2) return false
    val first = trimmed[0]
    if (first != '{' && first != '[') return false
    val inner = trimmed.drop(1).trimStart()
    val innerFirst = inner.firstOrNull() ?: return false
    if (first == '{') return innerFirst == '"' || innerFirst == '}'
    if (innerFirst !in charArrayOf('"', '{', '[', '-', ']', 't', 'f', 'n') && !innerFirst.isDigit()) {
        return false
    }
    // 排除 bash 关联数组 `["key"]="val"` 形态
    if (innerFirst == '"' && BASH_ASSOC_ARRAY_PREFIX_REGEX.containsMatchIn(inner)) return false
    return true
}

private fun formatCardTime(timestamp: Long): String {
    val diff = System.currentTimeMillis() - timestamp
    if (diff < java.util.concurrent.TimeUnit.DAYS.toMillis(7)) {
        return formatRelativeTime(timestamp)
    }
    val nowYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    val targetCal = java.util.Calendar.getInstance().apply { timeInMillis = timestamp }
    val pattern = if (targetCal.get(java.util.Calendar.YEAR) == nowYear) "MM-dd HH:mm" else "yyyy-MM-dd"
    return java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(timestamp))
}

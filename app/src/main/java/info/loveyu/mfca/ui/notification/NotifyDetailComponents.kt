@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.notification

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.ui.component.URL_REGEX
import info.loveyu.mfca.ui.component.formatAbsoluteTime
import info.loveyu.mfca.ui.component.formatRelativeTime
import info.loveyu.mfca.util.cache.IconCacheManager

// ── 图标与数据格式化 ──

/** 展示通知图标，无图标或加载失败时回退到统一的通知占位图标。 */
@Composable
fun NotifyIcon(record: NotifyRecord, size: Dp) {
    val context = LocalContext.current
    var iconBitmap by remember(record.iconUrl) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(record.iconUrl) {
        iconBitmap =
            if (!record.iconUrl.isNullOrBlank()) {
                IconCacheManager.getInstance(context).getIcon(record.iconUrl, null)
            } else {
                null
            }
    }
    val shape = RoundedCornerShape(10.dp)
    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap!!.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(size).clip(shape),
        )
    } else {
        Box(
            modifier =
                Modifier.size(size)
                    .background(MaterialTheme.colorScheme.secondaryContainer, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Notifications,
                contentDescription = null,
                modifier = Modifier.size(size * 0.52f),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/** 格式化原始数据，JSON 自动缩进并还原 org.json 对正斜杠的转义。 */
fun formatRawData(rawData: String): String {
    return try {
        val trimmed = rawData.trimStart()
        val pretty =
            when {
                trimmed.startsWith("{") -> org.json.JSONObject(rawData).toString(2)
                trimmed.startsWith("[") -> org.json.JSONArray(rawData).toString(2)
                else -> return rawData
            }
        pretty.replace("\\/", "/")
    } catch (_: Exception) {
        rawData
    }
}

/** 将正文中的 URL 转为可点击高亮链接，兼顾末尾标点裁剪。 */
internal fun buildLinkedContent(
    content: String,
    linkColor: Color,
    onOpenUrl: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    append(content)
    val linkStyle =
        TextLinkStyles(
            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
        )
    URL_REGEX.findAll(content).forEach { match ->
        val cleaned = match.value.trimEnd(',', '.', ';', '!', '?', ':', ')', '\'', '"')
        if (cleaned.length <= 8) return@forEach
        val start = match.range.first
        addLink(
            LinkAnnotation.Clickable(tag = "url", styles = linkStyle) { onOpenUrl(cleaned) },
            start = start,
            end = start + cleaned.length,
        )
    }
}

// ── 头部摘要卡片 ──

/** 通知详情头部卡片：图标、完整标题、时间以及渠道与来源摘要标签。 */
@Composable
internal fun NotifyHeaderCard(record: NotifyRecord, onOpenChannelSettings: () -> Unit) {
    val timeSummary =
        remember(record.createdAt) {
            val rel = formatRelativeTime(record.createdAt)
            val abs = formatAbsoluteTime(record.createdAt)
            if (rel == abs) abs else "$rel · $abs"
        }
    val metaBadges =
        remember(record.outputName, record.sourceRule, record.popup, record.persistent) {
            buildList {
                if (record.outputName.isNotBlank()) add(record.outputName)
                record.sourceRule
                    ?.takeIf { it.isNotBlank() && it != record.outputName }
                    ?.let { add(it) }
                if (record.popup) add("弹窗")
                if (record.persistent) add("常驻")
            }
        }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                NotifyIcon(record = record, size = 44.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectionContainer {
                        Text(
                            text = record.title.ifBlank { "(无标题)" },
                            style =
                                MaterialTheme.typography.titleMedium.copy(
                                    fontSize = 18.sp,
                                    lineHeight = 24.sp,
                                ),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = timeSummary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ChannelBadge(channel = record.channel, onClick = onOpenChannelSettings)
                metaBadges.forEach { badge ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelBadge(channel: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                Icons.Default.Tune,
                contentDescription = "渠道设置",
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = channel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

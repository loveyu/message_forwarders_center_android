package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationImportant
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.formatRelativeTime
import info.loveyu.mfca.ui.component.utf8ByteLength

/** 剪贴板详情头部卡片：首行紧凑展示类型/体量/相对时间，下方等宽双列快捷切换置顶与通知栏常驻。 */
@Composable
internal fun ClipboardDetailHeaderCard(
    record: ClipboardRecord,
    onTogglePin: () -> Unit,
    onToggleNotification: () -> Unit,
) {
    val timeLabel =
        remember(record.updatedAt, record.createdAt) {
            val rel = formatRelativeTime(record.updatedAt)
            if (record.createdAt != record.updatedAt) "$rel · 已更新" else rel
        }
    val sizeSummary =
        remember(record.content) {
            val lines = if (record.content.isEmpty()) 0 else record.content.count { it == '\n' } + 1
            val bytes = utf8ByteLength(record.content)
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
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    ContentTypeBadge(contentType = record.contentType)
                    Text(
                        text = sizeSummary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = timeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HeaderActionToggleButton(
                    label = if (record.pinned) "已置顶" else "置顶列表",
                    active = record.pinned,
                    icon = Icons.Default.PushPin,
                    activeBg = MaterialTheme.colorScheme.primaryContainer,
                    activeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = onTogglePin,
                    modifier = Modifier.weight(1f),
                )
                HeaderActionToggleButton(
                    label = if (record.notificationPinned) "已固定通知栏" else "固定通知栏",
                    active = record.notificationPinned,
                    icon = Icons.Default.NotificationImportant,
                    activeBg = MaterialTheme.colorScheme.tertiaryContainer,
                    activeFg = MaterialTheme.colorScheme.onTertiaryContainer,
                    onClick = onToggleNotification,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HeaderActionToggleButton(
    label: String,
    active: Boolean,
    icon: ImageVector,
    activeBg: Color,
    activeFg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (active) activeBg else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (active) activeFg else MaterialTheme.colorScheme.onSurfaceVariant
    val border =
        if (active) null
        else BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = border,
        modifier = modifier.height(36.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = fg)
            Spacer(Modifier.size(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

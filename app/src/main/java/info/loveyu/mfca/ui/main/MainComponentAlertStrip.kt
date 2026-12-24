package info.loveyu.mfca.ui.main

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.getComponentTypeName
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.ErrorCardBgDark
import info.loveyu.mfca.ui.theme.ErrorCardBgLight
import info.loveyu.mfca.ui.theme.WarningCardBgDark
import info.loveyu.mfca.ui.theme.WarningCardBgLight

/** 首页标题行内联告警胶囊（避免 Surface(onClick) 隐式撑高标题行）。 */
@Composable
internal fun InlineStatusTag(
    text: String,
    color: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(color.copy(alpha = 0.14f))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 首页组件卡片底部的异常/未就绪紧凑告警条（最多展示前 2 条）。 */
@Composable
internal fun ProblemAlertStrip(
    problemItems: List<ComponentStatus>,
    isDark: Boolean,
    onOpenDetail: (ComponentStatus) -> Unit,
    onViewAllProblems: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        problemItems.take(2).forEach { item ->
            val isError = item.health == ComponentHealth.ERROR
            val bg =
                if (isError) {
                    if (isDark) ErrorCardBgDark else ErrorCardBgLight
                } else {
                    if (isDark) WarningCardBgDark else WarningCardBgLight
                }
            val accent = getHealthColor(item.health, isDark)
            val reason =
                (item.error ?: item.notEnabledReason ?: "尚未就绪")
                    .lineSequence()
                    .firstOrNull()
                    .orEmpty()

            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(bg)
                        .clickable { onOpenDetail(item) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(accent))
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 120.dp),
                )
                Text(
                    text = getComponentTypeName(item.type),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(modifier = Modifier.width(2.dp))
                Text(
                    text = reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = accent.copy(alpha = 0.7f),
                )
            }
        }
        if (problemItems.size > 2) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onViewAllProblems)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "查看全部 ${problemItems.size} 个异常/未就绪组件",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

package info.loveyu.mfca.ui.allcomponents

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.ComponentType
import info.loveyu.mfca.ui.component.getComponentIcon
import info.loveyu.mfca.ui.component.getComponentTypeAccentColor
import info.loveyu.mfca.ui.component.getComponentTypeName
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/** 可折叠细分类分组头，展示类型图标、名称、运行/总数与异常提醒。 */
@Composable
fun ComponentGroupHeader(
    type: ComponentType,
    items: List<ComponentStatus>,
    collapsed: Boolean,
    onToggleCollapse: () -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val runningCount = remember(items) { items.count { it.health == ComponentHealth.RUNNING } }
    val problemCount =
        remember(items) {
            items.count {
                it.health == ComponentHealth.ERROR || it.health == ComponentHealth.DEGRADED
            }
        }
    val accent = getComponentTypeAccentColor(type, isDark)

    Surface(
        onClick = onToggleCollapse,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = getComponentIcon(type),
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = getComponentTypeName(type),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "$runningCount/${items.size}",
                    style =
                        MaterialTheme.typography.labelMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (problemCount > 0) {
                    val problemColor = getHealthColor(ComponentHealth.ERROR, isDark)
                    Surface(
                        color = problemColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            text = "异常 $problemCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = problemColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            Icon(
                imageVector = if (collapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                contentDescription = if (collapsed) "展开分组" else "折叠分组",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** 统一四态健康徽章。 */
@Composable
internal fun HealthBadge(health: ComponentHealth, isDark: Boolean) {
    val color = getHealthColor(health, isDark)
    Surface(color = color.copy(alpha = 0.14f), shape = RoundedCornerShape(999.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
            Text(
                text = health.label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = color,
            )
        }
    }
}

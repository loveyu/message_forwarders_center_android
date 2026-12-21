package info.loveyu.mfca.ui.allcomponents

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.UpstreamLinkStatus
import info.loveyu.mfca.ui.component.copyPlainText
import info.loveyu.mfca.ui.component.extractComponentSummary
import info.loveyu.mfca.ui.component.getComponentIcon
import info.loveyu.mfca.ui.component.getComponentTypeAccentColor
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.ErrorCardBgDark
import info.loveyu.mfca.ui.theme.ErrorCardBgLight
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/** 紧凑高密度组件行卡片：克制表面底色 + 左侧状态竖条 + 结构化摘要 + 按需告警与快捷复制。 */
@Composable
fun ComponentListItem(
    component: ComponentStatus,
    onClick: () -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val context = LocalContext.current
    val health = component.health
    val healthColor = getHealthColor(health, isDark)
    val typeAccent = getComponentTypeAccentColor(component.type, isDark)
    val summary =
        remember(
            component.key,
            component.details,
            component.copyableLinks,
            component.upstreamLinks,
        ) {
            extractComponentSummary(component)
        }

    val containerColor =
        if (health == ComponentHealth.ERROR) {
            if (isDark) ErrorCardBgDark else ErrorCardBgLight
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    val borderColor =
        when (health) {
            ComponentHealth.ERROR -> healthColor.copy(alpha = 0.5f)
            ComponentHealth.DEGRADED -> healthColor.copy(alpha = 0.4f)
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        }

    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(0.75.dp, borderColor),
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(modifier = Modifier.width(3.5.dp).fillMaxHeight().background(healthColor))

            Column(
                modifier = Modifier.weight(1f).padding(horizontal = 11.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = getComponentIcon(component.type),
                            contentDescription = null,
                            tint =
                                if (health == ComponentHealth.DISABLED) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    typeAccent
                                },
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = component.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color =
                                if (health == ComponentHealth.DISABLED) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (component.copyableLinks.isNotEmpty()) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(6.dp),
                                modifier =
                                    Modifier.clickable {
                                        val link = component.copyableLinks.first()
                                        val copied = copyPlainText(context, "组件地址", link)
                                        Toast.makeText(
                                                context,
                                                if (copied) "已复制: $link" else "复制失败",
                                                Toast.LENGTH_SHORT,
                                            )
                                            .show()
                                    },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "复制访问地址",
                                    modifier = Modifier.padding(4.dp).size(13.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HealthBadge(health = health, isDark = isDark)
                    }
                }

                if (summary.badges.isNotEmpty() || summary.primaryText.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        summary.badges.forEach { badge ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(4.dp),
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        if (summary.primaryText.isNotBlank()) {
                            Text(
                                text = summary.primaryText,
                                style =
                                    MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                if (!summary.secondaryText.isNullOrBlank()) {
                    Text(
                        text = summary.secondaryText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (component.upstreamLinks.size > 1) {
                    MultiUpstreamIndicator(component.upstreamLinks, isDark)
                }

                val reasonText = component.error ?: component.notEnabledReason
                if (!reasonText.isNullOrBlank()) {
                    Text(
                        text = reasonText.lineSequence().firstOrNull().orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color =
                            when {
                                component.error != null ->
                                    getHealthColor(ComponentHealth.ERROR, isDark)
                                health == ComponentHealth.DEGRADED ->
                                    getHealthColor(ComponentHealth.DEGRADED, isDark)
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun MultiUpstreamIndicator(
    upstreamLinks: List<UpstreamLinkStatus>,
    isDark: Boolean,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "上游",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        upstreamLinks.forEach { upstream ->
            val dotColor =
                when {
                    upstream.isConnected -> getHealthColor(ComponentHealth.RUNNING, isDark)
                    upstream.isNetworkEnabled -> getHealthColor(ComponentHealth.DEGRADED, isDark)
                    else -> getHealthColor(ComponentHealth.DISABLED, isDark)
                }
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        }
        val connected = upstreamLinks.count { it.isConnected }
        Text(
            text = "$connected/${upstreamLinks.size} 已连",
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

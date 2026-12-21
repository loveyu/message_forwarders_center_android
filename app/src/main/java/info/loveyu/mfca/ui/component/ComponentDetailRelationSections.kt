package info.loveyu.mfca.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** 上游链接状态区，支持点击直接跳转到对应 Link 组件详情。 */
@Composable
internal fun UpstreamLinksSection(
    upstreamLinks: List<UpstreamLinkStatus>,
    allComponents: List<ComponentStatus>,
    isDark: Boolean,
    onSelectComponent: ((String) -> Unit)?,
) {
    DetailSectionCard(title = "上游链接 (${upstreamLinks.size})") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            upstreamLinks.forEach { upstream ->
                val target =
                    allComponents.find {
                        it.type == ComponentType.LINK && it.id == upstream.linkId
                    }
                val dotColor =
                    when {
                        upstream.isConnected -> getHealthColor(ComponentHealth.RUNNING, isDark)
                        upstream.isNetworkEnabled ->
                            getHealthColor(ComponentHealth.DEGRADED, isDark)
                        else -> getHealthColor(ComponentHealth.DISABLED, isDark)
                    }
                val statusText =
                    when {
                        upstream.isConnected -> "已连接"
                        upstream.isNetworkEnabled -> "待连接"
                        else -> "未启用"
                    }
                val clickable = target != null && onSelectComponent != null

                Surface(
                    onClick = {
                        if (target != null && onSelectComponent != null) {
                            onSelectComponent(target.key)
                        }
                    },
                    enabled = clickable,
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border =
                        BorderStroke(
                            0.75.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        ),
                ) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            Box(
                                modifier =
                                    Modifier.size(8.dp).clip(CircleShape).background(dotColor),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    text = upstream.linkId,
                                    style =
                                        MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = upstream.typeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = dotColor,
                            )
                            if (clickable) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = "查看链接详情",
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 关联组件区，支持一键跳转至上下游 Link / Input / Rule / Output / Queue / Plugin。 */
@Composable
internal fun RelatedComponentsSection(
    related: List<RelatedComponentRef>,
    isDark: Boolean,
    onSelectComponent: (String) -> Unit,
) {
    DetailSectionCard(title = "关联组件 (${related.size})") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            related.forEach { ref ->
                val target = ref.item
                val targetHealthColor = getHealthColor(target.health, isDark)
                val targetAccent = getComponentTypeAccentColor(target.type, isDark)
                Surface(
                    onClick = { onSelectComponent(target.key) },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border =
                        BorderStroke(
                            0.75.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        ),
                ) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = ref.relation,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                color = targetAccent.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(4.dp),
                            ) {
                                Text(
                                    text = getComponentTypeName(target.type),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = targetAccent,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                            Text(
                                text = target.name,
                                style =
                                    MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(targetHealthColor),
                            )
                            Text(
                                text = target.health.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = targetHealthColor,
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "跳转组件详情",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

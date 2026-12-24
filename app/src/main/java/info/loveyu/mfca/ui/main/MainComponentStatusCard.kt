package info.loveyu.mfca.ui.main

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.R
import info.loveyu.mfca.ui.component.CategorySummary
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.ComponentHealthFilter
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.computeCategorySummaries
import info.loveyu.mfca.ui.component.computeHealthStats
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/**
 * 首页极简组件状态卡片（与首页上下卡片保持一致的 Material 3 扁平质感）：
 * - 标题行整行可点击进入全部组件页，仅异常/未就绪使用告警色
 * - 下方单行等宽无框指标条呈现各逻辑大类运行/总数，点击直达对应分类筛选
 * - 仅在存在异常或未就绪组件时展开紧凑告警条，零异常时不占用额外高度
 */
@Composable
fun MainComponentStatusCard(
    allComponents: List<ComponentStatus>,
    isServiceRunning: Boolean,
    onOpenAllComponents: (ComponentCategory?, ComponentHealthFilter?) -> Unit,
    onOpenComponentDetail: (ComponentStatus) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDarkTheme.current
    val stats = remember(allComponents) { computeHealthStats(allComponents) }
    val categorySummaries = remember(allComponents) { computeCategorySummaries(allComponents) }
    val problemItems =
        remember(allComponents, isServiceRunning) {
            allComponents
                .filter {
                    it.health == ComponentHealth.ERROR ||
                        (isServiceRunning && it.health == ComponentHealth.DEGRADED)
                }
                .sortedWith(
                    compareBy<ComponentStatus> { it.health.sortOrder }.thenBy { it.name },
                )
        }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ── 顶部标题行（与日志卡片视觉统一） ──
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onOpenAllComponents(null, null) }
                        .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.component_status),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                    if (stats.total > 0) {
                        val summaryColor =
                            when {
                                stats.error > 0 -> getHealthColor(ComponentHealth.ERROR, isDark)
                                isServiceRunning && stats.degraded > 0 ->
                                    getHealthColor(ComponentHealth.DEGRADED, isDark)
                                isServiceRunning -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        Text(
                            text = "${stats.running}/${stats.total} 运行",
                            style =
                                MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                            color = summaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (stats.error > 0) {
                        InlineStatusTag(
                            text = "${stats.error} 异常",
                            color = getHealthColor(ComponentHealth.ERROR, isDark),
                            onClick = { onOpenAllComponents(null, ComponentHealthFilter.PROBLEM) },
                        )
                    } else if (isServiceRunning && stats.degraded > 0) {
                        InlineStatusTag(
                            text = "${stats.degraded} 未就绪",
                            color = getHealthColor(ComponentHealth.DEGRADED, isDark),
                            onClick = { onOpenAllComponents(null, ComponentHealthFilter.PROBLEM) },
                        )
                    } else if (!isServiceRunning) {
                        Text(
                            text = "服务未运行",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (stats.disabled > 0) {
                        Text(
                            text = "${stats.disabled} 未启用",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable {
                                        onOpenAllComponents(null, ComponentHealthFilter.DISABLED)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.all_components_title),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (stats.total == 0) {
                Text(
                    text = "暂无已配置组件",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                )

                // ── 无框单行分类指标条 ──
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    categorySummaries.forEachIndexed { index, summary ->
                        CategoryMetricColumn(
                            summary = summary,
                            isServiceRunning = isServiceRunning,
                            isDark = isDark,
                            onClick = { onOpenAllComponents(summary.category, null) },
                            modifier = Modifier.weight(1f),
                        )
                        if (index < categorySummaries.lastIndex) {
                            Box(
                                modifier =
                                    Modifier
                                        .width(0.5.dp)
                                        .height(22.dp)
                                        .background(
                                            MaterialTheme.colorScheme.outlineVariant.copy(
                                                alpha = 0.45f,
                                            ),
                                        ),
                            )
                        }
                    }
                }

                if (problemItems.isNotEmpty()) {
                    ProblemAlertStrip(
                        problemItems = problemItems,
                        isDark = isDark,
                        onOpenDetail = onOpenComponentDetail,
                        onViewAllProblems = {
                            onOpenAllComponents(null, ComponentHealthFilter.PROBLEM)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CategoryMetricColumn(
    summary: CategorySummary,
    isServiceRunning: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryColor =
        when {
            summary.error > 0 -> getHealthColor(ComponentHealth.ERROR, isDark)
            isServiceRunning && summary.degraded > 0 ->
                getHealthColor(ComponentHealth.DEGRADED, isDark)
            summary.running > 0 -> MaterialTheme.colorScheme.onSurface
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)

    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text =
                buildAnnotatedString {
                    withStyle(
                        SpanStyle(
                            color = primaryColor,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                    ) {
                        append(summary.running.toString())
                    }
                    withStyle(
                        SpanStyle(
                            color = secondaryColor,
                            fontWeight = FontWeight.Normal,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                    ) {
                        append("/${summary.total}")
                    }
                },
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = summary.category.label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

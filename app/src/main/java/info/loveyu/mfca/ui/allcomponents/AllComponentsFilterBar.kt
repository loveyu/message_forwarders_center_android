package info.loveyu.mfca.ui.allcomponents

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.component.CategorySummary
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.ComponentHealthFilter
import info.loveyu.mfca.ui.component.ComponentHealthStats
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/** 全部组件页顶部搜索输入框。 */
@Composable
internal fun ComponentSearchBar(
    keyword: String,
    onKeywordChange: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = keyword,
        onValueChange = onKeywordChange,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
        placeholder = {
            Text(
                text = "搜索名称 / ID / URL / Topic / 错误信息",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
        },
        trailingIcon = {
            IconButton(
                onClick = { if (keyword.isNotEmpty()) onKeywordChange("") else onClose() },
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "清除或收起搜索",
                    modifier = Modifier.size(18.dp),
                )
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(10.dp),
        textStyle = MaterialTheme.typography.bodyMedium,
    )
}

/** 四态健康计数筛选条 + 横向大类筛选胶囊 + 展开/折叠工具栏。 */
@Composable
internal fun AllComponentsFilterBar(
    stats: ComponentHealthStats,
    categorySummaries: List<CategorySummary>,
    selectedHealth: ComponentHealthFilter,
    selectedCategory: ComponentCategory?,
    matchedCount: Int,
    hasActiveFilter: Boolean,
    allCollapsed: Boolean,
    groupCount: Int,
    onSelectHealth: (ComponentHealthFilter) -> Unit,
    onSelectCategory: (ComponentCategory?) -> Unit,
    onClearAll: () -> Unit,
    onToggleCollapseAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDarkTheme.current
    fun toggle(target: ComponentHealthFilter) {
        onSelectHealth(if (selectedHealth == target) ComponentHealthFilter.ALL else target)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HealthStatFilterCard(
                label = "全部",
                count = stats.total,
                accentColor = MaterialTheme.colorScheme.primary,
                selected = selectedHealth == ComponentHealthFilter.ALL,
                onClick = { onSelectHealth(ComponentHealthFilter.ALL) },
                modifier = Modifier.weight(1f),
            )
            HealthStatFilterCard(
                label = "运行中",
                count = stats.running,
                accentColor = getHealthColor(ComponentHealth.RUNNING, isDark),
                selected = selectedHealth == ComponentHealthFilter.RUNNING,
                onClick = { toggle(ComponentHealthFilter.RUNNING) },
                modifier = Modifier.weight(1f),
            )
            HealthStatFilterCard(
                label = "异常/待命",
                count = stats.problem,
                accentColor =
                    when {
                        stats.error > 0 -> getHealthColor(ComponentHealth.ERROR, isDark)
                        stats.degraded > 0 -> getHealthColor(ComponentHealth.DEGRADED, isDark)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                selected = selectedHealth == ComponentHealthFilter.PROBLEM,
                onClick = { toggle(ComponentHealthFilter.PROBLEM) },
                modifier = Modifier.weight(1f),
            )
            HealthStatFilterCard(
                label = "未启用",
                count = stats.disabled,
                accentColor = getHealthColor(ComponentHealth.DISABLED, isDark),
                selected = selectedHealth == ComponentHealthFilter.DISABLED,
                onClick = { toggle(ComponentHealthFilter.DISABLED) },
                modifier = Modifier.weight(1f),
            )
        }

        AllComponentsCategoryBar(
            totalCount = stats.total,
            categorySummaries = categorySummaries,
            selectedCategory = selectedCategory,
            onSelectCategory = onSelectCategory,
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text =
                    if (hasActiveFilter) "已筛选 $matchedCount / ${stats.total} 个组件"
                    else "共 ${stats.total} 个组件 · $groupCount 个分组",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (hasActiveFilter) {
                    TextButton(
                        onClick = onClearAll,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp),
                    ) {
                        Text("清空筛选", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (groupCount > 1) {
                    TextButton(
                        onClick = onToggleCollapseAll,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp),
                    ) {
                        Text(
                            text = if (allCollapsed) "全部展开" else "全部折叠",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthStatFilterCard(
    label: String,
    count: Int,
    accentColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor =
        if (selected) accentColor.copy(alpha = 0.14f)
        else MaterialTheme.colorScheme.surfaceContainerLow
    val borderColor =
        if (selected) accentColor else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)

    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.25.dp else 0.75.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = count.toString(),
                style =
                    MaterialTheme.typography.titleMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    ),
                color =
                    if (count > 0 || selected) accentColor
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

package info.loveyu.mfca.ui.allcomponents

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.component.CategorySummary
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentHealth
import info.loveyu.mfca.ui.component.getComponentCategoryAccentColor
import info.loveyu.mfca.ui.component.getComponentCategoryIcon
import info.loveyu.mfca.ui.component.getHealthColor
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/** 逻辑大类横向快速筛选胶囊条。 */
@Composable
internal fun AllComponentsCategoryBar(
    totalCount: Int,
    categorySummaries: List<CategorySummary>,
    selectedCategory: ComponentCategory?,
    onSelectCategory: (ComponentCategory?) -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    if (categorySummaries.isEmpty()) return

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CategoryFilterPill(
            label = "全部类型",
            countText = "$totalCount",
            selected = selectedCategory == null,
            accentColor = MaterialTheme.colorScheme.primary,
            hasProblem = false,
            icon = null,
            onClick = { onSelectCategory(null) },
        )
        categorySummaries.forEach { summary ->
            val selected = selectedCategory == summary.category
            CategoryFilterPill(
                label = summary.category.label,
                countText = "${summary.running}/${summary.total}",
                selected = selected,
                accentColor = getComponentCategoryAccentColor(summary.category, isDark),
                hasProblem = summary.problem > 0,
                icon = getComponentCategoryIcon(summary.category),
                onClick = { onSelectCategory(if (selected) null else summary.category) },
            )
        }
    }
}

@Composable
private fun CategoryFilterPill(
    label: String,
    countText: String,
    selected: Boolean,
    accentColor: Color,
    hasProblem: Boolean,
    icon: ImageVector?,
    onClick: () -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val bg =
        if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceContainerLow
    val fg =
        if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    val border =
        if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(0.75.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = if (selected) fg else accentColor,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = fg,
            )
            Text(
                text = countText,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = fg.copy(alpha = 0.8f),
            )
            if (hasProblem) {
                Box(
                    modifier =
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) MaterialTheme.colorScheme.onPrimary
                                else getHealthColor(ComponentHealth.ERROR, isDark),
                            ),
                )
            }
        }
    }
}

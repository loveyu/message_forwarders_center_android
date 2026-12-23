package info.loveyu.mfca.ui.component

import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import info.loveyu.mfca.ui.theme.ErrorCardBgDark
import info.loveyu.mfca.ui.theme.ErrorCardBgLight
import info.loveyu.mfca.ui.theme.ErrorCardIconDark
import info.loveyu.mfca.ui.theme.ErrorCardIconLight
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme
import info.loveyu.mfca.ui.theme.WarningCardBgDark
import info.loveyu.mfca.ui.theme.WarningCardBgLight
import info.loveyu.mfca.ui.theme.WarningCardIconDark
import info.loveyu.mfca.ui.theme.WarningCardIconLight

/**
 * 升级版组件详情弹窗：支持垂直滚动、四态健康语义、结构化分段以及关联组件连续跳转。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComponentDetailSheet(
    component: ComponentStatus?,
    sheetState: SheetState,
    onDismiss: () -> Unit,
    allComponents: List<ComponentStatus> = emptyList(),
    canNavigateBack: Boolean = false,
    onNavigateBack: (() -> Unit)? = null,
    onSelectComponent: ((String) -> Unit)? = null,
) {
    if (component == null) return

    val isDark = LocalIsDarkTheme.current
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    val sections = remember(component.details) { parseDetailSections(component.details) }
    val related =
        remember(component.key, component.details, allComponents) {
            findRelatedComponents(component, allComponents)
        }

    LaunchedEffect(component.key) {
        LinkManager.refreshNetworkState()
        scrollState.scrollTo(0)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DetailSheetHeader(component, isDark, canNavigateBack, onNavigateBack)

            if (!component.error.isNullOrBlank()) {
                DiagnosticBanner(
                    title = "组件运行异常",
                    message = component.error,
                    containerColor = if (isDark) ErrorCardBgDark else ErrorCardBgLight,
                    accentColor = if (isDark) ErrorCardIconDark else ErrorCardIconLight,
                    onCopy = {
                        val copied = copyPlainText(context, "组件异常信息", component.error)
                        Toast.makeText(
                                context,
                                if (copied) "已复制错误信息" else "复制失败",
                                Toast.LENGTH_SHORT,
                            )
                            .show()
                    },
                )
            }

            if (!component.isEnabled && !component.notEnabledReason.isNullOrBlank()) {
                DiagnosticBanner(
                    title = "当前条件未满足（未启用）",
                    message = component.notEnabledReason,
                    containerColor = if (isDark) WarningCardBgDark else WarningCardBgLight,
                    accentColor = if (isDark) WarningCardIconDark else WarningCardIconLight,
                )
            } else if (component.health == ComponentHealth.DEGRADED) {
                DiagnosticBanner(
                    title = "组件已启用但尚未就绪",
                    message =
                        component.notEnabledReason
                            ?: "服务可能尚未启动、正在建立连接或依赖上游链接未连通。",
                    containerColor = if (isDark) WarningCardBgDark else WarningCardBgLight,
                    accentColor = if (isDark) WarningCardIconDark else WarningCardIconLight,
                )
            }

            if (component.copyableLinks.isNotEmpty()) {
                CopyableLinksSection(links = component.copyableLinks)
            }

            if (component.upstreamLinks.isNotEmpty()) {
                UpstreamLinksSection(
                    upstreamLinks = component.upstreamLinks,
                    allComponents = allComponents,
                    isDark = isDark,
                    onSelectComponent = onSelectComponent,
                )
            }

            if (sections.isEmpty()) {
                DetailSectionCard(title = "详细信息") {
                    Text(
                        text = "无详细信息",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                sections.forEachIndexed { idx, section ->
                    StructuredDetailSectionView(
                        section = section,
                        componentId = if (idx == 0) component.id else null,
                    )
                }
            }

            if (related.isNotEmpty() && onSelectComponent != null) {
                RelatedComponentsSection(related, isDark, onSelectComponent)
            }

            if (component.type == ComponentType.UDP2RAW) {
                TextButton(
                    onClick = {
                        context.startActivity(
                            UnifiedLogActivity.intent(
                                context,
                                UnifiedLogSource.UDP2RAW,
                                udp2rawName = component.name,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("查看进程日志")
                }
            }
        }
    }
}

@Composable
private fun DetailSheetHeader(
    component: ComponentStatus,
    isDark: Boolean,
    canNavigateBack: Boolean,
    onNavigateBack: (() -> Unit)?,
) {
    val typeAccent = getComponentTypeAccentColor(component.type, isDark)
    val healthColor = getHealthColor(component.health, isDark)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (canNavigateBack && onNavigateBack != null) {
            TextButton(onClick = onNavigateBack, modifier = Modifier.padding(0.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上一组件", modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("返回上一组件", style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Surface(shape = RoundedCornerShape(10.dp), color = typeAccent.copy(alpha = 0.14f)) {
                    Icon(
                        imageVector = getComponentIcon(component.type),
                        contentDescription = null,
                        modifier = Modifier.padding(8.dp).size(22.dp),
                        tint = typeAccent,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = component.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = getComponentTypeName(component.type),
                            style = MaterialTheme.typography.labelSmall,
                            color = typeAccent,
                        )
                        if (component.id != component.name) {
                            Text(
                                text = component.id,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(color = healthColor.copy(alpha = 0.14f), shape = RoundedCornerShape(999.dp)) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(healthColor))
                    Text(
                        text = component.health.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = healthColor,
                    )
                }
            }
        }
    }
}

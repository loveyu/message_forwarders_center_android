package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mUiState

@Composable
internal fun StatusMetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    subValue: String? = null,
    highlight: Boolean = false,
    monoValue: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        color =
            if (highlight) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
            else MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        if (highlight) MaterialTheme.colorScheme.onTertiaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onClick != null) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint =
                            if (highlight) MaterialTheme.colorScheme.onTertiaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                fontFamily = if (monoValue) FontFamily.Monospace else FontFamily.Default,
                color =
                    if (highlight) MaterialTheme.colorScheme.onTertiaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subValue.isNullOrBlank()) {
                Text(
                    text = subValue,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = if (monoValue) FontFamily.Monospace else FontFamily.Default,
                    color =
                        if (highlight) MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal fun formatRuleModeLabel(mode: M2mRuleMode?): String =
    when (mode) {
        M2mRuleMode.rule -> "规则 (rule)"
        M2mRuleMode.global -> "全局 (global)"
        M2mRuleMode.direct -> "直连 (direct)"
        null -> "跟随配置"
    }

internal fun formatM2mLogLevelLabel(level: M2mLogLevel?): String = level?.name ?: "跟随配置"

internal fun formatAccessControlLabel(mode: M2mAccessControlMode?, count: Int): String =
    when (mode) {
        M2mAccessControlMode.acceptAll -> "全部应用"
        M2mAccessControlMode.include -> "仅选中 ($count)"
        M2mAccessControlMode.exclude -> "排除选中 ($count)"
        M2mAccessControlMode.proxyOnly -> "纯代理（无VPN）"
        null -> "未选择"
    }

/** 首页紧凑端口摘要行：展示对外固定代理端口与 TUN 内部随机端口，点击直接打开端口配置弹窗。 */
@Composable
internal fun M2mRuntimePortSummaryRow(
    uiState: M2mUiState,
    onOpenGlobalPortSheet: () -> Unit,
) {
    if (!uiState.hasVpnConfig) return
    val isRunning = uiState.runtimeStatus == M2mRuntimeStatus.running
    val portSummary =
        if (isRunning) {
            buildString {
                val proxyText =
                    if (uiState.activeProxyPorts.isNotEmpty()) {
                        uiState.activeProxyPorts.joinToString(", ")
                    } else {
                        "未监听"
                    }
                append("对外代理: $proxyText")
                if (uiState.activeVpnInternalPort > 0) {
                    append(" · TUN 内部: ${uiState.activeVpnInternalPort}")
                }
            }
        } else {
            "对外代理: ${uiState.configuredProxyPorts.joinToString(", ")}（未运行）"
        }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenGlobalPortSheet),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = portSummary,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "修改",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
internal fun NoticeBanner(text: String, isError: Boolean) {
    Surface(
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

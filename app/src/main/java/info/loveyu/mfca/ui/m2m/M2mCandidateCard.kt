@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun M2mCandidateCard(
    candidate: M2mCandidateState,
    uiState: M2mUiState,
    isWorking: Boolean,
    actionError: String?,
    onDownloadConfig: () -> Unit,
    onDeleteConfig: () -> Unit,
) {
    val sdf = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val isRunning = uiState.runningCandidateName == candidate.config.name
    val isManualSelected =
        uiState.switchMode == M2mSwitchMode.manual &&
            uiState.manualCandidateName == candidate.config.name
    val isPending = uiState.pendingSwitchCandidateName == candidate.config.name
    val isInCooldown = candidate.config.name in uiState.cooldownCandidates
    val canManualSelect =
        candidate.config.enabled &&
            candidate.networkMatched &&
            candidate.configCacheState.isCached &&
            !uiState.isBusy

    val statusText: String
    val statusContainerColor: androidx.compose.ui.graphics.Color
    val statusContentColor: androidx.compose.ui.graphics.Color
    when {
        !candidate.config.enabled -> {
            statusText = "已禁用"
            statusContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            statusContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        isRunning -> {
            statusText = "运行中"
            statusContainerColor = MaterialTheme.colorScheme.primaryContainer
            statusContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        isPending -> {
            statusText = "即将切换"
            statusContainerColor = MaterialTheme.colorScheme.tertiaryContainer
            statusContentColor = MaterialTheme.colorScheme.onTertiaryContainer
        }
        isInCooldown -> {
            statusText = "故障冷却"
            statusContainerColor = MaterialTheme.colorScheme.errorContainer
            statusContentColor = MaterialTheme.colorScheme.onErrorContainer
        }
        !candidate.networkMatched -> {
            statusText = "未命中"
            statusContainerColor = MaterialTheme.colorScheme.errorContainer
            statusContentColor = MaterialTheme.colorScheme.onErrorContainer
        }
        !candidate.configCacheState.isCached -> {
            statusText = "待下载"
            statusContainerColor = MaterialTheme.colorScheme.secondaryContainer
            statusContentColor = MaterialTheme.colorScheme.onSecondaryContainer
        }
        else -> {
            statusText = "命中可用"
            statusContainerColor = MaterialTheme.colorScheme.secondaryContainer
            statusContentColor = MaterialTheme.colorScheme.onSecondaryContainer
        }
    }

    ElevatedCard(shape = RoundedCornerShape(14.dp)) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            // ── 标题行：名称 + 优先级 + 状态徽章 ──
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = candidate.config.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = "P${candidate.effectivePriority}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    if (isManualSelected) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = "临时",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                Surface(
                    color = statusContainerColor,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = statusContentColor,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }

            // ── 紧凑单行摘要：缓存 + 匹配原因 ──
            val cacheState = candidate.configCacheState
            val cacheSummary =
                if (cacheState.isCached) {
                    cacheState.lastUpdatedMs?.let { "已缓存 ${sdf.format(Date(it))}" } ?: "已缓存"
                } else {
                    "未缓存"
                }
            val ruleSummary =
                if (candidate.networkMatched) {
                    candidate.config.whenCondition?.takeIf { it.isNotBlank() }?.let { "when: $it" }
                        ?: candidate.config.deny?.takeIf { it.isNotBlank() }?.let { "deny: $it (未触发)" }
                        ?: "任意网络"
                } else {
                    candidate.matchReason ?: candidate.availabilityReason ?: "环境不符"
                }
            Text(
                text = "$cacheSummary · $ruleSummary",
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (candidate.networkMatched) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (actionError != null) {
                Text(
                    text = actionError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // ── 紧凑操作栏 ──
            M2mCandidateCardActionRow(
                candidate = candidate,
                uiState = uiState,
                isRunning = isRunning,
                isManualSelected = isManualSelected,
                canManualSelect = canManualSelect,
                isWorking = isWorking,
                onDownloadConfig = onDownloadConfig,
                onDeleteConfig = onDeleteConfig,
            )
        }
    }
}

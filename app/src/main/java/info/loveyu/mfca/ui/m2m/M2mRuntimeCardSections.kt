package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 运行卡片核心状态 2x2 指标概览：分应用匹配 / 规则模式 / 切换模式 / 日志等级。 */
@Composable
internal fun M2mRuntimeMetricsGrid(
    uiState: M2mUiState,
    scope: CoroutineScope,
    onOpenAppMatchProfileSheet: () -> Unit,
    onOpenRuleModeSheet: () -> Unit,
    onOpenLogLevelSheet: () -> Unit,
) {
    val context = LocalContext.current
    val effectiveRuleMode = uiState.activeRuleMode ?: uiState.configuredRuleMode
    val ruleModeText = formatRuleModeLabel(effectiveRuleMode)
    val ruleModeSubValue =
        when {
            uiState.activeRuleMode != null -> "手动覆盖"
            uiState.configuredRuleMode != null -> "跟随配置"
            else -> "点击切换"
        }
    val switchModeText = if (uiState.switchMode == M2mSwitchMode.manual) "手动临时" else "自动规则"
    val accessModeText =
        formatAccessControlLabel(
            uiState.activeAccessControlMode,
            uiState.activeAccessControlPackageCount,
        )
    val m2mLogLevelText = formatM2mLogLevelLabel(uiState.activeLogLevel)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        ) {
            StatusMetricCell(
                label = "分应用匹配",
                value = uiState.activeAppMatchProfileName ?: accessModeText,
                subValue =
                    buildString {
                        append(accessModeText)
                        if (uiState.activeAppMatchProfileBound) {
                            append(" · 绑定")
                        }
                    },
                onClick = onOpenAppMatchProfileSheet,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            StatusMetricCell(
                label = "规则模式",
                value = ruleModeText,
                subValue = ruleModeSubValue,
                onClick = onOpenRuleModeSheet,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        ) {
            StatusMetricCell(
                label = "切换模式",
                value = switchModeText,
                subValue =
                    if (uiState.switchMode == M2mSwitchMode.manual) "点击恢复自动" else "按优先级自动匹配",
                highlight = uiState.switchMode == M2mSwitchMode.manual,
                onClick =
                    if (uiState.switchMode == M2mSwitchMode.manual) {
                        {
                            scope.launch {
                                withContext(Dispatchers.IO) { M2mManager.switchToAutoMode() }
                                if (M2mManager.state.value.isEnabled) {
                                    MfcaM2mService.sync(context)
                                }
                            }
                        }
                    } else {
                        null
                    },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            StatusMetricCell(
                label = "日志等级",
                value = m2mLogLevelText,
                subValue = "点击切换",
                onClick = onOpenLogLevelSheet,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

/** 运行卡片提示横幅组：核心缺失 / 5s 防抖 / 异常一键回滚 / 需重启 / 核心动作错误。 */
@Composable
internal fun M2mRuntimeBanners(
    uiState: M2mUiState,
    coreActionWorking: Boolean,
    coreActionError: String?,
    scope: CoroutineScope,
    onCoreActionWorkingChange: (Boolean) -> Unit,
    onCoreActionErrorChange: (String?) -> Unit,
    onForceRestart: () -> Unit,
) {
    val context = LocalContext.current
    if (uiState.hasVpnConfig && !uiState.coreState.isReady) {
        NoticeBanner(text = stringResource(R.string.vpn_core_unavailable), isError = true)
    }
    uiState.pendingSwitchCandidateName?.let { pendingName ->
        NoticeBanner(text = "网络稳定中（5s 防抖），即将切换至 $pendingName", isError = false)
    }
    val suggestedPort = uiState.suggestedLocalPort
    if (suggestedPort != null && uiState.portConflictReason != null) {
        val prefix =
            if (uiState.runtimeStatus == M2mRuntimeStatus.running) {
                "VPN 已正常运行，但"
            } else {
                ""
            }
        ActionBanner(
            text = "$prefix${uiState.portConflictReason}，建议改用端口 $suggestedPort",
            actionLabel = "改用 $suggestedPort",
            actionEnabled = !uiState.isBusy && !coreActionWorking,
            onAction = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        M2mManager.replaceGlobalLocalPort(uiState.failedProxyPort, suggestedPort)
                    }
                    if (M2mManager.state.value.isEnabled) {
                        onForceRestart()
                    }
                }
            },
        )
    }
    if (uiState.runtimeStatus == M2mRuntimeStatus.error &&
        (uiState.canRollbackActiveConfig || uiState.coreState.hasBackup)
    ) {
        val rollbackConfig = uiState.canRollbackActiveConfig
        val targetCandidate = uiState.runningCandidateName ?: uiState.activeCandidateName
        ActionBanner(
            text =
                if (rollbackConfig) {
                    "启动异常，可一键恢复上次可用配置"
                } else {
                    "启动异常，可一键回滚上一版本核心"
                },
            actionLabel = "恢复上次可用",
            actionEnabled = !uiState.isBusy && !coreActionWorking,
            onAction = {
                onCoreActionWorkingChange(true)
                onCoreActionErrorChange(null)
                scope.launch {
                    val result =
                        withContext(Dispatchers.IO) {
                            if (rollbackConfig && targetCandidate != null) {
                                M2mManager.rollbackCandidateConfig(context, targetCandidate).map { Unit }
                            } else {
                                M2mManager.rollbackCorePlugin(context)
                            }
                        }
                    onCoreActionWorkingChange(false)
                    result
                        .onSuccess {
                            if (M2mManager.state.value.isEnabled) {
                                onForceRestart()
                            }
                        }
                        .onFailure { e ->
                            onCoreActionErrorChange(e.message ?: "回滚失败")
                        }
                }
            },
        )
    }
    if (uiState.needsRestart && uiState.pendingSwitchCandidateName == null) {
        ActionBanner(
            text = uiState.restartReason ?: stringResource(R.string.vpn_runtime_out_of_sync),
            actionLabel = "立即重启",
            actionEnabled = !uiState.isBusy && uiState.activeCandidateName != null,
            onAction = onForceRestart,
        )
    }
    if (coreActionError != null) {
        Text(
            text = coreActionError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun ActionBanner(
    text: String,
    actionLabel: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(enabled = actionEnabled, onClick = onAction) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

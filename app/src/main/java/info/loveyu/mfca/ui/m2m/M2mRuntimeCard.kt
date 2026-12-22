@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.content.Intent
import android.net.VpnService
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun M2mRuntimeCard(
    uiState: M2mUiState,
    coreActionWorking: Boolean,
    coreActionError: String?,
    vpnPermissionLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>,
    onCoreActionWorkingChange: (Boolean) -> Unit,
    onCoreActionErrorChange: (String?) -> Unit,
    onOpenDownloadProxySheet: () -> Unit,
    onOpenGlobalPortSheet: () -> Unit,
    onOpenAppMatchProfileSheet: () -> Unit,
    onBatchDownloadAll: () -> Unit,
    onBatchValidateAll: () -> Unit,
    onBatchTestAll: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showHistorySheet by remember { mutableStateOf(false) }
    var showRuleModeSheet by remember { mutableStateOf(false) }
    var showLogLevelSheet by remember { mutableStateOf(false) }
    val sdf = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    val statusDotColor =
        when (uiState.runtimeStatus) {
            M2mRuntimeStatus.running -> MaterialTheme.colorScheme.primary
            M2mRuntimeStatus.error -> MaterialTheme.colorScheme.error
            M2mRuntimeStatus.preparing,
            M2mRuntimeStatus.starting,
            M2mRuntimeStatus.stopping,
            -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.outline
        }

    fun startOrRestartM2m(forceRestart: Boolean) {
        val isProxyOnly = uiState.activeAccessControlMode == M2mAccessControlMode.proxyOnly
        val prepareIntent = if (isProxyOnly) null else VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            val intent =
                if (forceRestart) {
                    MfcaM2mService.refreshIntent(context, forceRestart = true)
                } else {
                    MfcaM2mService.enableIntent(context)
                }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    ElevatedCard(shape = RoundedCornerShape(16.dp)) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
            // ── 顶部标题 + 状态点 + 总开关 ──
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier.size(10.dp).clip(CircleShape).background(statusDotColor),
                        )
                        val titleText =
                            if (uiState.runtimeStatus == M2mRuntimeStatus.running && uiState.runningCandidateName != null) {
                                uiState.runningCandidateName
                            } else {
                                stringResource(R.string.vpn_runtime_title)
                            }
                        Text(
                            text = titleText,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text =
                            buildString {
                                append(runtimeStatusLabel(uiState.runtimeStatus))
                                if (uiState.currentNetworkSummary.isNotBlank()) {
                                    append(" · ")
                                    append(uiState.currentNetworkSummary)
                                }
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = uiState.isEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            startOrRestartM2m(forceRestart = false)
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) { M2mManager.setEnabled(false) }
                                context.stopService(Intent(context, MfcaM2mService::class.java))
                            }
                        }
                    },
                )
            }

            if (uiState.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // ── 核心状态概览：规则模式 / 切换模式 / 分应用匹配 / m2m 日志等级 ──
            M2mRuntimeMetricsGrid(
                uiState = uiState,
                scope = scope,
                onOpenAppMatchProfileSheet = onOpenAppMatchProfileSheet,
                onOpenRuleModeSheet = { showRuleModeSheet = true },
                onOpenLogLevelSheet = { showLogLevelSheet = true },
            )

            // ── 提示条：核心缺失 / 防抖等待 / 异常回滚 / 不同步 ──
            M2mRuntimeBanners(
                uiState = uiState,
                coreActionWorking = coreActionWorking,
                coreActionError = coreActionError,
                scope = scope,
                onCoreActionWorkingChange = onCoreActionWorkingChange,
                onCoreActionErrorChange = onCoreActionErrorChange,
                onForceRestart = { startOrRestartM2m(forceRestart = true) },
            )

            // ── 最近一次决策/切换原因（可点开历史） ──
            if (!uiState.lastSwitchReason.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().clickable { showHistorySheet = true },
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(
                            text = uiState.lastSwitchReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        uiState.lastSwitchAtMs?.let { ms ->
                            Text(
                                text = "${sdf.format(Date(ms))} · 点击查看切换记录 (${uiState.switchHistory.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            HorizontalDivider()

            // ── 底部操作栏 ──
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    enabled = uiState.isEnabled && uiState.activeCandidateName != null && !uiState.isBusy,
                    onClick = { startOrRestartM2m(forceRestart = true) },
                ) {
                    Text(
                        stringResource(
                            if (uiState.runningCandidateName == null) R.string.vpn_apply_selected
                            else R.string.vpn_restart_selected,
                        ),
                    )
                }

                Box(modifier = Modifier.weight(1f))

                M2mRuntimeOverflowMenu(
                    uiState = uiState,
                    coreActionWorking = coreActionWorking,
                    onCoreActionWorkingChange = onCoreActionWorkingChange,
                    onCoreActionErrorChange = onCoreActionErrorChange,
                    onShowHistorySheet = { showHistorySheet = true },
                    onOpenDownloadProxySheet = onOpenDownloadProxySheet,
                    onOpenGlobalPortSheet = onOpenGlobalPortSheet,
                    onBatchDownloadAll = onBatchDownloadAll,
                    onBatchValidateAll = onBatchValidateAll,
                    onBatchTestAll = onBatchTestAll,
                )
            }
        }
    }

    if (showHistorySheet) {
        SwitchHistoryBottomSheet(
            records = uiState.switchHistory,
            onDismiss = { showHistorySheet = false },
        )
    }

    if (showRuleModeSheet) {
        M2mRuleModeSheet(
            uiState = uiState,
            onDismiss = { showRuleModeSheet = false },
        )
    }

    if (showLogLevelSheet) {
        M2mLogLevelSheet(
            uiState = uiState,
            onDismiss = { showLogLevelSheet = false },
        )
    }
}

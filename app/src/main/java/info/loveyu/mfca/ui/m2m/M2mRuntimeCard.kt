@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.net.VpnService
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.m2m.ui.GeoManageActivity
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import info.loveyu.mfca.m2m.ui.M2mLogActivity
import info.loveyu.mfca.m2m.ui.M2mProvidersActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    onBatchDownloadAll: () -> Unit,
    onBatchValidateAll: () -> Unit,
    onBatchTestAll: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showHistorySheet by remember { mutableStateOf(false) }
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
                        text = buildString {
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
                            val prepareIntent = VpnService.prepare(context)
                            if (prepareIntent != null) {
                                vpnPermissionLauncher.launch(prepareIntent)
                            } else {
                                ContextCompat.startForegroundService(
                                    context,
                                    MfcaM2mService.enableIntent(context),
                                )
                            }
                        } else {
                            M2mManager.setEnabled(false)
                            context.startService(MfcaM2mService.disableIntent(context))
                        }
                    },
                )
            }

            if (uiState.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // ── 切换模式指示条 ──
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilterChip(
                    selected = uiState.switchMode == M2mSwitchMode.auto,
                    onClick = {
                        if (uiState.switchMode == M2mSwitchMode.manual) {
                            M2mManager.switchToAutoMode()
                            if (uiState.isEnabled) {
                                MfcaM2mService.sync(context)
                            }
                        }
                    },
                    label = { Text("自动规则", style = MaterialTheme.typography.labelMedium) },
                )
                FilterChip(
                    selected = uiState.switchMode == M2mSwitchMode.manual,
                    onClick = { /* 需在命中候选中点击「临时使用」进入手动模式 */ },
                    enabled = uiState.switchMode == M2mSwitchMode.manual,
                    label = {
                        Text(
                            text =
                                if (uiState.switchMode == M2mSwitchMode.manual) {
                                    "当前网络临时: ${uiState.manualCandidateName ?: "-"}"
                                } else {
                                    "手动（切网恢复）"
                                },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                )
            }

            // ── 提示条：核心缺失 / 防抖等待 / 不同步 ──
            if (uiState.hasVpnConfig && !uiState.coreState.isReady) {
                NoticeBanner(
                    text = stringResource(R.string.vpn_core_unavailable),
                    isError = true,
                )
            }
            uiState.pendingSwitchCandidateName?.let { pendingName ->
                NoticeBanner(
                    text = "网络稳定中（5s 防抖），即将切换至 $pendingName",
                    isError = false,
                )
            }
            if (uiState.needsRestart && uiState.pendingSwitchCandidateName == null) {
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
                            text = uiState.restartReason ?: stringResource(R.string.vpn_runtime_out_of_sync),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        androidx.compose.material3.TextButton(
                            enabled = !uiState.isBusy && uiState.activeCandidateName != null,
                            onClick = {
                                ContextCompat.startForegroundService(
                                    context,
                                    MfcaM2mService.refreshIntent(context, forceRestart = true),
                                )
                            },
                        ) {
                            Text(
                                text = "立即重启",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            if (coreActionError != null) {
                Text(
                    text = coreActionError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // ── 最近一次决策/切换原因（可点开历史） ──
            if (!uiState.lastSwitchReason.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().clickable { showHistorySheet = true },
                ) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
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
                    onClick = {
                        ContextCompat.startForegroundService(
                            context,
                            MfcaM2mService.refreshIntent(context, forceRestart = true),
                        )
                    },
                ) {
                    Text(
                        stringResource(
                            if (uiState.runningCandidateName == null) R.string.vpn_apply_selected
                            else R.string.vpn_restart_selected,
                        ),
                    )
                }

                Box(modifier = Modifier.weight(1f))

                var showOverflowMenu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { showOverflowMenu = true }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.more_options),
                        )
                    }
                    DropdownMenu(
                        expanded = showOverflowMenu,
                        onDismissRequest = { showOverflowMenu = false },
                    ) {
                        if (uiState.hasVpnConfig && uiState.m2mCoreUrl.isNotBlank()) {
                            DropdownMenuItem(
                                text = {
                                    if (coreActionWorking) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Text(
                                            stringResource(
                                                if (uiState.coreState.isReady) R.string.vpn_core_redownload
                                                else R.string.vpn_core_download,
                                            ),
                                        )
                                    }
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onCoreActionWorkingChange(true)
                                    onCoreActionErrorChange(null)
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            M2mManager.downloadCorePlugin(context)
                                        }
                                        result.onFailure { e ->
                                            onCoreActionErrorChange(e.message ?: e.toString())
                                        }
                                        M2mManager.refresh()
                                        onCoreActionWorkingChange(false)
                                    }
                                },
                                enabled = !coreActionWorking && !uiState.isBusy,
                            )
                        }
                        if (uiState.hasVpnConfig && uiState.coreState.isReady) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.vpn_core_delete)) },
                                onClick = {
                                    showOverflowMenu = false
                                    onCoreActionWorkingChange(true)
                                    onCoreActionErrorChange(null)
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            M2mManager.deleteCorePlugin(context)
                                        }
                                        result.onFailure { e ->
                                            onCoreActionErrorChange(e.message ?: e.toString())
                                        }
                                        M2mManager.refresh()
                                        onCoreActionWorkingChange(false)
                                    }
                                },
                                enabled = !coreActionWorking && !uiState.isBusy,
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("切换记录") },
                            onClick = {
                                showOverflowMenu = false
                                showHistorySheet = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.vpn_view_log)) },
                            onClick = {
                                showOverflowMenu = false
                                context.startActivity(M2mLogActivity.intent(context))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.geo_manage_menu)) },
                            onClick = {
                                showOverflowMenu = false
                                context.startActivity(
                                    android.content.Intent(context, GeoManageActivity::class.java),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.providers_manage_menu)) },
                            onClick = {
                                showOverflowMenu = false
                                context.startActivity(
                                    android.content.Intent(context, M2mProvidersActivity::class.java),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.vpn_download_proxy)) },
                            onClick = {
                                showOverflowMenu = false
                                onOpenDownloadProxySheet()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("全局本地端口") },
                            onClick = {
                                showOverflowMenu = false
                                onOpenGlobalPortSheet()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("批量下载全部配置") },
                            onClick = {
                                showOverflowMenu = false
                                onBatchDownloadAll()
                            },
                            enabled = uiState.hasVpnConfig && !uiState.isBusy,
                        )
                        DropdownMenuItem(
                            text = { Text("批量校验全部配置") },
                            onClick = {
                                showOverflowMenu = false
                                onBatchValidateAll()
                            },
                            enabled = uiState.hasVpnConfig,
                        )
                        DropdownMenuItem(
                            text = { Text("批量测试全部 URL") },
                            onClick = {
                                showOverflowMenu = false
                                onBatchTestAll()
                            },
                            enabled = uiState.hasVpnConfig,
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.vpn_global_exclude_packages)) },
                            onClick = {
                                showOverflowMenu = false
                                context.startActivity(
                                    M2mAppSelectActivity.globalExcludeIntent(context),
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    if (showHistorySheet) {
        SwitchHistoryBottomSheet(
            records = uiState.switchHistory,
            onDismiss = { showHistorySheet = false },
        )
    }
}

@Composable
private fun NoticeBanner(text: String, isError: Boolean) {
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

@Composable
private fun SwitchHistoryBottomSheet(
    records: List<M2mSwitchRecord>,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val formatTime: (Long) -> String = remember(formatter) {
        { ts: Long -> synchronized(formatter) { formatter.format(Date(ts)) } }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "最近切换记录", style = MaterialTheme.typography.titleMedium)
            if (records.isEmpty()) {
                Text(
                    text = "暂无切换记录",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(
                        items = records,
                        key = { "${it.timestampMs}_${it.fromCandidate}_${it.toCandidate}_${it.mode.name}" },
                    ) { item ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "${item.fromCandidate ?: "无"} → ${item.toCandidate ?: "无"}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = if (item.mode == M2mSwitchMode.manual) "手动" else "自动",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.mode == M2mSwitchMode.manual) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                    )
                                }
                                Text(
                                    text = item.reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "${formatTime(item.timestampMs)} · ${item.networkSummary}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import info.loveyu.mfca.m2m.ui.M2mCandidateSettingsActivity
import info.loveyu.mfca.m2m.ui.M2mYamlViewerActivity
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 候选卡片底部操作栏（手动临时切换、详情入口与溢出菜单）。 */
@Composable
internal fun M2mCandidateCardActionRow(
    candidate: M2mCandidateState,
    uiState: M2mUiState,
    isRunning: Boolean,
    isManualSelected: Boolean,
    canManualSelect: Boolean,
    isWorking: Boolean,
    onDownloadConfig: () -> Unit,
    onDeleteConfig: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cacheState = candidate.configCacheState

    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val btnPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            val buttonText =
                when {
                    !candidate.config.enabled -> "已禁用"
                    !candidate.networkMatched -> "环境不符"
                    !cacheState.isCached -> "需先下载"
                    isManualSelected -> "当前临时使用"
                    isRunning -> "固定当前网络"
                    else -> "临时使用"
                }
            val onSelectManual: () -> Unit = {
                val candidateName = candidate.config.name
                val m2mEnabled = uiState.isEnabled
                val appCtx = context.applicationContext
                scope.launch {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        val result = withContext(Dispatchers.IO) { M2mManager.selectManualCandidate(candidateName) }
                        if (result.isSuccess && m2mEnabled) {
                            ContextCompat.startForegroundService(
                                appCtx,
                                MfcaM2mService.refreshIntent(appCtx, forceRestart = true),
                            )
                        }
                    }
                }
            }
            if (isRunning && !isManualSelected) {
                Button(enabled = canManualSelect, contentPadding = btnPadding, onClick = onSelectManual) {
                    Text(buttonText, style = MaterialTheme.typography.labelMedium)
                }
            } else {
                FilledTonalButton(
                    enabled = canManualSelect && !isManualSelected,
                    contentPadding = btnPadding,
                    onClick = onSelectManual,
                ) {
                    Text(buttonText, style = MaterialTheme.typography.labelMedium)
                }
            }
            TextButton(
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                onClick = {
                    context.startActivity(M2mCandidateSettingsActivity.intent(context, candidate.config.name))
                },
            ) {
                Text("详情/规则", style = MaterialTheme.typography.labelMedium)
            }
        }

        var showMenu by remember { mutableStateOf(false) }
        Box {
            IconButton(onClick = { showMenu = true }, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = stringResource(R.string.vpn_settings),
                    modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                DropdownMenuItem(
                    text = {
                        if (isWorking) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(
                                stringResource(
                                    if (cacheState.isCached) R.string.vpn_config_redownload
                                    else R.string.vpn_config_download,
                                ),
                            )
                        }
                    },
                    onClick = {
                        showMenu = false
                        if (!isWorking) onDownloadConfig()
                    },
                    enabled = !isWorking && !uiState.isBusy,
                )
                if (cacheState.canRollback) {
                    DropdownMenuItem(
                        text = { Text("恢复上次可用配置") },
                        onClick = {
                            showMenu = false
                            val candidateName = candidate.config.name
                            val shouldRestart = uiState.isEnabled && (isRunning || uiState.activeCandidateName == candidateName)
                            val appCtx = context.applicationContext
                            scope.launch {
                                withContext(kotlinx.coroutines.NonCancellable) {
                                    val res =
                                        withContext(Dispatchers.IO) {
                                            M2mManager.rollbackCandidateConfig(appCtx, candidateName)
                                        }
                                    res.onFailure { e ->
                                        LogManager.logWarn("VPN", "Manual config rollback failed for $candidateName: ${e.message}")
                                    }
                                    if (res.getOrDefault(false) && shouldRestart) {
                                        ContextCompat.startForegroundService(
                                            appCtx,
                                            MfcaM2mService.refreshIntent(appCtx, forceRestart = true),
                                        )
                                    }
                                }
                            }
                        },
                        enabled = !isWorking && !uiState.isBusy,
                    )
                }
                if (cacheState.isCached) {
                    DropdownMenuItem(
                        text = { Text("查看 YAML") },
                        onClick = {
                            showMenu = false
                            context.startActivity(M2mYamlViewerActivity.intent(context, candidate.config.name))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.vpn_config_delete)) },
                        onClick = {
                            showMenu = false
                            onDeleteConfig()
                        },
                        enabled = !isWorking && !uiState.isBusy,
                    )
                }
                val targetProfileName = candidate.effectiveAppMatchProfileName
                val targetProfileEditable =
                    targetProfileName != null &&
                        uiState.appMatchProfiles.firstOrNull { it.name == targetProfileName }?.isEditable == true
                DropdownMenuItem(
                    text = {
                        Text(
                            if (targetProfileName != null) {
                                if (targetProfileEditable) {
                                    "${stringResource(R.string.vpn_edit_apps)} ($targetProfileName)"
                                } else {
                                    "${stringResource(R.string.vpn_edit_apps)} ($targetProfileName·内置)"
                                }
                            } else {
                                stringResource(R.string.vpn_edit_apps)
                            },
                        )
                    },
                    enabled = targetProfileEditable,
                    onClick = {
                        showMenu = false
                        if (targetProfileEditable) {
                            context.startActivity(M2mAppSelectActivity.profileIntent(context, targetProfileName))
                        }
                    },
                )
                DropdownMenuItem(
                    text = { Text("详情与高级设置") },
                    onClick = {
                        showMenu = false
                        context.startActivity(M2mCandidateSettingsActivity.intent(context, candidate.config.name))
                    },
                )
            }
        }
    }
}

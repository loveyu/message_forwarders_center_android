@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.service.MfcaM2mService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun M2mScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val uiState by M2mManager.state.collectAsState()
    val trafficStats by M2mManager.trafficStats.collectAsState()
    val scope = rememberCoroutineScope()
    var workingConfigCandidateName by remember { mutableStateOf<String?>(null) }
    var coreActionWorking by remember { mutableStateOf(false) }
    var coreActionError by remember { mutableStateOf<String?>(null) }
    var configActionError by remember { mutableStateOf<String?>(null) }
    var configActionErrorCandidateName by remember { mutableStateOf<String?>(null) }
    var showDownloadProxySheet by remember { mutableStateOf(false) }
    var downloadProxyText by remember { mutableStateOf(uiState.downloadProxy) }
    var showGlobalPortSheet by remember { mutableStateOf(false) }
    var globalPortText by remember { mutableStateOf(M2mManager.getGlobalLocalPort()?.toString() ?: "") }
    var globalPortError by remember { mutableStateOf(false) }
    var showHiddenSheet by remember { mutableStateOf(false) }
    var batchSheetTitle by remember { mutableStateOf<String?>(null) }
    var batchWorking by remember { mutableStateOf(false) }
    var batchResults by remember { mutableStateOf<List<M2mManager.M2mBatchResult>>(emptyList()) }

    val vpnPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                ContextCompat.startForegroundService(
                    context,
                    MfcaM2mService.enableIntent(context),
                )
            } else {
                M2mManager.updateRuntimeStatus(
                    M2mRuntimeStatus.error,
                    context.getString(R.string.vpn_permission_denied),
                )
            }
        }

    // 仅展示当前环境命中且启用的候选；不适用于当前环境的配置收进只读弹窗查看
    val visibleCandidates =
        remember(uiState.candidates) {
            uiState.candidates.filter { it.config.enabled && it.networkMatched }
        }
    val hiddenCandidates =
        remember(uiState.candidates) {
            uiState.candidates.filter { !it.config.enabled || !it.networkMatched }
        }

    fun handleDownloadConfig(candidateName: String) {
        workingConfigCandidateName = candidateName
        configActionError = null
        configActionErrorCandidateName = null
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    M2mManager.downloadConfig(context, candidateName)
                }
            result.onFailure { e ->
                configActionError = e.message ?: e.toString()
                configActionErrorCandidateName = candidateName
            }
            M2mManager.refresh()
            workingConfigCandidateName = null
        }
    }

    fun handleDeleteConfig(candidateName: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                M2mManager.deleteConfigCache(context, candidateName)
            }
            M2mManager.refresh()
        }
    }

    LazyColumn(
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        item {
            M2mRuntimeCard(
                uiState = uiState,
                coreActionWorking = coreActionWorking,
                coreActionError = coreActionError,
                vpnPermissionLauncher = vpnPermissionLauncher,
                onCoreActionWorkingChange = { coreActionWorking = it },
                onCoreActionErrorChange = { coreActionError = it },
                onOpenDownloadProxySheet = {
                    downloadProxyText = uiState.downloadProxy
                    showDownloadProxySheet = true
                },
                onOpenGlobalPortSheet = {
                    globalPortText = M2mManager.getGlobalLocalPort()?.toString() ?: ""
                    globalPortError = false
                    showGlobalPortSheet = true
                },
                onBatchDownloadAll = {
                    batchSheetTitle = "批量下载全部配置"
                    batchWorking = true
                    batchResults = emptyList()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { M2mManager.downloadAllConfigs(context) }
                        batchResults = res
                        batchWorking = false
                    }
                },
                onBatchValidateAll = {
                    batchSheetTitle = "批量校验全部配置"
                    batchWorking = true
                    batchResults = emptyList()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { M2mManager.validateAllCachedConfigs(context) }
                        batchResults = res
                        batchWorking = false
                    }
                },
                onBatchTestAll = {
                    batchSheetTitle = "批量测试全部 URL"
                    batchWorking = true
                    batchResults = emptyList()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { M2mManager.testAllConfigUrls(context) }
                        batchResults = res
                        batchWorking = false
                    }
                },
            )
        }

        if (uiState.runtimeStatus == M2mRuntimeStatus.running) {
            item {
                M2mTrafficCard(trafficStats = trafficStats)
            }
        }

        if (visibleCandidates.isNotEmpty()) {
            item(key = "header_matched") {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "当前环境可用",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            text = "${visibleCandidates.size} 项",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }
            items(visibleCandidates, key = { it.config.name }) { candidate ->
                M2mCandidateCard(
                    candidate = candidate,
                    uiState = uiState,
                    isWorking = workingConfigCandidateName == candidate.config.name,
                    actionError =
                        if (configActionErrorCandidateName == candidate.config.name) {
                            configActionError
                        } else {
                            null
                        },
                    onDownloadConfig = { handleDownloadConfig(candidate.config.name) },
                    onDeleteConfig = { handleDeleteConfig(candidate.config.name) },
                )
            }
        } else if (uiState.hasVpnConfig) {
            item(key = "empty_matched") {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "当前网络环境没有匹配的配置",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
            }
        }

        if (hiddenCandidates.isNotEmpty()) {
            item(key = "hidden_hint") {
                androidx.compose.material3.TextButton(
                    onClick = { showHiddenSheet = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "查看已隐藏的 ${hiddenCandidates.size} 项（不适用当前环境）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (showDownloadProxySheet) {
        DownloadProxySheet(
            proxyText = downloadProxyText,
            onProxyTextChange = { downloadProxyText = it },
            onDismiss = { showDownloadProxySheet = false },
            onSave = {
                M2mManager.setDownloadProxyOverride(
                    downloadProxyText.trim().takeIf { it.isNotBlank() },
                )
                showDownloadProxySheet = false
            },
        )
    }

    if (showGlobalPortSheet) {
        GlobalPortSheet(
            portText = globalPortText,
            portError = globalPortError,
            onPortTextChange = {
                globalPortText = it
                globalPortError = false
            },
            onDismiss = { showGlobalPortSheet = false },
            onSave = {
                val port =
                    if (globalPortText.isBlank()) {
                        null
                    } else {
                        val parsed = globalPortText.trim().toIntOrNull()
                        if (parsed == null || parsed < 1024 || parsed > 65535) {
                            globalPortError = true
                            return@GlobalPortSheet
                        }
                        parsed
                    }
                M2mManager.setGlobalLocalPort(port)
                showGlobalPortSheet = false
            },
        )
    }

    if (showHiddenSheet) {
        HiddenCandidatesSheet(
            candidates = hiddenCandidates,
            onDismiss = { showHiddenSheet = false },
        )
    }

    batchSheetTitle?.let { title ->
        BatchResultSheet(
            title = title,
            isWorking = batchWorking,
            results = batchResults,
            onDismiss = {
                if (!batchWorking) batchSheetTitle = null
            },
        )
    }
}

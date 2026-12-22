@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import info.loveyu.mfca.m2m.ui.M2mRuntimeDetailActivity
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun M2mScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val uiState by M2mManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var workingConfigCandidateName by remember { mutableStateOf<String?>(null) }
    var coreActionWorking by remember { mutableStateOf(false) }
    var coreActionError by remember { mutableStateOf<String?>(null) }
    var configActionError by remember { mutableStateOf<String?>(null) }
    var configActionErrorCandidateName by remember { mutableStateOf<String?>(null) }
    var showDownloadProxySheet by remember { mutableStateOf(false) }
    var downloadProxyText by remember { mutableStateOf(uiState.downloadProxy) }
    var showGlobalPortSheet by remember { mutableStateOf(false) }
    var globalPortText by remember { mutableStateOf("") }
    var globalPortError by remember { mutableStateOf(false) }
    var showCandidatesSheet by remember { mutableStateOf(false) }
    var showAppMatchProfileSheet by remember { mutableStateOf(false) }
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
                    val res = M2mManager.downloadConfig(context, candidateName)
                    M2mManager.refresh()
                    res
                }
            result.onFailure { e ->
                configActionError = e.message ?: e.toString()
                configActionErrorCandidateName = candidateName
            }
            workingConfigCandidateName = null
        }
    }

    fun handleDeleteConfig(candidateName: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                M2mManager.deleteConfigCache(context, candidateName)
                M2mManager.refresh()
            }
        }
    }

    fun runBatchAction(title: String, block: () -> List<M2mManager.M2mBatchResult>) {
        batchSheetTitle = title
        batchWorking = true
        batchResults = emptyList()
        scope.launch {
            batchResults = withContext(Dispatchers.IO) { block() }
            batchWorking = false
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
                    globalPortText = M2mManager.getGlobalLocalPorts().joinToString(", ")
                    globalPortError = false
                    showGlobalPortSheet = true
                },
                onOpenAppMatchProfileSheet = { showAppMatchProfileSheet = true },
                onBatchDownloadAll = { runBatchAction("批量下载全部配置") { M2mManager.downloadAllConfigs(context) } },
                onBatchValidateAll = { runBatchAction("批量校验全部配置") { M2mManager.validateAllCachedConfigs(context) } },
                onBatchTestAll = { runBatchAction("批量测试全部 URL") { M2mManager.testAllConfigUrls(context) } },
            )
        }

        if (uiState.hasVpnConfig) {
            item(key = "candidate_switch_entry") {
                val activeName = uiState.runningCandidateName ?: uiState.activeCandidateName ?: "未选择"
                val subtitle =
                    buildString {
                        append("当前：$activeName · 可用 ${visibleCandidates.size} 项")
                        if (hiddenCandidates.isNotEmpty()) append(" · 已隐藏 ${hiddenCandidates.size} 项")
                    }
                M2mNavigationEntryCard(
                    title = "配置切换",
                    subtitle = subtitle,
                    contentDescription = "打开配置切换",
                    onClick = { showCandidatesSheet = true },
                )
            }
        }

        if (uiState.runtimeStatus == M2mRuntimeStatus.running) {
            item(key = "runtime_proxies_entry") {
                M2mNavigationEntryCard(
                    title = "代理与连接",
                    subtitle = "策略组 · Provider 节点 · 活跃连接与测速",
                    contentDescription = "打开代理与连接",
                    onClick = { context.startActivity(Intent(context, M2mRuntimeDetailActivity::class.java)) },
                )
            }

            item(key = "traffic_card") {
                M2mTrafficCard()
            }
        }
    }

    if (showDownloadProxySheet) {
        DownloadProxySheet(
            proxyText = downloadProxyText,
            onProxyTextChange = { downloadProxyText = it },
            onDismiss = { showDownloadProxySheet = false },
            onSave = {
                val proxy = downloadProxyText.trim().takeIf { it.isNotBlank() }
                showDownloadProxySheet = false
                scope.launch(Dispatchers.IO) { M2mManager.setDownloadProxyOverride(proxy) }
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
                val parsedPorts = M2mPortDiagnostics.parsePortListInput(globalPortText)
                if (parsedPorts == null) {
                    globalPortError = true
                    return@GlobalPortSheet
                }
                showGlobalPortSheet = false
                scope.launch(Dispatchers.IO) { M2mManager.setGlobalLocalPorts(parsedPorts) }
            },
        )
    }

    if (showAppMatchProfileSheet) {
        AppMatchProfileSheet(
            uiState = uiState,
            onDismiss = { showAppMatchProfileSheet = false },
        )
    }

    if (showCandidatesSheet) {
        CandidatesSwitchSheet(
            uiState = uiState,
            visibleCandidates = visibleCandidates,
            hiddenCount = hiddenCandidates.size,
            workingCandidateName = workingConfigCandidateName,
            configActionError = configActionError,
            configActionErrorCandidateName = configActionErrorCandidateName,
            onDownloadConfig = ::handleDownloadConfig,
            onDeleteConfig = ::handleDeleteConfig,
            onOpenHidden = { showHiddenSheet = true },
            onDismiss = { showCandidatesSheet = false },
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

@Composable
private fun M2mNavigationEntryCard(
    title: String,
    subtitle: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CandidatesSwitchSheet(
    uiState: M2mUiState,
    visibleCandidates: List<M2mCandidateState>,
    hiddenCount: Int,
    workingCandidateName: String?,
    configActionError: String?,
    configActionErrorCandidateName: String?,
    onDownloadConfig: (String) -> Unit,
    onDeleteConfig: (String) -> Unit,
    onOpenHidden: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = "配置切换", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text =
                            if (uiState.switchMode == M2mSwitchMode.manual) {
                                "当前手动临时使用：${uiState.manualCandidateName ?: "-"}"
                            } else {
                                "当前自动规则 · 环境可用 ${visibleCandidates.size} 项"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (uiState.switchMode == M2mSwitchMode.manual) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { M2mManager.switchToAutoMode() }
                                if (uiState.isEnabled) {
                                    MfcaM2mService.sync(context)
                                }
                            }
                        },
                    ) {
                        Text("恢复自动")
                    }
                }
            }

            if (visibleCandidates.isNotEmpty()) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(visibleCandidates, key = { it.config.name }) { candidate ->
                        M2mCandidateCard(
                            candidate = candidate,
                            uiState = uiState,
                            isWorking = workingCandidateName == candidate.config.name,
                            actionError =
                                if (configActionErrorCandidateName == candidate.config.name) {
                                    configActionError
                                } else {
                                    null
                                },
                            onDownloadConfig = { onDownloadConfig(candidate.config.name) },
                            onDeleteConfig = { onDeleteConfig(candidate.config.name) },
                        )
                    }
                    if (hiddenCount > 0) {
                        item(key = "hidden_hint_in_sheet") {
                            TextButton(
                                onClick = onOpenHidden,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "查看已隐藏的 $hiddenCount 项（不适用当前环境）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text =
                            if (uiState.hasVpnConfig) {
                                "当前网络环境没有匹配的配置"
                            } else {
                                "尚未配置 m2m 候选"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
                if (hiddenCount > 0) {
                    TextButton(
                        onClick = onOpenHidden,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "查看已隐藏的 $hiddenCount 项（不适用当前环境）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

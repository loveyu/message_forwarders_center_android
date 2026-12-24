@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun M2mLogLevelSheet(
    uiState: M2mUiState,
    onDismiss: () -> Unit,
) {
    val focusCandidateName = uiState.runningCandidateName ?: uiState.activeCandidateName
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
            Text(text = "m2m 日志等级设置", style = MaterialTheme.typography.titleMedium)

            Text(
                text =
                    if (focusCandidateName != null) {
                        "当前候选：$focusCandidateName（修改后重启 m2m 生效）"
                    } else {
                        "暂无可用候选"
                    },
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = uiState.activeLogLevel == null,
                    enabled = focusCandidateName != null,
                    onClick = {
                        if (focusCandidateName != null) {
                            scope.launch(Dispatchers.IO) {
                                M2mManager.setOverrideLogLevel(focusCandidateName, null)
                            }
                        }
                    },
                    label = { Text("跟随配置") },
                )
                M2mLogLevel.entries.forEach { level ->
                    FilterChip(
                        selected = uiState.activeLogLevel == level,
                        enabled = focusCandidateName != null,
                        onClick = {
                            if (focusCandidateName != null) {
                                scope.launch(Dispatchers.IO) {
                                    M2mManager.setOverrideLogLevel(focusCandidateName, level)
                                }
                            }
                        },
                        label = { Text(level.name) },
                    )
                }
            }
        }
    }
}

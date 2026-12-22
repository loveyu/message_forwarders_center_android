@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.util.M2mPortConflictDiagnosis
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 全局本地代理端口设置弹窗：实时探测本机临时端口区间与端口占用状态，并自动推荐空闲安全端口。
 */
@Composable
internal fun GlobalPortSheet(
    portText: String,
    portError: Boolean,
    onPortTextChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val parsedPort = portText.trim().toIntOrNull()
    var diagnosis by remember { mutableStateOf<M2mPortConflictDiagnosis?>(null) }

    LaunchedEffect(parsedPort, portError) {
        if (portError || parsedPort == null || parsedPort !in 1024..65535) {
            diagnosis = null
            return@LaunchedEffect
        }
        diagnosis =
            withContext(Dispatchers.IO) {
                val range = M2mPortDiagnostics.readEphemeralPortRange()
                val currentRunningPort = M2mManager.getLocalProxyPort()
                val inEphemeral = M2mPortDiagnostics.isInEphemeralRange(parsedPort, range)
                val busyByOther =
                    parsedPort != currentRunningPort && !M2mPortDiagnostics.isPortBindable(parsedPort)
                if (inEphemeral || busyByOther) {
                    M2mPortDiagnostics.diagnosePortConflict(port = parsedPort, ephemeralRange = range)
                } else {
                    null
                }
            }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.padding(horizontal = 24.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "全局本地代理端口",
                style = MaterialTheme.typography.titleMedium,
            )
            val activeDiagnosis = diagnosis
            OutlinedTextField(
                value = portText,
                onValueChange = onPortTextChange,
                label = { Text(stringResource(R.string.vpn_port_override)) },
                placeholder = { Text(stringResource(R.string.vpn_port_hint)) },
                isError = portError,
                supportingText =
                    when {
                        portError -> {
                            {
                                Text(
                                    stringResource(R.string.vpn_port_invalid),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        activeDiagnosis != null -> {
                            {
                                Text(
                                    buildString {
                                        append(activeDiagnosis.reason)
                                        activeDiagnosis.suggestedPort?.let { append("，建议改用 $it") }
                                    },
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        else -> {
                            { Text("留空使用默认端口 17890（推荐 1024–32767，重启 m2m 后应用）") }
                        }
                    },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                activeDiagnosis?.suggestedPort?.let { suggested ->
                    TextButton(onClick = { onPortTextChange(suggested.toString()) }) {
                        Text("填入建议端口 $suggested")
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.vpn_cancel))
                }
                Button(onClick = onSave) {
                    Text(stringResource(R.string.vpn_save))
                }
            }
        }
    }
}

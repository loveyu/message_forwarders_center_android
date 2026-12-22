@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.util.M2mPortConflictDiagnosis
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 对外固定代理端口设置弹窗：支持逗号/空格分隔多个固定端口；VPN 隧道使用独立随机安全口，与对外端口故障隔离。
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
    val parsedPorts = remember(portText) { M2mPortDiagnostics.parsePortListInput(portText) }
    var diagnosis by remember { mutableStateOf<M2mPortConflictDiagnosis?>(null) }

    LaunchedEffect(parsedPorts, portError) {
        if (portError || parsedPorts.isNullOrEmpty()) {
            diagnosis = null
            return@LaunchedEffect
        }
        diagnosis =
            withContext(Dispatchers.IO) {
                val range = M2mPortDiagnostics.readEphemeralPortRange()
                val activeRunningPorts = M2mManager.getActiveExternalProxyPorts().toSet()
                val vpnInternalPort = M2mManager.getActiveVpnInternalPort()
                val problematic =
                    parsedPorts.firstOrNull { port ->
                        val inEphemeral = M2mPortDiagnostics.isInEphemeralRange(port, range)
                        val busyByOther =
                            port !in activeRunningPorts && port != vpnInternalPort && !M2mPortDiagnostics.isPortBindable(port)
                        inEphemeral || busyByOther
                    }
                problematic?.let { badPort ->
                    M2mPortDiagnostics.diagnosePortConflict(
                        port = badPort,
                        excludeSuggestedPorts = (parsedPorts + vpnInternalPort).toSet(),
                        ephemeralRange = range,
                    )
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
                text = "对外固定代理端口（支持多端口）",
                style = MaterialTheme.typography.titleMedium,
            )
            val activeDiagnosis = diagnosis
            OutlinedTextField(
                value = portText,
                onValueChange = onPortTextChange,
                label = { Text("对外端口（逗号或空格分隔）") },
                placeholder = { Text("17890 或 17890, 27890") },
                isError = portError,
                supportingText =
                    when {
                        portError -> {
                            {
                                Text(
                                    "端口格式无效，请填写 1024–65535，多端口用逗号或空格分隔",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        activeDiagnosis != null -> {
                            {
                                Text(
                                    buildString {
                                        append(activeDiagnosis.reason)
                                        activeDiagnosis.suggestedPort?.let { append("，建议将 ${activeDiagnosis.port} 改为 $it") }
                                    },
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        else -> {
                            { Text("留空默认 17890；VPN 隧道走独立随机口，对外多端口互不影响（推荐 1024–32767）") }
                        }
                    },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                activeDiagnosis?.suggestedPort?.let { suggested ->
                    TextButton(
                        onClick = {
                            val current = parsedPorts.orEmpty()
                            val replaced =
                                current
                                    .map { if (it == activeDiagnosis.port) suggested else it }
                                    .distinct()
                                    .joinToString(", ")
                            onPortTextChange(replaced.ifBlank { suggested.toString() })
                        },
                    ) {
                        Text("替换为 $suggested")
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

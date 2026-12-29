@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.syncthing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingOptionsConfig

/** 全屏 Syncthing 核心全局选项编辑界面（本机名称、发现/中继/NAT、限速与监听地址）。 */
@Composable
internal fun SyncthingOptionsDialog(
    initial: SyncthingOptionsConfig,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (SyncthingOptionsConfig) -> Unit,
) {
    var localDeviceName by remember(initial) { mutableStateOf(initial.localDeviceName) }
    var globalAnnounce by remember(initial) { mutableStateOf(initial.globalAnnounceEnabled) }
    var localAnnounce by remember(initial) { mutableStateOf(initial.localAnnounceEnabled) }
    var relays by remember(initial) { mutableStateOf(initial.relaysEnabled) }
    var nat by remember(initial) { mutableStateOf(initial.natEnabled) }
    var limitLan by remember(initial) { mutableStateOf(initial.limitBandwidthInLan) }
    var maxSendText by remember(initial) { mutableStateOf(initial.maxSendKbps.toString()) }
    var maxRecvText by remember(initial) { mutableStateOf(initial.maxRecvKbps.toString()) }
    var listenText by remember(initial) { mutableStateOf(initial.listenAddresses.joinToString(", ")) }
    var discoveryText by remember(initial) { mutableStateOf(initial.globalAnnounceServers.joinToString(", ")) }
    var reconnectText by remember(initial) { mutableStateOf(initial.reconnectionIntervalS.toString()) }
    var keepTempText by remember(initial) { mutableStateOf(initial.keepTemporariesH.toString()) }

    fun submit() {
        onSave(
            initial.copy(
                localDeviceName = localDeviceName.trim(),
                globalAnnounceEnabled = globalAnnounce,
                localAnnounceEnabled = localAnnounce,
                relaysEnabled = relays,
                natEnabled = nat,
                limitBandwidthInLan = limitLan,
                maxSendKbps = maxSendText.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxRecvKbps = maxRecvText.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                listenAddresses = SyncthingFormatHelper.parseCsvList(listenText, listOf("default")),
                globalAnnounceServers = SyncthingFormatHelper.parseCsvList(discoveryText, listOf("default")),
                reconnectionIntervalS = reconnectText.toIntOrNull()?.coerceAtLeast(5) ?: 60,
                keepTemporariesH = keepTempText.toIntOrNull()?.coerceAtLeast(0) ?: 24,
            ),
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Syncthing 核心选项") },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "关闭") } },
                    actions = { TextButton(enabled = !busy, onClick = ::submit) { Text("保存") } },
                )
            },
        ) { innerPadding ->
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .padding(innerPadding)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = localDeviceName,
                    onValueChange = { localDeviceName = it },
                    label = { Text("本机设备名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                EditorSwitchRow("全球发现（Global Discovery）", globalAnnounce) { globalAnnounce = it }
                EditorSwitchRow("本地发现（Local Discovery）", localAnnounce) { localAnnounce = it }
                EditorSwitchRow("启用中继服务器（Relays）", relays) { relays = it }
                EditorSwitchRow("启用 NAT 穿透（UPnP/NAT-PMP）", nat) { nat = it }
                EditorSwitchRow("对局域网流量同样限速", limitLan) { limitLan = it }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = maxSendText,
                        onValueChange = { maxSendText = it.filter(Char::isDigit) },
                        label = { Text("上传限速(KB/s)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = maxRecvText,
                        onValueChange = { maxRecvText = it.filter(Char::isDigit) },
                        label = { Text("下载限速(KB/s)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = listenText,
                    onValueChange = { listenText = it },
                    label = { Text("协议监听地址（逗号分隔）") },
                    singleLine = false,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = discoveryText,
                    onValueChange = { discoveryText = it },
                    label = { Text("全球发现服务器（逗号分隔）") },
                    singleLine = false,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = reconnectText,
                        onValueChange = { reconnectText = it.filter(Char::isDigit) },
                        label = { Text("重连间隔(秒)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = keepTempText,
                        onValueChange = { keepTempText = it.filter(Char::isDigit) },
                        label = { Text("保留临时文件(小时)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

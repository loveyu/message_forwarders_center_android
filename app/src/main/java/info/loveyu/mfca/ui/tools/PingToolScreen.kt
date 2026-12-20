package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.NetProbeTools
import info.loveyu.mfca.tools.NetProxyConfig
import info.loveyu.mfca.tools.NetProxyMode
import info.loveyu.mfca.tools.PingMode
import info.loveyu.mfca.tools.ProbeCancelExecutor
import info.loveyu.mfca.tools.ProbeHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Ping / TCPing 调试工具页面。 */
@Composable
internal fun PingToolScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("223.5.5.5") }
    var mode by remember { mutableStateOf(PingMode.ICMP) }
    var portText by remember { mutableStateOf("443") }
    var countText by remember { mutableStateOf("4") }
    var timeoutText by remember { mutableStateOf("2") }
    var packetSizeText by remember { mutableStateOf("56") }
    var proxyConfig by remember { mutableStateOf(NetProxyConfig()) }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var activeHandle by remember { mutableStateOf<ProbeHandle?>(null) }
    val lines = remember { mutableStateListOf<String>() }

    fun stopPing() {
        val h = activeHandle
        activeHandle = null
        val j = job
        job = null
        running = false
        if (h != null) {
            ProbeCancelExecutor.submit { h.cancel() }
        }
        j?.cancel()
    }

    DisposableEffect(Unit) {
        onDispose {
            activeHandle?.let { h -> ProbeCancelExecutor.submit { h.cancel() } }
            activeHandle = null
            job?.cancel()
        }
    }

    fun startPing() {
        val target = host.trim()
        if (target.isEmpty()) return
        stopPing()
        lines.clear()
        val count = countText.toIntOrNull() ?: 4
        val timeoutSec = timeoutText.toIntOrNull() ?: 2
        val size = packetSizeText.toIntOrNull() ?: 56
        val port = portText.toIntOrNull() ?: 443
        val handle = ProbeHandle()
        activeHandle = handle
        running = true
        job =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        when (mode) {
                            PingMode.ICMP ->
                                NetProbeTools.runIcmpPing(
                                    hostRaw = target,
                                    count = count,
                                    timeoutSec = timeoutSec,
                                    packetSize = size,
                                    handle = handle,
                                ) { line ->
                                    if (handle.cancelled) return@runIcmpPing
                                    scope.launch(Dispatchers.Main) {
                                        if (activeHandle === handle && !handle.cancelled) lines.add(line)
                                    }
                                }
                            PingMode.TCP ->
                                NetProbeTools.runTcpPing(
                                    hostRaw = target,
                                    port = port,
                                    count = count,
                                    timeoutMs = timeoutSec.coerceIn(1, 15) * 1000,
                                    proxyConfig = proxyConfig,
                                    handle = handle,
                                ) { line ->
                                    if (handle.cancelled) return@runTcpPing
                                    scope.launch(Dispatchers.Main) {
                                        if (activeHandle === handle && !handle.cancelled) lines.add(line)
                                    }
                                }
                        }
                    }
                if (activeHandle === handle) {
                    res.onFailure {
                        if (!handle.cancelled) lines.add("错误: ${it.message}")
                    }
                    activeHandle = null
                    job = null
                    running = false
                }
            }
    }

    val outputText = lines.joinToString("\n")

    NetToolScaffold(
        title = "Ping 工具",
        onBack = onBack,
        copyLabel = "Ping 输出",
        copyText = outputText,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            PingMode.entries.forEach { m ->
                                FilterChip(
                                    selected = mode == m,
                                    enabled = !running,
                                    onClick = { mode = m },
                                    label = { Text(m.label) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text("目标主机 / IP") },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = countText,
                                onValueChange = { countText = it },
                                label = { Text("次数") },
                                singleLine = true,
                                enabled = !running,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = timeoutText,
                                onValueChange = { timeoutText = it },
                                label = { Text("超时(秒)") },
                                singleLine = true,
                                enabled = !running,
                                modifier = Modifier.weight(1f),
                            )
                            if (mode == PingMode.ICMP) {
                                OutlinedTextField(
                                    value = packetSizeText,
                                    onValueChange = { packetSizeText = it },
                                    label = { Text("包大小") },
                                    singleLine = true,
                                    enabled = !running,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                OutlinedTextField(
                                    value = portText,
                                    onValueChange = { portText = it },
                                    label = { Text("端口") },
                                    singleLine = true,
                                    enabled = !running,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !running && host.isNotBlank(),
                                onClick = ::startPing,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("开始")
                            }
                            if (running) {
                                OutlinedButton(
                                    onClick = ::stopPing,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("停止")
                                }
                            }
                        }
                    }
                }
            }

            if (mode == PingMode.TCP) {
                item {
                    NetProxySelectorCard(
                        config = proxyConfig,
                        onChange = { proxyConfig = it },
                        enabled = !running,
                        note =
                            if (proxyConfig.mode != NetProxyMode.DIRECT) {
                                "TCPing 将通过 HTTP CONNECT / SOCKS5 握手经代理建连测 RTT。"
                            } else {
                                "直连测量 TCP 三次握手耗时；切换代理后可测代理链路连通性。"
                            },
                    )
                }
            } else {
                item {
                    Text(
                        text = "提示：ICMP Ping 不支持 HTTP/SOCKS5 代理。如需测代理链路延迟，请切换到 TCPing。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item {
                MonospaceOutputCard(
                    title = if (running) "输出（运行中...）" else "输出",
                    text = outputText,
                    placeholder = "点击「开始」执行探测",
                )
            }
        }
    }
}

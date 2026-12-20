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
import info.loveyu.mfca.tools.ProbeCancelExecutor
import info.loveyu.mfca.tools.ProbeHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Traceroute 路由追踪工具页面。 */
@Composable
internal fun TracerouteToolScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("223.5.5.5") }
    var maxHopsText by remember { mutableStateOf("20") }
    var timeoutText by remember { mutableStateOf("2") }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var activeHandle by remember { mutableStateOf<ProbeHandle?>(null) }
    val lines = remember { mutableStateListOf<String>() }

    fun stopTrace() {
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

    fun startTrace() {
        val target = host.trim()
        if (target.isEmpty()) return
        stopTrace()
        lines.clear()
        val maxHops = maxHopsText.toIntOrNull() ?: 20
        val timeoutSec = timeoutText.toIntOrNull() ?: 2
        val handle = ProbeHandle()
        activeHandle = handle
        running = true
        job =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        NetProbeTools.runTraceroute(
                            hostRaw = target,
                            maxHops = maxHops,
                            timeoutSec = timeoutSec,
                            handle = handle,
                        ) { line ->
                            if (handle.cancelled) return@runTraceroute
                            scope.launch(Dispatchers.Main) {
                                if (activeHandle === handle && !handle.cancelled) {
                                    lines.add(line)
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
        title = "Traceroute 工具",
        onBack = onBack,
        copyLabel = "Traceroute 输出",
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
                                value = maxHopsText,
                                onValueChange = { maxHopsText = it },
                                label = { Text("最大跳数") },
                                singleLine = true,
                                enabled = !running,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = timeoutText,
                                onValueChange = { timeoutText = it },
                                label = { Text("单跳超时(秒)") },
                                singleLine = true,
                                enabled = !running,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !running && host.isNotBlank(),
                                onClick = ::startTrace,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("开始追踪")
                            }
                            if (running) {
                                OutlinedButton(
                                    onClick = ::stopTrace,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("停止")
                                }
                            }
                        }
                    }
                }
            }

            item {
                Text(
                    text = "说明：Traceroute 基于 IP 层 TTL 探测，仅直连有效（不支持 HTTP/SOCKS5 代理）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item {
                MonospaceOutputCard(
                    title = if (running) "路由跳点（追踪中...）" else "路由跳点",
                    text = outputText,
                    placeholder = "点击「开始追踪」查看路径",
                )
            }
        }
    }
}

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.MtrHopStat
import info.loveyu.mfca.tools.NetProbeTools
import info.loveyu.mfca.tools.ProbeCancelExecutor
import info.loveyu.mfca.tools.ProbeHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** MTR 持续逐跳统计工具页面。 */
@Composable
internal fun MtrToolScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("223.5.5.5") }
    var maxHopsText by remember { mutableStateOf("18") }
    var roundsText by remember { mutableStateOf("5") }
    var timeoutText by remember { mutableStateOf("1") }
    var running by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var hops by remember { mutableStateOf<List<MtrHopStat>>(emptyList()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var activeHandle by remember { mutableStateOf<ProbeHandle?>(null) }

    fun stopMtr() {
        val h = activeHandle
        activeHandle = null
        val j = job
        job = null
        running = false
        statusText = "MTR 已停止"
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

    fun startMtr() {
        val target = host.trim()
        if (target.isEmpty()) return
        stopMtr()
        hops = emptyList()
        statusText = "正在启动..."
        val maxHops = maxHopsText.toIntOrNull() ?: 18
        val rounds = roundsText.toIntOrNull() ?: 5
        val timeoutSec = timeoutText.toIntOrNull() ?: 1
        val handle = ProbeHandle()
        activeHandle = handle
        running = true
        job =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        NetProbeTools.runMtr(
                            hostRaw = target,
                            maxHops = maxHops,
                            rounds = rounds,
                            timeoutSec = timeoutSec,
                            handle = handle,
                            onStatus = { s ->
                                if (handle.cancelled) return@runMtr
                                scope.launch(Dispatchers.Main) {
                                    if (activeHandle === handle && !handle.cancelled) statusText = s
                                }
                            },
                            onUpdate = { list ->
                                if (handle.cancelled) return@runMtr
                                scope.launch(Dispatchers.Main) {
                                    if (activeHandle === handle && !handle.cancelled) hops = list
                                }
                            },
                        )
                    }
                if (activeHandle === handle) {
                    res.onFailure {
                        if (!handle.cancelled) statusText = "错误: ${it.message}"
                    }
                    activeHandle = null
                    job = null
                    running = false
                }
            }
    }

    val tableText =
        if (hops.isEmpty()) {
            ""
        } else {
            buildString {
                appendLine(
                    String.format(
                        "%-3s %-16s %6s %4s %7s %7s %7s %7s",
                        "#",
                        "IP",
                        "Loss%",
                        "Snt",
                        "Last",
                        "Avg",
                        "Best",
                        "Wrst",
                    ),
                )
                hops.forEach { h ->
                    val ip = h.ip ?: "*"
                    val last = h.lastMs?.let { String.format("%.1f", it) } ?: "-"
                    val avg = h.avgMs?.let { String.format("%.1f", it) } ?: "-"
                    val best = h.bestMs?.let { String.format("%.1f", it) } ?: "-"
                    val worst = h.worstMs?.let { String.format("%.1f", it) } ?: "-"
                    appendLine(
                        String.format(
                            "%-3d %-16s %5.1f%% %4d %7s %7s %7s %7s",
                            h.ttl,
                            ip.take(16),
                            h.lossPercent,
                            h.sent,
                            last,
                            avg,
                            best,
                            worst,
                        ),
                    )
                }
            }.trimEnd()
        }

    NetToolScaffold(
        title = "MTR 工具",
        onBack = onBack,
        copyLabel = "MTR 统计",
        copyText = if (tableText.isNotEmpty()) "$statusText\n$tableText" else null,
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
                                label = { Text("最大跳") },
                                singleLine = true,
                                enabled = !running,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = roundsText,
                                onValueChange = { roundsText = it },
                                label = { Text("轮数") },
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
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !running && host.isNotBlank(),
                                onClick = ::startMtr,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("开始 MTR")
                            }
                            if (running) {
                                OutlinedButton(
                                    onClick = ::stopMtr,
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
                    text = "说明：MTR 通过循环 ICMP TTL 统计每跳丢包与延迟（ms），仅直连有效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (statusText.isNotEmpty()) {
                item {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item {
                MonospaceOutputCard(
                    title = if (running) "逐跳统计（运行中...）" else "逐跳统计",
                    text = tableText,
                    placeholder = "点击「开始 MTR」收集统计",
                )
            }
        }
    }
}

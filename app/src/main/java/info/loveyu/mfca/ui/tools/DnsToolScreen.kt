package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.DnsLookupResult
import info.loveyu.mfca.tools.DnsQueryMode
import info.loveyu.mfca.tools.NetDnsTool
import info.loveyu.mfca.tools.NetProxyConfig
import info.loveyu.mfca.tools.ProbeCancelExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** DNS 查询工具页面。 */
@Composable
internal fun DnsToolScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var domain by remember { mutableStateOf("www.baidu.com") }
    var recordType by remember { mutableStateOf("A") }
    var mode by remember { mutableStateOf(DnsQueryMode.DOH) }
    var udpServer by remember { mutableStateOf(NetDnsTool.DEFAULT_UDP_SERVER) }
    var dohUrl by remember { mutableStateOf(NetDnsTool.DEFAULT_DOH_URL) }
    var proxyConfig by remember { mutableStateOf(NetProxyConfig()) }
    var loading by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DnsLookupResult?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var queryJob by remember { mutableStateOf<Job?>(null) }
    var activeCancel by remember { mutableStateOf<(() -> Unit)?>(null) }
    var querySeq by remember { mutableLongStateOf(0L) }

    fun cancelQuery() {
        querySeq++
        val cancelFn = activeCancel
        activeCancel = null
        val j = queryJob
        queryJob = null
        loading = false
        cancelFn?.invoke()
        j?.cancel()
    }

    DisposableEffect(Unit) {
        onDispose {
            activeCancel?.invoke()
            activeCancel = null
            queryJob?.cancel()
        }
    }

    val copyContent =
        result?.let { r ->
            buildString {
                appendLine("${r.domain} (${r.recordType}) via ${r.modeLabel} [${r.server}]")
                appendLine("Status=${r.status}, Latency=${r.latencyMs}ms")
                r.records.forEach { rec ->
                    val ttlText = rec.ttl?.let { " TTL=${it}s" } ?: ""
                    appendLine("${rec.name} ${rec.type}$ttlText ${rec.data}")
                }
            }.trimEnd()
        }

    fun doQuery() {
        val target = domain.trim()
        if (target.isEmpty() || loading) return
        cancelQuery()
        val mySeq = ++querySeq
        val cancelled = AtomicBoolean(false)
        val actionRef = AtomicReference<(() -> Unit)?>(null)
        val cancelThis: () -> Unit = {
            if (cancelled.compareAndSet(false, true)) {
                actionRef.getAndSet(null)?.let { ProbeCancelExecutor.submit(it) }
            }
        }
        activeCancel = cancelThis
        loading = true
        errorText = null
        val server =
            when (mode) {
                DnsQueryMode.UDP -> udpServer
                DnsQueryMode.DOH -> dohUrl
                else -> ""
            }
        queryJob =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        NetDnsTool.query(
                            domain = target,
                            recordType = recordType,
                            mode = mode,
                            server = server,
                            proxyConfig = proxyConfig,
                            onCancelAttach = { action ->
                                actionRef.set(action)
                                if (cancelled.get()) {
                                    actionRef.getAndSet(null)?.let { ProbeCancelExecutor.submit(it) }
                                }
                            },
                        )
                    }
                if (querySeq == mySeq) {
                    res.onSuccess { result = it }
                        .onFailure {
                            result = null
                            errorText = it.message ?: "DNS 查询失败"
                        }
                    activeCancel = null
                    queryJob = null
                    loading = false
                }
            }
    }

    NetToolScaffold(
        title = "DNS 工具",
        onBack = onBack,
        copyLabel = "DNS 查询结果",
        copyText = copyContent,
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
                            value = domain,
                            onValueChange = { domain = it },
                            label = { Text("域名") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DnsQueryMode.entries.forEach { m ->
                                FilterChip(
                                    selected = mode == m,
                                    onClick = { mode = m },
                                    label = { Text(m.label) },
                                )
                            }
                        }
                        if (mode == DnsQueryMode.UDP) {
                            OutlinedTextField(
                                value = udpServer,
                                onValueChange = { udpServer = it },
                                label = { Text("DNS 服务器 (IP[:端口])") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (mode == DnsQueryMode.DOH) {
                            OutlinedTextField(
                                value = dohUrl,
                                onValueChange = { dohUrl = it },
                                label = { Text("DoH JSON 地址") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            NetDnsTool.RECORD_TYPES.forEach { type ->
                                FilterChip(
                                    selected = recordType == type,
                                    onClick = { recordType = type },
                                    label = { Text(type) },
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !loading && domain.isNotBlank(),
                                onClick = ::doQuery,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (loading) "查询中..." else "开始查询")
                            }
                            if (loading) {
                                OutlinedButton(
                                    onClick = ::cancelQuery,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("取消")
                                }
                            }
                        }
                        if (loading) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        errorText?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            if (mode == DnsQueryMode.DOH) {
                item {
                    NetProxySelectorCard(
                        config = proxyConfig,
                        onChange = { proxyConfig = it },
                        note = "DoH 查询支持经 HTTP/SOCKS5 代理访问。",
                    )
                }
            } else if (mode == DnsQueryMode.M2M) {
                item {
                    Text(
                        text = "说明：M2M API 模式直接调用当前运行的 mihomo 本地 /dns/query 接口。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            result?.let { res ->
                item {
                    Text(
                        text = "${res.modeLabel} · ${res.server} · ${res.status} · ${res.latencyMs}ms · ${res.records.size} 条",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (res.records.isEmpty()) {
                    item {
                        Text(
                            text = "无记录返回",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(res.records) { rec ->
                        Card(
                            shape = RoundedCornerShape(10.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = rec.data,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Medium,
                                )
                                val ttlText = rec.ttl?.let { " · TTL ${it}s" } ?: ""
                                Text(
                                    text = "${rec.name} · ${rec.type}$ttlText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

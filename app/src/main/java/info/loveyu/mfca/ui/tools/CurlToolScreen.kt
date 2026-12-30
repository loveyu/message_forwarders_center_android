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
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.CurlRequest
import info.loveyu.mfca.tools.CurlResponse
import info.loveyu.mfca.tools.NetCurlTool
import info.loveyu.mfca.tools.NetProxyConfig
import info.loveyu.mfca.tools.ProbeCancelExecutor
import info.loveyu.mfca.ui.component.SyntaxLanguage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call

/** curl 风格 HTTP/HTTPS 请求调试工具页面（支持直连 / M2M 代理 / 自定义代理）。 */
@Composable
internal fun CurlToolScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("https://www.gstatic.com/generate_204") }
    var method by remember { mutableStateOf("GET") }
    var headersText by remember { mutableStateOf("") }
    var bodyText by remember { mutableStateOf("") }
    var followRedirects by remember { mutableStateOf(true) }
    var insecureSsl by remember { mutableStateOf(false) }
    var timeoutText by remember { mutableStateOf("15") }
    var proxyConfig by remember { mutableStateOf(NetProxyConfig()) }
    var loading by remember { mutableStateOf(false) }
    var response by remember { mutableStateOf<CurlResponse?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var reqJob by remember { mutableStateOf<Job?>(null) }
    var activeCancel by remember { mutableStateOf<(() -> Unit)?>(null) }
    var reqSeq by remember { mutableLongStateOf(0L) }

    fun cancelRequest() {
        reqSeq++
        val cancelFn = activeCancel
        activeCancel = null
        val j = reqJob
        reqJob = null
        loading = false
        cancelFn?.invoke()
        j?.cancel()
    }

    DisposableEffect(Unit) {
        onDispose {
            activeCancel?.invoke()
            activeCancel = null
            reqJob?.cancel()
        }
    }

    val responseDump =
        response?.let { r ->
            buildString {
                appendLine("${r.protocol} ${r.code} ${r.message} (${r.elapsedMs}ms)")
                appendLine("URL: ${r.url}")
                if (r.proxySummary != null) appendLine("Proxy: ${r.proxySummary}")
                appendLine("--- Headers ---")
                r.headers.forEach { (k, v) -> appendLine("$k: $v") }
                if (r.body.isNotEmpty()) {
                    appendLine("--- Body (${r.bodyBytes} bytes${if (r.truncated) ", 已截断" else ""}) ---")
                    appendLine(r.body)
                }
            }.trimEnd()
        }

    fun sendRequest() {
        if (loading || url.isBlank()) return
        cancelRequest()
        val mySeq = ++reqSeq
        val cancelled = AtomicBoolean(false)
        val callRef = AtomicReference<Call?>(null)
        val cancelThis: () -> Unit = {
            if (cancelled.compareAndSet(false, true)) {
                callRef.getAndSet(null)?.let { c -> ProbeCancelExecutor.submit { c.cancel() } }
            }
        }
        activeCancel = cancelThis
        loading = true
        errorText = null
        val timeoutMs = ((timeoutText.toLongOrNull() ?: 15L).coerceIn(1L, 120L)) * 1000L
        reqJob =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        NetCurlTool.execute(
                            CurlRequest(
                                url = url,
                                method = method,
                                headersText = headersText,
                                bodyText = bodyText,
                                followRedirects = followRedirects,
                                insecureSsl = insecureSsl,
                                timeoutMs = timeoutMs,
                                proxyConfig = proxyConfig,
                            ),
                            onCallCreated = { call ->
                                callRef.set(call)
                                if (cancelled.get()) {
                                    callRef.getAndSet(null)?.let { c -> ProbeCancelExecutor.submit { c.cancel() } }
                                }
                            },
                        )
                    }
                if (reqSeq == mySeq) {
                    res.onSuccess { response = it }
                        .onFailure {
                            response = null
                            errorText = it.message ?: "请求失败"
                        }
                    activeCancel = null
                    reqJob = null
                    loading = false
                }
            }
    }

    NetToolScaffold(
        title = "curl 工具",
        onBack = onBack,
        copyLabel = "curl 响应",
        copyText = responseDump,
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
                            value = url,
                            onValueChange = { url = it },
                            label = { Text("请求 URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            NetCurlTool.METHODS.forEach { m ->
                                FilterChip(
                                    selected = method == m,
                                    onClick = { method = m },
                                    label = { Text(m) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("Headers（每行 Key: Value，可选）") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (method in setOf("POST", "PUT", "PATCH", "DELETE")) {
                            OutlinedTextField(
                                value = bodyText,
                                onValueChange = { bodyText = it },
                                label = { Text("请求体 Body（可选）") },
                                minLines = 2,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(
                                selected = followRedirects,
                                onClick = { followRedirects = !followRedirects },
                                label = { Text("跟随重定向") },
                            )
                            FilterChip(
                                selected = insecureSsl,
                                onClick = { insecureSsl = !insecureSsl },
                                label = { Text("忽略 SSL 证书") },
                            )
                            OutlinedTextField(
                                value = timeoutText,
                                onValueChange = { timeoutText = it },
                                label = { Text("超时(秒)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(0.4f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !loading && url.isNotBlank(),
                                onClick = ::sendRequest,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (loading) "请求中..." else "发送请求")
                            }
                            if (loading) {
                                OutlinedButton(
                                    onClick = ::cancelRequest,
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

            item {
                NetProxySelectorCard(
                    config = proxyConfig,
                    onChange = { proxyConfig = it },
                    enabled = !loading,
                    note = "支持直连、M2M 本地代理（127.0.0.1:mixed-port）以及自定义 HTTP/SOCKS5 代理（含认证）。",
                )
            }

            response?.let { r ->
                item {
                    val headerText = r.headers.joinToString("\n") { (k, v) -> "$k: $v" }
                    MonospaceOutputCard(
                        title = "${r.protocol} ${r.code} ${r.message} · ${r.elapsedMs}ms" +
                            if (r.proxySummary != null) " · 经 ${r.proxySummary}" else "",
                        text = headerText,
                        placeholder = "无响应头",
                    )
                }
                if (method != "HEAD") {
                    item {
                        MonospaceOutputCard(
                            title = "响应体 (${r.bodyBytes} bytes${if (r.truncated) "，已截断至 128KB" else ""})",
                            text = r.body,
                            placeholder = "（空响应体）",
                            syntaxLanguage = SyntaxLanguage.AUTO,
                        )
                    }
                }
            }
        }
    }
}

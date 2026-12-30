package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import info.loveyu.mfca.m2m.models.M2mDnsQueryResult
import info.loveyu.mfca.m2m.models.M2mLogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** DNS 主动查询、debug 日志快捷切换与 DNS 日志入口 Tab。 */
@Composable
internal fun M2mDnsTab(
    apiReady: Boolean = true,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by M2mManager.state.collectAsStateWithLifecycle()
    var domain by remember { mutableStateOf("example.com") }
    var recordType by remember { mutableStateOf("A") }
    var querying by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<M2mDnsQueryResult?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var switchingLog by remember { mutableStateOf(false) }

    val recordTypes = listOf("A", "AAAA", "CNAME", "TXT")
    val isDebugLog = uiState.activeLogLevel == M2mLogLevel.debug

    fun doQuery() {
        val target = domain.trim()
        if (target.isEmpty() || querying || !apiReady) return
        scope.launch {
            querying = true
            errorText = null
            val res = withContext(Dispatchers.IO) { M2mManager.queryDns(target, recordType) }
            res.onSuccess { result = it }
                .onFailure {
                    result = null
                    errorText = it.message ?: "DNS 查询失败"
                }
            querying = false
        }
    }

    fun toggleLogLevel(target: M2mLogLevel) {
        if (switchingLog || !apiReady) return
        scope.launch {
            switchingLog = true
            val res = withContext(Dispatchers.IO) { M2mManager.applyRuntimeLogLevel(target) }
            res.onSuccess { onShowMessage("日志等级已热更新为 ${target.name}") }
                .onFailure { onShowMessage(it.message ?: "切换日志等级失败") }
            switchingLog = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "DNS 解析日志开关",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text =
                            if (isDebugLog) {
                                "当前日志等级：debug（mihomo 正在记录 [DNS] 解析结果）"
                            } else {
                                "当前日志等级：${uiState.activeLogLevel?.name ?: "info"}。仅 debug 级别会打印具体 DNS 解析 IP。"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isDebugLog) {
                            Button(
                                enabled = apiReady && !switchingLog,
                                onClick = { toggleLogLevel(M2mLogLevel.debug) },
                            ) {
                                Text("切换 debug")
                            }
                        } else {
                            OutlinedButton(
                                enabled = apiReady && !switchingLog,
                                onClick = { toggleLogLevel(M2mLogLevel.info) },
                            ) {
                                Text("切回 info")
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    UnifiedLogActivity.intent(
                                        context,
                                        UnifiedLogSource.M2M,
                                        onlyDns = true,
                                    ),
                                )
                            },
                        ) {
                            Text("查看 DNS 日志")
                        }
                    }
                }
            }
        }

        item {
            M2mDnsRulesCard(
                effectiveDns = uiState.effectiveDns,
                isDnsOutOfSync = uiState.isDnsOutOfSync,
            )
        }

        item {
            ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "主动 DNS 查询",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it },
                        label = { Text("域名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        recordTypes.forEach { type ->
                            FilterChip(
                                selected = recordType == type,
                                onClick = { recordType = type },
                                label = { Text(type) },
                            )
                        }
                    }
                    Button(
                        enabled = apiReady && !querying && domain.isNotBlank(),
                        onClick = ::doQuery,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            when {
                                !apiReady -> "核心未就绪"
                                querying -> "查询中..."
                                else -> "查询"
                            },
                        )
                    }
                    if (querying) {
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

        result?.let { res ->
            item {
                Text(
                    text = "${res.questionName} (${res.questionType}) · Status=${res.status} · ${res.answers.size} 条",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (res.answers.isEmpty()) {
                item {
                    Text(
                        text = "无 Answer 记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                itemsIndexed(
                    items = res.answers,
                    key = { idx, ans -> "$idx:${ans.name}:${ans.type}:${ans.data}:${ans.ttl}" },
                ) { _, ans ->
                    ElevatedCard(shape = RoundedCornerShape(10.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = ans.data,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "${ans.name} · TYPE ${ans.type} · TTL ${ans.ttl}s",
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

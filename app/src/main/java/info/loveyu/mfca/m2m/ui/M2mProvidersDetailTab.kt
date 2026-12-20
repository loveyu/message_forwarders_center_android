package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Provider 详情 Tab：支持展开查看 Proxy Provider 下的每个节点、订阅信息、更新与健康检查。 */
@Composable
internal fun M2mProvidersDetailTab(
    providers: List<M2mProviderDetail>,
    isLoading: Boolean,
    busyMap: Map<String, Boolean>,
    testingNames: Map<String, Boolean>,
    onUpdateProvider: (name: String, type: M2mProviderType) -> Unit,
    onHealthcheck: (name: String) -> Unit,
    onTestNode: (name: String) -> Unit,
) {
    val expandedMap = remember { mutableStateMapOf<String, Boolean>() }
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

    Column(modifier = Modifier.fillMaxSize()) {
        if (isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (providers.isEmpty() && !isLoading) {
                item {
                    Text(
                        text = "暂无 Provider",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(providers, key = { "${it.type.name}:${it.name}" }) { provider ->
                val isProxy = provider.type == M2mProviderType.Proxy
                val providerKey = "${provider.type.name}:${provider.name}"
                val expanded = expandedMap[providerKey] ?: false
                val isBusy = busyMap[provider.name] == true
                ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .then(
                                        if (isProxy && provider.proxies.isNotEmpty()) {
                                            Modifier.clickable {
                                                expandedMap[providerKey] = !expanded
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = provider.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Surface(
                                        color =
                                            if (isProxy) MaterialTheme.colorScheme.primaryContainer
                                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                                        shape = RoundedCornerShape(6.dp),
                                    ) {
                                        Text(
                                            text = if (isProxy) "代理" else "规则",
                                            style = MaterialTheme.typography.labelSmall,
                                            color =
                                                if (isProxy)
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier =
                                                Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                val countText =
                                    if (isProxy) "${provider.proxyCount} 节点"
                                    else "${provider.ruleCount} 规则"
                                val aliveText =
                                    if (isProxy && provider.proxies.isNotEmpty()) {
                                        " · 在线 ${provider.proxies.count { it.alive }}/${provider.proxies.size}"
                                    } else {
                                        ""
                                    }
                                Text(
                                    text = "${provider.vehicleType.name} · $countText$aliveText",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                provider.subscriptionInfo?.takeIf { it.total > 0 }?.let { sub ->
                                    val used = M2mTrafficStatsCollector.formatBytes(sub.upload + sub.download)
                                    val total = M2mTrafficStatsCollector.formatBytes(sub.total)
                                    val expireText =
                                        if (sub.expire > 0) {
                                            " · 到期 ${dateFmt.format(Date(sub.expire * 1000L))}"
                                        } else {
                                            ""
                                        }
                                    Text(
                                        text = "流量 $used / $total$expireText",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (isBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                if (isProxy) {
                                    IconButton(
                                        onClick = { onHealthcheck(provider.name) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Speed,
                                            contentDescription = "健康检查",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onUpdateProvider(provider.name, provider.type) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Refresh,
                                        contentDescription = "更新 Provider",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (isProxy && provider.proxies.isNotEmpty()) {
                                Icon(
                                    imageVector =
                                        if (expanded) Icons.Default.ExpandLess
                                        else Icons.Default.ExpandMore,
                                    contentDescription = if (expanded) "收起" else "展开",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (isProxy && expanded && provider.proxies.isNotEmpty()) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                provider.proxies.forEach { node ->
                                    ProxyNodeRow(
                                        name = node.name,
                                        type = node.type,
                                        alive = node.alive,
                                        delayMs = node.lastDelay,
                                        isSelected = false,
                                        isTesting = testingNames[node.name] == true,
                                        onClick = null,
                                        onTestDelay = { onTestNode(node.name) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

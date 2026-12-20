package info.loveyu.mfca.m2m.ui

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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector

/** 活跃连接与分节点流量 Tab。 */
@Composable
internal fun M2mConnectionsTab(
    snapshot: M2mConnectionsSnapshot?,
    isLoading: Boolean,
    onCloseOne: (id: String) -> Unit,
    onCloseAll: () -> Unit,
) {
    val items = snapshot?.connections.orEmpty()
    var showCloseAllConfirm by remember { mutableStateOf(false) }
    // 按出口节点（chains 首项）聚合当前活跃连接流量
    val nodeStats =
        remember(items) {
            items
                .groupBy { it.chains.firstOrNull() ?: "DIRECT" }
                .map { (node, conns) ->
                    Triple(
                        node,
                        conns.size,
                        conns.sumOf { it.download } to conns.sumOf { it.upload },
                    )
                }
                .sortedByDescending { it.third.first + it.third.second }
        }

    Column(modifier = Modifier.fillMaxSize()) {
        if (isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "活跃连接 ${items.size} 条",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val down = M2mTrafficStatsCollector.formatBytes(snapshot?.downloadTotal ?: 0L)
                            val up = M2mTrafficStatsCollector.formatBytes(snapshot?.uploadTotal ?: 0L)
                            Text(
                                text = "总计 ↓ $down · ↑ $up",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (items.isNotEmpty()) {
                            TextButton(onClick = { showCloseAllConfirm = true }) {
                                Text("全部关闭", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            if (nodeStats.isNotEmpty()) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "分节点汇总",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            nodeStats.take(8).forEach { (node, count, bytes) ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "$node ($count)",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text =
                                            "↓ ${M2mTrafficStatsCollector.formatBytes(bytes.first)} · ↑ ${M2mTrafficStatsCollector.formatBytes(bytes.second)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (items.isEmpty() && !isLoading) {
                item {
                    Text(
                        text = "当前无活跃连接",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(items, key = { it.id }) { conn ->
                val target =
                    buildString {
                        append(conn.host.ifBlank { conn.destinationIp })
                        if (conn.destinationPort.isNotBlank()) append(":${conn.destinationPort}")
                    }
                val chainText = conn.chains.asReversed().joinToString(" → ")
                ElevatedCard(shape = RoundedCornerShape(10.dp)) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = target.ifBlank { "-" },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    shape = RoundedCornerShape(4.dp),
                                ) {
                                    Text(
                                        text = conn.network.uppercase().ifBlank { "?" },
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                                Text(
                                    text = chainText.ifBlank { "-" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text =
                                    "↓ ${M2mTrafficStatsCollector.formatBytes(conn.download)} · ↑ ${M2mTrafficStatsCollector.formatBytes(conn.upload)}" +
                                        if (conn.rule.isNotBlank()) " · ${conn.rule}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { onCloseOne(conn.id) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "关闭连接",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCloseAllConfirm) {
        AlertDialog(
            onDismissRequest = { showCloseAllConfirm = false },
            title = { Text("关闭全部连接") },
            text = { Text("确认关闭当前全部 ${items.size} 条活跃连接？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCloseAllConfirm = false
                        onCloseAll()
                    },
                ) {
                    Text("确认关闭", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloseAllConfirm = false }) { Text("取消") }
            },
        )
    }
}

package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mConnectionItem
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector

/** 活跃连接与分节点流量 Tab（支持点击查看/复制任意字段、长按快捷复制目标及汇总批量复制）。 */
@Composable
internal fun M2mConnectionsTab(
    snapshot: M2mConnectionsSnapshot?,
    isLoading: Boolean,
    onCloseOne: (id: String) -> Unit,
    onCloseAll: () -> Unit,
) {
    val context = LocalContext.current
    val items = snapshot?.connections.orEmpty()
    var showCloseAllConfirm by remember { mutableStateOf(false) }
    var showCopyMenu by remember { mutableStateOf(false) }
    var selectedConn by remember { mutableStateOf<M2mConnectionItem?>(null) }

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
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box {
                                    TextButton(onClick = { showCopyMenu = true }) { Text("复制") }
                                    DropdownMenu(expanded = showCopyMenu, onDismissRequest = { showCopyMenu = false }) {
                                        DropdownMenuItem(
                                            text = { Text("复制全部目标（去重）") },
                                            onClick = {
                                                showCopyMenu = false
                                                M2mConnectionCopyHelper.copyText(
                                                    context,
                                                    "全部目标",
                                                    M2mConnectionCopyHelper.formatDistinctTargets(items),
                                                )
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("复制连接列表摘要") },
                                            onClick = {
                                                showCopyMenu = false
                                                M2mConnectionCopyHelper.copyText(
                                                    context,
                                                    "连接列表",
                                                    M2mConnectionCopyHelper.formatConnectionsSummary(items),
                                                )
                                            },
                                        )
                                        if (snapshot != null) {
                                            DropdownMenuItem(
                                                text = { Text("复制完整快照 JSON") },
                                                onClick = {
                                                    showCopyMenu = false
                                                    M2mConnectionCopyHelper.copyText(
                                                        context,
                                                        "连接 JSON",
                                                        M2mConnectionCopyHelper.formatSnapshotJson(snapshot),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                                TextButton(onClick = { showCloseAllConfirm = true }) {
                                    Text("全部关闭", color = MaterialTheme.colorScheme.error)
                                }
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "分节点汇总（点击节点复制名称）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "复制汇总",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier =
                                        Modifier.padding(start = 8.dp)
                                            .clickable {
                                                M2mConnectionCopyHelper.copyText(
                                                    context,
                                                    "分节点汇总",
                                                    M2mConnectionCopyHelper.formatNodeStatsSummary(nodeStats),
                                                )
                                            }
                                            .padding(horizontal = 4.dp, vertical = 4.dp),
                                )
                            }
                            nodeStats.take(8).forEach { (node, count, bytes) ->
                                Row(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .clickable { M2mConnectionCopyHelper.copyText(context, "节点名", node) }
                                            .padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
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
                val target = M2mConnectionCopyHelper.formatTarget(conn)
                M2mConnectionRowCard(
                    conn = conn,
                    onClick = { selectedConn = conn },
                    onLongClick = {
                        if (target.isNotBlank()) {
                            M2mConnectionCopyHelper.copyText(context, "目标地址", target)
                        }
                    },
                    onClose = { onCloseOne(conn.id) },
                )
            }
        }
    }

    selectedConn?.let { conn ->
        M2mConnectionDetailSheet(
            conn = conn,
            onDismiss = { selectedConn = null },
            onCloseConnection = onCloseOne,
        )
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

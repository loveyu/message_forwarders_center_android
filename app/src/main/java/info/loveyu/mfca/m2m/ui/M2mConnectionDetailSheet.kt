@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)

package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mConnectionItem
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector

/** 单条连接详情与逐字段复制弹窗。 */
@Composable
internal fun M2mConnectionDetailSheet(
    conn: M2mConnectionItem,
    onDismiss: () -> Unit,
    onCloseConnection: (String) -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val target = M2mConnectionCopyHelper.formatTarget(conn)
    val hostOrIp = conn.host.ifBlank { conn.destinationIp }
    val ruleText = M2mConnectionCopyHelper.formatRule(conn)
    val chainText = M2mConnectionCopyHelper.formatChain(conn)
    val sourceText = M2mConnectionCopyHelper.formatSource(conn)
    val egressNode = conn.chains.firstOrNull().orEmpty()
    val trafficText =
        "↓ ${M2mTrafficStatsCollector.formatBytes(conn.download)} · ↑ ${M2mTrafficStatsCollector.formatBytes(conn.upload)}"

    val fields =
        buildList {
            if (target.isNotBlank()) add("目标地址" to target)
            if (conn.host.isNotBlank()) add("域名 (Host)" to conn.host)
            if (conn.destinationIp.isNotBlank()) add("目标 IP" to conn.destinationIp)
            if (conn.destinationPort.isNotBlank()) add("目标端口" to conn.destinationPort)
            if (sourceText.isNotBlank()) add("源地址" to sourceText)
            val proto = listOf(conn.network.uppercase(), conn.type).filter { it.isNotBlank() }.joinToString(" / ")
            if (proto.isNotBlank()) add("协议 / 类型" to proto)
            if (egressNode.isNotBlank()) add("出口节点" to egressNode)
            if (chainText.isNotBlank()) add("代理链路" to chainText)
            if (ruleText.isNotBlank()) add("命中规则" to ruleText)
            if (conn.rulePayload.isNotBlank()) add("规则载荷" to conn.rulePayload)
            if (conn.process.isNotBlank()) add("进程" to conn.process)
            add("流量统计" to trafficText)
            if (conn.start.isNotBlank()) add("建立时间" to conn.start)
            if (conn.id.isNotBlank()) add("连接 ID" to conn.id)
        }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "连接详情（点击任意行复制）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(
                    onClick = {
                        onDismiss()
                        onCloseConnection(conn.id)
                    },
                ) {
                    Text("关闭连接", color = MaterialTheme.colorScheme.error)
                }
            }

            // ── 高频快捷复制按钮 ──
            val quickCopyPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (hostOrIp.isNotBlank()) {
                    FilledTonalButton(
                        onClick = { M2mConnectionCopyHelper.copyText(context, "域名/IP", hostOrIp) },
                        contentPadding = quickCopyPadding,
                        modifier = Modifier.heightIn(min = 34.dp),
                    ) {
                        Text(if (conn.host.isNotBlank()) "复制域名" else "复制 IP", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (target.isNotBlank()) {
                    FilledTonalButton(
                        onClick = { M2mConnectionCopyHelper.copyText(context, "目标地址", target) },
                        contentPadding = quickCopyPadding,
                        modifier = Modifier.heightIn(min = 34.dp),
                    ) {
                        Text("复制目标", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (ruleText.isNotBlank()) {
                    FilledTonalButton(
                        onClick = { M2mConnectionCopyHelper.copyText(context, "规则", ruleText) },
                        contentPadding = quickCopyPadding,
                        modifier = Modifier.heightIn(min = 34.dp),
                    ) {
                        Text("复制规则", style = MaterialTheme.typography.labelMedium)
                    }
                }
                FilledTonalButton(
                    onClick = {
                        M2mConnectionCopyHelper.copyText(
                            context,
                            "连接 JSON",
                            M2mConnectionCopyHelper.formatConnectionJson(conn),
                        )
                    },
                    contentPadding = quickCopyPadding,
                    modifier = Modifier.heightIn(min = 34.dp),
                ) {
                    Text("复制 JSON", style = MaterialTheme.typography.labelMedium)
                }
            }

            HorizontalDivider()

            // ── 全部字段逐行点击复制 ──
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                fields.forEach { (label, value) ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(8.dp),
                        modifier =
                            Modifier.fillMaxWidth().clickable {
                                M2mConnectionCopyHelper.copyText(context, label, value)
                            },
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = value,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "复制",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 活跃连接列表单条卡片（单击打开详情逐字段复制，长按直接复制目标地址）。 */
@Composable
internal fun M2mConnectionRowCard(
    conn: M2mConnectionItem,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onClose: () -> Unit,
) {
    val target = M2mConnectionCopyHelper.formatTarget(conn)
    val chainText = M2mConnectionCopyHelper.formatChain(conn)
    val ruleText = M2mConnectionCopyHelper.formatRule(conn)
    ElevatedCard(
        shape = RoundedCornerShape(10.dp),
        modifier =
            Modifier.fillMaxWidth().combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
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
                            if (ruleText.isNotBlank()) " · $ruleText" else "",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Close, contentDescription = "关闭连接", modifier = Modifier.size(16.dp))
            }
        }
    }
}

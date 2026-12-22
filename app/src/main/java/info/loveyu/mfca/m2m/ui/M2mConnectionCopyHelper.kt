package info.loveyu.mfca.m2m.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import info.loveyu.mfca.m2m.models.M2mConnectionItem
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import org.json.JSONArray
import org.json.JSONObject

/**
 * 代理与连接模块的剪贴板复制与格式化工具。
 */
internal object M2mConnectionCopyHelper {

    fun copyText(context: Context, label: String, text: String) {
        val value = text.trim()
        if (value.isEmpty()) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    fun formatTarget(conn: M2mConnectionItem): String =
        buildString {
            append(conn.host.ifBlank { conn.destinationIp })
            if (conn.destinationPort.isNotBlank()) append(":${conn.destinationPort}")
        }

    fun formatSource(conn: M2mConnectionItem): String =
        buildString {
            append(conn.sourceIp)
            if (conn.sourcePort.isNotBlank()) append(":${conn.sourcePort}")
        }

    fun formatRule(conn: M2mConnectionItem): String =
        when {
            conn.rule.isBlank() -> ""
            conn.rulePayload.isBlank() -> conn.rule
            else -> "${conn.rule},${conn.rulePayload}"
        }

    fun formatChain(conn: M2mConnectionItem): String = conn.chains.asReversed().joinToString(" → ")

    fun formatDistinctTargets(items: List<M2mConnectionItem>): String =
        items
            .map { it.host.ifBlank { it.destinationIp }.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")

    fun formatConnectionsSummary(items: List<M2mConnectionItem>): String =
        items.joinToString("\n") { conn ->
            val target = formatTarget(conn).ifBlank { "-" }
            val net = conn.network.uppercase().ifBlank { "?" }
            val chain = formatChain(conn).ifBlank { "-" }
            val rule = formatRule(conn).ifBlank { "-" }
            val down = M2mTrafficStatsCollector.formatBytes(conn.download)
            val up = M2mTrafficStatsCollector.formatBytes(conn.upload)
            "$target | $net | $chain | $rule | ↓$down ↑$up"
        }

    fun formatNodeStatsSummary(nodeStats: List<Triple<String, Int, Pair<Long, Long>>>): String =
        nodeStats.joinToString("\n") { (node, count, bytes) ->
            val down = M2mTrafficStatsCollector.formatBytes(bytes.first)
            val up = M2mTrafficStatsCollector.formatBytes(bytes.second)
            "$node ($count) ↓$down ↑$up"
        }

    fun connectionToJson(conn: M2mConnectionItem): JSONObject =
        JSONObject().apply {
            put("id", conn.id)
            put("host", conn.host)
            put("destinationIp", conn.destinationIp)
            put("destinationPort", conn.destinationPort)
            put("sourceIp", conn.sourceIp)
            put("sourcePort", conn.sourcePort)
            put("network", conn.network)
            put("type", conn.type)
            put("rule", conn.rule)
            put("rulePayload", conn.rulePayload)
            put("chains", JSONArray(conn.chains))
            put("upload", conn.upload)
            put("download", conn.download)
            put("start", conn.start)
            put("process", conn.process)
        }

    fun formatConnectionJson(conn: M2mConnectionItem): String = connectionToJson(conn).toString(2)

    fun formatSnapshotJson(snapshot: M2mConnectionsSnapshot): String =
        JSONObject().apply {
            put("downloadTotal", snapshot.downloadTotal)
            put("uploadTotal", snapshot.uploadTotal)
            put("memory", snapshot.memory)
            put("connectionCount", snapshot.connections.size)
            val arr = JSONArray()
            snapshot.connections.forEach { arr.put(connectionToJson(it)) }
            put("connections", arr)
        }.toString(2)
}

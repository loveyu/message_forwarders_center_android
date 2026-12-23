package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.input.appmonitor.AppMonitorPopupKind
import info.loveyu.mfca.input.appmonitor.AppMonitorRegistry
import org.json.JSONObject

/** 配置托管程序监控目标的 UI 展示快照。 */
internal data class AppMonitorItemView(
    val inputName: String,
    val id: String,
    val name: String,
    val packageName: String,
    val enabled: Boolean,
    val checkIntervalSec: Long,
    val popupEnabled: Boolean,
    val popupMode: String,
    val repeatIntervalSec: Long,
    val lastStatus: String?,
    val summary: String,
    val lastCheckAtMs: Long,
    val snoozeRemainingSec: Long,
)

internal fun loadAppMonitorItems(): List<AppMonitorItemView> {
    val root = AppMonitorRegistry.buildAllSnapshotsJson()
    val arr = root.optJSONArray("targets") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val lastResult = obj.optJSONObject("lastResult")
            add(parseMonitorItem(obj, lastResult))
        }
    }
}

internal fun executeAppMonitorAction(item: AppMonitorItemView, action: String): Boolean {
    val mon = AppMonitorRegistry.findInput(item.inputName) ?: return false
    return when (action) {
        "recheck" -> mon.triggerManualRecheck(item.id) != null
        "warning" -> mon.triggerTestPopup(item.id, AppMonitorPopupKind.WARNING) != null
        "online" -> mon.triggerTestPopup(item.id, AppMonitorPopupKind.ONLINE) != null
        "clear_snooze" -> mon.clearSnooze(item.id)
        else -> false
    }
}

private fun parseMonitorItem(obj: JSONObject, lastResult: JSONObject?): AppMonitorItemView =
    AppMonitorItemView(
        inputName = obj.optString("inputName"),
        id = obj.optString("id"),
        name = obj.optString("name"),
        packageName = obj.optString("packageName"),
        enabled = obj.optBoolean("enabled", true),
        checkIntervalSec = obj.optLong("checkIntervalSec", 0L),
        popupEnabled = obj.optBoolean("popupEnabled", false),
        popupMode = obj.optString("popupMode", "disabled"),
        repeatIntervalSec = obj.optLong("repeatIntervalSec", 0L),
        lastStatus = obj.optString("lastStatus").takeIf { !obj.isNull("lastStatus") && it.isNotBlank() },
        summary = lastResult?.optString("summary").orEmpty(),
        lastCheckAtMs = obj.optLong("lastCheckAtMs", 0L),
        snoozeRemainingSec = obj.optLong("snoozeRemainingSec", 0L),
    )

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppMonitorTargetCard(
    item: AppMonitorItemView,
    onRecheck: () -> Unit,
    onTestWarning: () -> Unit,
    onTestOnline: () -> Unit,
    onClearSnooze: () -> Unit,
) {
    val statusLabel =
        when (item.lastStatus) {
            "healthy" -> "正常"
            "warning" -> "告警"
            "stopped" -> "异常/未运行"
            null -> if (item.enabled) "待巡检" else "已禁用"
            else -> item.lastStatus
        }
    val containerColor =
        when (item.lastStatus) {
            "healthy" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            "warning" -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
            "stopped" -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                SmallBadge(statusLabel, highlight = item.lastStatus == "healthy")
            }
            if (item.packageName.isNotBlank()) {
                Text(
                    text = "${item.packageName} · ${item.inputName}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val popupDesc =
                if (!item.popupEnabled) {
                    "弹窗关闭"
                } else {
                    val modeText = if (item.popupMode == "periodic") "定期弹窗" else "仅异常弹窗"
                    "$modeText / 每 ${formatIntervalSec(item.repeatIntervalSec)}"
                }
            Text(
                text = "巡检: 每 ${formatIntervalSec(item.checkIntervalSec)} · $popupDesc",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.summary.isNotBlank()) {
                Text(item.summary, style = MaterialTheme.typography.bodySmall)
            }
            if (item.snoozeRemainingSec > 0L) {
                Text(
                    text = "暂缓静音中（剩余 ${formatIntervalSec(item.snoozeRemainingSec)}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onRecheck) { Text("立即检查") }
                TextButton(onClick = onTestWarning) { Text("测警告") }
                TextButton(onClick = onTestOnline) { Text("测在线") }
                if (item.snoozeRemainingSec > 0L) {
                    TextButton(onClick = onClearSnooze) { Text("解静音") }
                }
            }
        }
    }
}

private fun formatIntervalSec(sec: Long): String =
    when {
        sec <= 0L -> "0s"
        sec % 3600L == 0L -> "${sec / 3600L}h"
        sec % 60L == 0L -> "${sec / 60L}m"
        else -> "${sec}s"
    }

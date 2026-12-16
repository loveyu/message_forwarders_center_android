package info.loveyu.mfca.ui.notification

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.notification.CapturedNotificationDbHelper
import info.loveyu.mfca.notification.CapturedNotificationRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val STATUS_FILTERS: List<Pair<String?, String>> =
    listOf(
        null to "全部",
        CapturedNotificationRecord.STATUS_FORWARDED to "已转发",
        CapturedNotificationRecord.STATUS_IGNORED to "已忽略",
        CapturedNotificationRecord.STATUS_DEDUPED to "已去重",
    )

/**
 * 捕获通知列表页签（保留原 NotiHub 通知列表能力：图标、搜索、状态筛选、复制文本/JSON、双击启动应用）。
 */
@Composable
fun CapturedNotificationTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { CapturedNotificationDbHelper(context) }
    val dbVersion by CapturedNotificationDbHelper.changeVersion.collectAsState()

    var records by remember { mutableStateOf<List<CapturedNotificationRecord>>(emptyList()) }
    var keyword by remember { mutableStateOf("") }
    var selectedStatus by remember { mutableStateOf<String?>(null) }
    var hasAccess by remember { mutableStateOf(NotificationCaptureService.isNotificationAccessEnabled(context)) }
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    fun reload() {
        scope.launch(Dispatchers.IO) {
            val list =
                dbHelper.query(
                    keyword = keyword.ifBlank { null },
                    status = selectedStatus,
                    limit = 200,
                )
            launch(Dispatchers.Main) {
                records = list
                hasAccess = NotificationCaptureService.isNotificationAccessEnabled(context)
            }
        }
    }

    LaunchedEffect(dbVersion, keyword, selectedStatus) { reload() }

    Column(modifier = Modifier.fillMaxSize()) {
        if (!hasAccess) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "未开启系统通知使用权",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                ) {
                    Text("去授权")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it },
                placeholder = { Text("搜索应用/标题/内容") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            if (records.isNotEmpty()) {
                TextButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            dbHelper.deleteAll()
                            reload()
                        }
                    },
                ) {
                    Text("清空")
                }
            }
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(STATUS_FILTERS) { (statusValue, label) ->
                FilterChip(
                    selected = selectedStatus == statusValue,
                    onClick = { selectedStatus = statusValue },
                    label = { Text(label) },
                )
            }
        }

        if (records.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.captured_notify_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                items(records, key = { it.id }) { item ->
                    CapturedNotificationCard(
                        record = item,
                        timeText = timeFormat.format(Date(item.postTime)),
                        onCopyText = { copyPlainText(context, item) },
                        onCopyJson = { copyRecordJson(context, item) },
                        onLaunchApp = { launchTargetApp(context, item) },
                        onDelete = {
                            scope.launch(Dispatchers.IO) {
                                dbHelper.deleteById(item.id)
                                reload()
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun copyPlainText(context: Context, item: CapturedNotificationRecord) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val text =
        if (item.title.isNotBlank() && item.content.isNotBlank()) {
            "${item.title}\n${item.content}"
        } else {
            item.title.ifBlank { item.content }
        }
    cm.setPrimaryClip(ClipData.newPlainText(item.appName, text))
    Toast.makeText(context, "已复制内容", Toast.LENGTH_SHORT).show()
}

private fun copyRecordJson(context: Context, item: CapturedNotificationRecord) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val json =
        JSONObject().apply {
            put("appName", item.appName)
            put("packageName", item.packageName)
            put("title", item.title)
            put("content", item.content)
            put("uniqueId", item.uniqueId)
            put("notifyId", item.notifyId)
            put("status", item.status)
            put("postTime", item.postTime)
        }
    cm.setPrimaryClip(ClipData.newPlainText("${item.appName}.json", json.toString(2)))
    Toast.makeText(context, "已复制 JSON", Toast.LENGTH_SHORT).show()
}

private fun launchTargetApp(context: Context, item: CapturedNotificationRecord) {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(item.packageName)
    if (launchIntent != null) {
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
    } else {
        Toast.makeText(context, "无法启动 ${item.appName}", Toast.LENGTH_SHORT).show()
    }
}

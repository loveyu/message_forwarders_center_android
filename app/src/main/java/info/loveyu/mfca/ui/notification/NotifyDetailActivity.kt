@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.notification

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.notification.NotifyHistoryDbHelper
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.ui.component.MAX_CLIPBOARD_UTF8_BYTES
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.component.truncateUtf8Safely
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 通知详情页面，展示完整标题、正文、提取链接、元信息与原始数据。 */
class NotifyDetailActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recordId = intent.getLongExtra(EXTRA_RECORD_ID, -1)
        val initialMonospace = intent.getBooleanExtra(EXTRA_MONOSPACE, false)
        val initialExpandMeta = intent.getBooleanExtra(EXTRA_EXPAND_META, false)
        val initialExpandRaw = intent.getBooleanExtra(EXTRA_EXPAND_RAW, false)
        setContent {
            MfcaTheme {
                NotifyDetailScreen(
                    recordId = recordId,
                    initialMonospace = initialMonospace,
                    initialExpandMeta = initialExpandMeta,
                    initialExpandRaw = initialExpandRaw,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        const val EXTRA_RECORD_ID = "record_id"
        const val EXTRA_MONOSPACE = "monospace"
        const val EXTRA_EXPAND_META = "expand_meta"
        const val EXTRA_EXPAND_RAW = "expand_raw"

        fun start(context: Context, recordId: Long) {
            context.startActivity(
                Intent(context, NotifyDetailActivity::class.java).apply {
                    putExtra(EXTRA_RECORD_ID, recordId)
                },
            )
        }
    }
}

@Composable
private fun NotifyDetailScreen(
    recordId: Long,
    initialMonospace: Boolean = false,
    initialExpandMeta: Boolean = false,
    initialExpandRaw: Boolean = false,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { NotifyHistoryDbHelper.getInstance(context) }
    var record by remember { mutableStateOf<NotifyRecord?>(null) }
    var isLoading by remember(recordId) { mutableStateOf(recordId > 0) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isMonospace by remember(recordId, initialMonospace) { mutableStateOf(initialMonospace) }
    var showMoreInfo by remember(recordId, initialExpandMeta) { mutableStateOf(initialExpandMeta) }
    var showRawData by remember(recordId, initialExpandRaw) { mutableStateOf(initialExpandRaw) }

    LaunchedEffect(recordId) {
        if (recordId > 0) {
            record = withContext(Dispatchers.IO) { dbHelper.queryById(recordId) }
        }
        isLoading = false
    }

    val r = record
    if (r == null) {
        NotifyDetailEmptyScaffold(isLoading = isLoading, onBack = onBack)
        return
    }

    val urls = remember(r.content) { extractUrls(r.content) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("通知详情") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showDeleteDialog = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "删除")
                    }
                },
            )
        },
        bottomBar = {
            NotifyDetailBottomBar(
                onCopy = { copyTextSafely(context, "通知内容", r.content, "已复制内容") },
                onShare = { shareNotifyRecord(context, r) },
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NotifyHeaderCard(
                record = r,
                onOpenChannelSettings = {
                    NotificationSettingsNavigator.openChannelNotificationSettings(context, r.channel)
                },
            )
            NotifyContentCard(
                content = r.content,
                isMonospace = isMonospace,
                onToggleMonospace = { isMonospace = !isMonospace },
                onCopyContent = { copyTextSafely(context, "通知内容", r.content, "已复制内容") },
                onOpenUrl = { url -> openUrl(context, url) },
            )
            if (urls.isNotEmpty()) {
                NotifyLinksCard(
                    urls = urls,
                    onOpenUrl = { url -> openUrl(context, url) },
                    onCopyUrl = { url -> copyTextSafely(context, "通知链接", url, "已复制链接") },
                )
            }
            NotifyMetadataCard(
                record = r,
                expanded = showMoreInfo,
                onToggle = { showMoreInfo = !showMoreInfo },
                onOpenChannelSettings = {
                    NotificationSettingsNavigator.openChannelNotificationSettings(context, r.channel)
                },
            )
            if (!r.rawData.isNullOrBlank()) {
                NotifyRawDataCard(
                    rawData = r.rawData,
                    expanded = showRawData,
                    onToggle = { showRawData = !showRawData },
                    onCopyRawData = {
                        copyTextSafely(context, "原始数据", formatRawData(r.rawData), "已复制原始数据")
                    },
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showDeleteDialog) {
        NotifyDeleteConfirmDialog(
            onDismiss = { showDeleteDialog = false },
            onConfirm = {
                showDeleteDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) { dbHelper.deleteById(recordId) }
                    onBack()
                }
            },
        )
    }
}

private fun shareNotifyRecord(context: Context, record: NotifyRecord) {
    val rawShareText =
        when {
            record.title.isBlank() -> record.content
            record.content.isBlank() -> record.title
            else -> "${record.title}\n\n${record.content}"
        }
    val (clippedText, truncated) = truncateUtf8Safely(rawShareText, MAX_CLIPBOARD_UTF8_BYTES)
    val intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, record.title.take(200))
            putExtra(Intent.EXTRA_TEXT, clippedText)
        }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享通知"))
        if (truncated) {
            Toast.makeText(context, "内容过长，已截取前约 128KB 分享", Toast.LENGTH_SHORT).show()
        }
    }.onFailure {
        Toast.makeText(context, "无法分享通知内容", Toast.LENGTH_SHORT).show()
    }
}

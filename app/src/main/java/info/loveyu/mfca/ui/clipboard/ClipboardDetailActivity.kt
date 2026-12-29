@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.clipboard

import android.app.PendingIntent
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
import androidx.compose.material.icons.filled.Visibility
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
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.clipboard.ClipboardNotificationHelper
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.component.shareTextSafely
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 剪贴板记录详情页：展示类型与状态切换、语法高亮/可点击链接正文、提取链接与详细信息。 */
class ClipboardDetailActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recordId = intent.getLongExtra(EXTRA_RECORD_ID, -1)
        val initialMonospace = intent.getBooleanExtra(EXTRA_MONOSPACE, false)
        val initialFormatted = intent.getBooleanExtra(EXTRA_FORMATTED, true)
        val initialExpandMeta = intent.getBooleanExtra(EXTRA_EXPAND_META, false)
        setContent {
            MfcaTheme {
                ClipboardDetailScreen(
                    recordId = recordId,
                    initialMonospace = initialMonospace,
                    initialFormatted = initialFormatted,
                    initialExpandMeta = initialExpandMeta,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        const val EXTRA_RECORD_ID = "record_id"
        const val EXTRA_MONOSPACE = "monospace"
        const val EXTRA_FORMATTED = "formatted"
        const val EXTRA_EXPAND_META = "expand_meta"

        fun start(context: Context, recordId: Long) {
            context.startActivity(startIntent(context, recordId))
        }

        fun startIntent(context: Context, recordId: Long): Intent {
            return Intent(context, ClipboardDetailActivity::class.java).apply {
                // 为每条记录设置唯一 data URI，防止 PendingIntent 槽位取模碰撞时跨记录覆写 extras
                data = android.net.Uri.parse("flowgate://clipboard/record/$recordId")
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_RECORD_ID, recordId)
            }
        }
    }
}

@Composable
private fun ClipboardDetailScreen(
    recordId: Long,
    initialMonospace: Boolean,
    initialFormatted: Boolean,
    initialExpandMeta: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { ClipboardHistoryDbHelper.getInstance(context) }
    var record by remember { mutableStateOf<ClipboardRecord?>(null) }
    var isLoading by remember(recordId) { mutableStateOf(recordId > 0) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isMonospace by remember(recordId, initialMonospace) { mutableStateOf(initialMonospace) }
    var isFormattedView by remember(recordId, initialFormatted) { mutableStateOf(initialFormatted) }
    var showMetaExpanded by remember(recordId, initialExpandMeta) { mutableStateOf(initialExpandMeta) }

    LaunchedEffect(recordId) {
        if (recordId > 0) {
            record = withContext(Dispatchers.IO) { dbHelper.queryById(recordId) }
        }
        isLoading = false
    }

    val r = record
    if (r == null) {
        ClipboardDetailEmptyScaffold(isLoading = isLoading, onBack = onBack)
        return
    }

    val urls = remember(r.content) { extractUrls(r.content) }

    fun copyAndTouch(text: String) {
        copyTextSafely(context, "剪贴板历史", text, "已复制到剪贴板")
        scope.launch {
            val updated =
                withContext(Dispatchers.IO) {
                    dbHelper.insertOrUpdate(r.content, r.contentType)
                    dbHelper.queryById(r.id)
                }
            if (updated != null) record = updated
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("剪贴板详情", maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (ClipboardPreviewActivity.hasPreview(r.contentType)) {
                        IconButton(onClick = { ClipboardPreviewActivity.start(context, r.id) }) {
                            Icon(Icons.Default.Visibility, contentDescription = "预览")
                        }
                    }
                    IconButton(onClick = { showDeleteDialog = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "删除")
                    }
                },
            )
        },
        bottomBar = {
            ClipboardDetailBottomBar(
                onCopy = { copyAndTouch(r.content) },
                onShare = { shareTextSafely(context, text = r.content, chooserTitle = "分享剪贴板内容") },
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
            ClipboardDetailHeaderCard(
                record = r,
                onTogglePin = {
                    scope.launch {
                        val updated =
                            withContext(Dispatchers.IO) {
                                dbHelper.updatePinned(r.id, !r.pinned)
                                dbHelper.queryById(r.id)
                            }
                        if (updated != null) record = updated
                    }
                },
                onToggleNotification = {
                    scope.launch {
                        val (updated, pinFailed) =
                            withContext(Dispatchers.IO) {
                                var failed = false
                                if (r.notificationPinned) {
                                    r.notificationId?.let {
                                        ClipboardNotificationHelper.unpinNotification(context, it)
                                    }
                                    dbHelper.updateNotificationPinned(r.id, false, null)
                                } else {
                                    val notificationId = ClipboardNotificationHelper.getNotificationId(r.id)
                                    val pendingIntent =
                                        PendingIntent.getActivity(
                                            context,
                                            notificationId,
                                            ClipboardDetailActivity.startIntent(context, r.id),
                                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                        )
                                    if (ClipboardNotificationHelper.pinToNotification(context, r, pendingIntent)) {
                                        dbHelper.updateNotificationPinned(r.id, true, notificationId)
                                    } else {
                                        failed = true
                                    }
                                }
                                dbHelper.queryById(r.id) to failed
                            }
                        if (pinFailed) {
                            Toast.makeText(context, "固定失败，请检查通知权限", Toast.LENGTH_SHORT).show()
                        }
                        if (updated != null) record = updated
                    }
                },
            )

            ClipboardDetailContentCard(
                record = r,
                isMonospace = isMonospace,
                isFormattedView = isFormattedView,
                onToggleMonospace = { isMonospace = !isMonospace },
                onToggleFormattedView = { isFormattedView = !isFormattedView },
                onCopyContent = { text -> copyAndTouch(text) },
                onCopyCode = { code -> copyTextSafely(context, "剪贴板代码", code, "已复制代码") },
                onOpenUrl = { url -> openUrl(context, url) },
            )

            if (urls.isNotEmpty()) {
                ClipboardDetailLinksCard(
                    urls = urls,
                    onOpenUrl = { url -> openUrl(context, url) },
                    onCopyUrl = { url -> copyTextSafely(context, "剪贴板链接", url, "已复制链接") },
                )
            }

            ClipboardDetailMetaCard(
                record = r,
                expanded = showMetaExpanded,
                onToggle = { showMetaExpanded = !showMetaExpanded },
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showDeleteDialog) {
        ClipboardDetailDeleteDialog(
            record = r,
            onDismiss = { showDeleteDialog = false },
            onConfirm = {
                showDeleteDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        if (r.notificationPinned) {
                            r.notificationId?.let {
                                ClipboardNotificationHelper.unpinNotification(context, it)
                            }
                        }
                        dbHelper.deleteById(r.id)
                    }
                    onBack()
                }
            },
        )
    }
}

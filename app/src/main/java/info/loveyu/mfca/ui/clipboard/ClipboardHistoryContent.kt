@file:OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)

package info.loveyu.mfca.ui.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.ui.clipboard.ClipboardDetailActivity
import info.loveyu.mfca.ui.clipboard.ClipboardPreviewActivity
import info.loveyu.mfca.clipboard.ClipboardNotificationHelper
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.LinkPickerSheet
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.notification.FloatingSearchBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ClipboardHistoryContent(
    onBack: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(),
    refreshTrigger: Int = 0,
    cleanByTimeTrigger: Int = 0,
    cleanPasswordsTrigger: Int = 0,
    cleanVerificationCodesTrigger: Int = 0,
    onCleanTriggerConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var records by remember { mutableStateOf<List<ClipboardRecord>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var totalCount by remember { mutableStateOf(0) }
    var searchKeyword by remember { mutableStateOf("") }
    var linkPickerUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var showTimeCleanDialog by remember { mutableStateOf(false) }
    var showPasswordCleanDialog by remember { mutableStateOf(false) }
    var showVerificationCodeCleanDialog by remember { mutableStateOf(false) }
    var pendingDeleteRecord by remember { mutableStateOf<ClipboardRecord?>(null) }
    var loadJob by remember { mutableStateOf<Job?>(null) }

    val dbHelper = remember { ClipboardHistoryDbHelper.getInstance(context) }

    fun loadRecords() {
        val kw = searchKeyword.ifBlank { null }
        loadJob?.cancel()
        loadJob = scope.launch {
            val (result, count) = withContext(Dispatchers.IO) {
                val list = dbHelper.query(keyword = kw, limit = 200)
                val total = dbHelper.count(keyword = kw)
                list to total
            }
            records = result
            totalCount = count
            isLoading = false
        }
    }

    fun copyRecord(record: ClipboardRecord) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Clipboard History", record.content)
        )
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            dbHelper.insertOrUpdate(record.content, record.contentType)
        }
    }

    val dbVersion by ClipboardHistoryDbHelper.changeVersion.collectAsState()
    LaunchedEffect(dbVersion) {
        if (dbVersion > 0) loadRecords()
    }

    LifecycleResumeEffect(Unit) {
        loadRecords()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { searchKeyword }
            .drop(1)
            .debounce(300)
            .distinctUntilChanged()
            .collect { loadRecords() }
    }

    LaunchedEffect(refreshTrigger) {
        if (refreshTrigger > 0) {
            listState.scrollToItem(0)
            loadRecords()
        }
    }

    LaunchedEffect(cleanByTimeTrigger) {
        if (cleanByTimeTrigger > 0) {
            showTimeCleanDialog = true
            onCleanTriggerConsumed()
        }
    }
    LaunchedEffect(cleanPasswordsTrigger) {
        if (cleanPasswordsTrigger > 0) {
            showPasswordCleanDialog = true
            onCleanTriggerConsumed()
        }
    }
    LaunchedEffect(cleanVerificationCodesTrigger) {
        if (cleanVerificationCodesTrigger > 0) {
            showVerificationCodeCleanDialog = true
            onCleanTriggerConsumed()
        }
    }

    var showSearchBar by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (searchKeyword.isNotBlank() && totalCount > 0) {
                Text(
                    text = "共 $totalCount 条记录",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (records.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "暂无剪贴板记录",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(
                        start = 8.dp, top = 6.dp, end = 8.dp,
                        bottom = if (showSearchBar) 76.dp else 6.dp
                    )
                ) {
                    itemsIndexed(
                        items = records,
                        key = { _, record -> record.id }
                    ) { _, record ->
                        val urls = remember(record.content) { extractUrls(record.content) }
                        val isPureUrl = remember(record.content) { isSingleUrl(record.content) }
                        ClipboardRecordCard(
                            record = record,
                            urls = urls,
                            isPureUrl = isPureUrl,
                            onCopy = { copyRecord(record) },
                            onOpenDetail = {
                                ClipboardDetailActivity.start(context, record.id)
                            },
                            onOpenPreview = {
                                ClipboardPreviewActivity.start(context, record.id)
                            },
                            onTogglePin = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        dbHelper.updatePinned(record.id, !record.pinned)
                                    }
                                    loadRecords()
                                }
                            },
                            onOpenLink = {
                                when {
                                    urls.isEmpty() -> {}
                                    urls.size == 1 -> openUrl(context, urls.first())
                                    else -> linkPickerUrls = urls
                                }
                            },
                            onDelete = { pendingDeleteRecord = record },
                            onClick = {
                                if (isPureUrl && urls.size == 1) {
                                    openUrl(context, urls.first())
                                } else {
                                    ClipboardDetailActivity.start(context, record.id)
                                }
                            }
                        )
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 16.dp)
        ) {
            FloatingSearchBar(
                visible = showSearchBar,
                keyword = searchKeyword,
                onKeywordChange = { searchKeyword = it },
                onRequestShow = { showSearchBar = true },
                onRequestHide = {
                    showSearchBar = false
                    searchKeyword = ""
                },
                placeholder = "搜索内容..."
            )
        }
    }

    if (linkPickerUrls.isNotEmpty()) {
        LinkPickerSheet(
            urls = linkPickerUrls,
            onUrlClick = { url ->
                linkPickerUrls = emptyList()
                openUrl(context, url)
            },
            onDismiss = { linkPickerUrls = emptyList() }
        )
    }

    pendingDeleteRecord?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteRecord = null },
            title = { Text("确认删除") },
            text = { Text("确定要删除这条剪贴板历史记录吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteRecord = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                if (target.notificationPinned) {
                                    target.notificationId?.let { nid ->
                                        ClipboardNotificationHelper.unpinNotification(context, nid)
                                    }
                                }
                                dbHelper.deleteById(target.id)
                            }
                            loadRecords()
                        }
                    }
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteRecord = null }) {
                    Text("取消")
                }
            },
        )
    }

    if (showTimeCleanDialog) {
        TimeCleanDialog(
            dbHelper = dbHelper,
            scope = scope,
            onDismiss = { showTimeCleanDialog = false },
            onDeleted = { deleted ->
                Toast.makeText(context, "已清理 $deleted 条记录", Toast.LENGTH_SHORT).show()
                loadRecords()
            }
        )
    }
    if (showPasswordCleanDialog) {
        PasswordCleanDialog(
            dbHelper = dbHelper,
            scope = scope,
            onDismiss = { showPasswordCleanDialog = false },
            onDeleted = { deleted ->
                Toast.makeText(context, "已清理 $deleted 条记录", Toast.LENGTH_SHORT).show()
                loadRecords()
            }
        )
    }
    if (showVerificationCodeCleanDialog) {
        VerificationCodeCleanDialog(
            dbHelper = dbHelper,
            scope = scope,
            onDismiss = { showVerificationCodeCleanDialog = false },
            onDeleted = { deleted ->
                Toast.makeText(context, "已清理 $deleted 条记录", Toast.LENGTH_SHORT).show()
                loadRecords()
            }
        )
    }
}

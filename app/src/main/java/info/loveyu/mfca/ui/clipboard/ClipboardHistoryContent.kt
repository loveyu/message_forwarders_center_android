@file:OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)

package info.loveyu.mfca.ui.clipboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.component.shareTextSafely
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
    onCleanTriggerConsumed: () -> Unit = {},
    requestedFilter: String? = null,
    onConsumeRequestedFilter: () -> Unit = {},
    requestedQuery: String? = null,
    onConsumeRequestedQuery: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val dbHelper = remember { ClipboardHistoryDbHelper.getInstance(context) }

    var records by remember { mutableStateOf<List<ClipboardRecord>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var totalCount by remember { mutableIntStateOf(0) }
    var pinnedCount by remember { mutableIntStateOf(0) }
    var typeCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var selectedFilter by remember { mutableStateOf(ClipboardFilter.ALL) }
    var searchKeyword by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var linkPickerUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var showTimeCleanDialog by remember { mutableStateOf(false) }
    var showPasswordCleanDialog by remember { mutableStateOf(false) }
    var showVerificationCodeCleanDialog by remember { mutableStateOf(false) }
    var pendingDeleteRecord by remember { mutableStateOf<ClipboardRecord?>(null) }
    var loadJob by remember { mutableStateOf<Job?>(null) }

    fun loadRecords() {
        val kw = searchKeyword.ifBlank { null }
        val filter = selectedFilter
        loadJob?.cancel()
        loadJob =
            scope.launch {
                val loaded =
                    withContext(Dispatchers.IO) {
                        val list =
                            dbHelper.query(
                                keyword = kw,
                                contentType = filter.contentTypeParam,
                                pinnedOnly = filter == ClipboardFilter.PINNED,
                                limit = 200,
                                previewOnly = true,
                            )
                        val total = dbHelper.count()
                        val types = dbHelper.countByContentType()
                        val pinned = dbHelper.countPinned()
                        ClipboardListSnapshot(list, total, types, pinned)
                    }
                records = loaded.records
                totalCount = loaded.totalCount
                typeCounts = loaded.typeCounts
                pinnedCount = loaded.pinnedCount
                isLoading = false
            }
    }

    fun copyOrShareRecord(record: ClipboardRecord, share: Boolean) {
        scope.launch {
            val full = withContext(Dispatchers.IO) { dbHelper.queryById(record.id) } ?: record
            if (share) {
                shareTextSafely(context, full.content, chooserTitle = "分享剪贴板内容")
            } else {
                copyTextSafely(context, "Clipboard History", full.content, "已复制")
                withContext(Dispatchers.IO) {
                    dbHelper.insertOrUpdate(full.content, full.contentType)
                }
            }
        }
    }

    LaunchedEffect(requestedFilter) {
        val parsed = ClipboardFilter.parseOrNull(requestedFilter) ?: return@LaunchedEffect
        selectedFilter = parsed
        onConsumeRequestedFilter()
    }
    LaunchedEffect(requestedQuery) {
        val q = requestedQuery ?: return@LaunchedEffect
        searchKeyword = q
        showSearchBar = q.isNotBlank()
        onConsumeRequestedQuery()
    }

    var hasResumedOnce by remember { mutableStateOf(false) }
    val dbVersion by ClipboardHistoryDbHelper.changeVersion.collectAsState()
    LaunchedEffect(dbVersion) { if (dbVersion > 0) loadRecords() }
    LaunchedEffect(selectedFilter) { loadRecords() }
    LifecycleResumeEffect(Unit) {
        if (hasResumedOnce) {
            loadRecords()
        } else {
            hasResumedOnce = true
        }
        onPauseOrDispose {}
    }
    LaunchedEffect(Unit) {
        snapshotFlow { searchKeyword }.drop(1).debounce(300).distinctUntilChanged().collect { loadRecords() }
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

    val hasActiveFilter = selectedFilter != ClipboardFilter.ALL || searchKeyword.isNotBlank()

    Box(modifier = Modifier.fillMaxSize().padding(contentPadding).consumeWindowInsets(contentPadding)) {
        Column(modifier = Modifier.fillMaxSize()) {
            ClipboardHistoryFilterBar(
                selectedFilter = selectedFilter,
                typeCounts = typeCounts,
                pinnedCount = pinnedCount,
                totalCount = totalCount,
                searchKeyword = searchKeyword,
                onSelectFilter = { selectedFilter = it },
                onClearSearch = {
                    searchKeyword = ""
                    showSearchBar = false
                },
            )
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (records.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = if (hasActiveFilter) "没有符合条件的剪贴板记录" else "暂无剪贴板记录",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (hasActiveFilter) {
                            OutlinedButton(
                                onClick = {
                                    selectedFilter = ClipboardFilter.ALL
                                    searchKeyword = ""
                                    showSearchBar = false
                                },
                            ) {
                                Text("清除筛选")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 84.dp),
                ) {
                    itemsIndexed(items = records, key = { _, r -> r.id }) { _, record ->
                        val urls = remember(record.content) { extractUrls(record.content) }
                        val isPureUrl = remember(record.content) { isSingleUrl(record.content) }
                        ClipboardRecordCard(
                            record = record,
                            urls = urls,
                            isPureUrl = isPureUrl,
                            onCopy = { copyOrShareRecord(record, share = false) },
                            onShare = { copyOrShareRecord(record, share = true) },
                            onOpenDetail = { ClipboardDetailActivity.start(context, record.id) },
                            onOpenPreview = { ClipboardPreviewActivity.start(context, record.id) },
                            onTogglePin = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        dbHelper.updatePinned(record.id, !record.pinned)
                                    }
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
                            onClick = { ClipboardDetailActivity.start(context, record.id) },
                        )
                    }
                }
            }
        }
        FloatingSearchBar(
            visible = showSearchBar,
            keyword = searchKeyword,
            onKeywordChange = { searchKeyword = it },
            onRequestShow = { showSearchBar = true },
            onRequestHide = {
                showSearchBar = false
                searchKeyword = ""
            },
            placeholder = "搜索内容...",
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    ClipboardHistoryOverlays(
        context = context,
        dbHelper = dbHelper,
        scope = scope,
        linkPickerUrls = linkPickerUrls,
        pendingDeleteRecord = pendingDeleteRecord,
        showTimeCleanDialog = showTimeCleanDialog,
        showPasswordCleanDialog = showPasswordCleanDialog,
        showVerificationCodeCleanDialog = showVerificationCodeCleanDialog,
        onDismissLinks = { linkPickerUrls = emptyList() },
        onDismissDelete = { pendingDeleteRecord = null },
        onDismissTimeClean = { showTimeCleanDialog = false },
        onDismissPasswordClean = { showPasswordCleanDialog = false },
        onDismissVerificationClean = { showVerificationCodeCleanDialog = false },
    )
}

private data class ClipboardListSnapshot(
    val records: List<ClipboardRecord>,
    val totalCount: Int,
    val typeCounts: Map<String, Int>,
    val pinnedCount: Int,
)

package info.loveyu.mfca.ui.notification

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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import info.loveyu.mfca.notification.NotifyHistoryDbHelper
import info.loveyu.mfca.notification.NotifyHistoryDbHelper.Companion.changeVersion
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.notification.TimeRange
import info.loveyu.mfca.ui.component.LinkPickerSheet
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.openUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@OptIn(FlowPreview::class)
@Composable
fun NotifyHistoryContent(
    highlightNotifyId: Int? = null,
    contentPadding: PaddingValues = PaddingValues(),
    refreshTrigger: Int = 0,
    showFilterSheet: Boolean = false,
    onDismissFilterSheet: () -> Unit = {},
    showClearDialog: Boolean = false,
    onDismissClearDialog: () -> Unit = {},
    onActiveFilterCountChange: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var records by remember { mutableStateOf<List<NotifyRecord>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var totalCount by remember { mutableIntStateOf(0) }
    var searchKeyword by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var selectedSourceRule by remember { mutableStateOf<String?>(null) }
    var selectedOutputName by remember { mutableStateOf<String?>(null) }
    var selectedTimeRange by remember { mutableStateOf(TimeRange.ALL) }
    var sourceRuleOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    var outputNameOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    var highlightId by remember { mutableStateOf<Long?>(null) }
    var linkPickerUrls by remember { mutableStateOf<List<String>>(emptyList()) }

    val dbHelper = remember { NotifyHistoryDbHelper.getInstance(context) }
    var loadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val activeFilterCount =
        (if (selectedSourceRule != null) 1 else 0) +
            (if (selectedOutputName != null) 1 else 0) +
            (if (selectedTimeRange != TimeRange.ALL) 1 else 0)
    val hasAnyFilterOrSearch = activeFilterCount > 0 || searchKeyword.isNotBlank()

    LaunchedEffect(activeFilterCount) { onActiveFilterCountChange(activeFilterCount) }

    var filterOptionsLoaded by remember { mutableStateOf(false) }

    fun loadRecords(refreshFilterOptions: Boolean = false) {
        val kw = searchKeyword.ifBlank { null }
        val rule = selectedSourceRule
        val output = selectedOutputName
        val range = selectedTimeRange
        val shouldLoadOptions = refreshFilterOptions || !filterOptionsLoaded
        loadJob?.cancel()
        loadJob = scope.launch {
            val loaded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val result =
                    dbHelper.query(
                        keyword = kw,
                        sourceRule = rule,
                        outputName = output,
                        timeRange = range,
                        limit = 200,
                        includeRawData = false,
                    )
                val count =
                    dbHelper.count(
                        keyword = kw,
                        sourceRule = rule,
                        outputName = output,
                        timeRange = range,
                    )
                val rules = if (shouldLoadOptions) dbHelper.getDistinctSourceRules() else null
                val outputs = if (shouldLoadOptions) dbHelper.getDistinctOutputNames() else null
                listOf(result, count, rules, outputs)
            }
            @Suppress("UNCHECKED_CAST")
            records = loaded[0] as List<NotifyRecord>
            totalCount = loaded[1] as Int
            if (shouldLoadOptions) {
                @Suppress("UNCHECKED_CAST")
                sourceRuleOptions = loaded[2] as List<String>
                @Suppress("UNCHECKED_CAST")
                outputNameOptions = loaded[3] as List<String>
                filterOptionsLoaded = true
            }
            isLoading = false
        }
    }

    var hasResumedOnce by remember { mutableStateOf(false) }
    LaunchedEffect(selectedSourceRule, selectedOutputName, selectedTimeRange) {
        loadRecords(refreshFilterOptions = false)
    }
    val dbVersion by changeVersion.collectAsState()
    LaunchedEffect(dbVersion) {
        if (dbVersion > 0) loadRecords(refreshFilterOptions = true)
    }
    LifecycleResumeEffect(Unit) {
        if (hasResumedOnce) {
            loadRecords(refreshFilterOptions = true)
        } else {
            hasResumedOnce = true
        }
        onPauseOrDispose {}
    }
    LaunchedEffect(Unit) {
        snapshotFlow { searchKeyword }
            .drop(1)
            .debounce(300)
            .distinctUntilChanged()
            .collect { loadRecords(refreshFilterOptions = false) }
    }
    LaunchedEffect(highlightNotifyId) {
        if (highlightNotifyId != null) {
            val (position, record) = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val pos = dbHelper.getPositionByNotifyId(highlightNotifyId)
                val rec = if (pos >= 0) dbHelper.queryByNotifyId(highlightNotifyId) else null
                pos to rec
            }
            if (position >= 0) {
                delay(300)
                listState.animateScrollToItem(position)
                if (record != null) {
                    highlightId = record.id
                    delay(2000)
                    highlightId = null
                }
            }
        }
    }
    LaunchedEffect(refreshTrigger) {
        if (refreshTrigger > 0) {
            listState.scrollToItem(0)
            loadRecords(refreshFilterOptions = true)
        }
    }

    val activeFilterItems =
        remember(searchKeyword, selectedTimeRange, selectedSourceRule, selectedOutputName) {
            buildList {
                if (searchKeyword.isNotBlank()) {
                    add(
                        ActiveFilterItem("kw", "搜索: $searchKeyword") {
                            searchKeyword = ""
                            showSearchBar = false
                        },
                    )
                }
                if (selectedTimeRange != TimeRange.ALL) {
                    add(
                        ActiveFilterItem("time", selectedTimeRange.label) {
                            selectedTimeRange = TimeRange.ALL
                        },
                    )
                }
                selectedSourceRule?.let { rule ->
                    add(
                        ActiveFilterItem("rule", "规则: $rule") {
                            selectedSourceRule = null
                        },
                    )
                }
                selectedOutputName?.let { output ->
                    add(
                        ActiveFilterItem("output", "输出: $output") {
                            selectedOutputName = null
                        },
                    )
                }
            }
        }

    Box(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        Column(modifier = Modifier.fillMaxSize()) {
            ActiveFilterBar(
                items = activeFilterItems,
                totalCount = totalCount,
                onResetAll = {
                    searchKeyword = ""
                    showSearchBar = false
                    selectedTimeRange = TimeRange.ALL
                    selectedSourceRule = null
                    selectedOutputName = null
                },
            )

            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (records.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (hasAnyFilterOrSearch) "没有符合条件的通知记录" else "暂无通知记录",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 84.dp),
                ) {
                    itemsIndexed(items = records, key = { _, record -> record.id }) { _, record ->
                        val isHighlighted = record.id == highlightId
                        val urls = remember(record.content) { extractUrls(record.content) }
                        NotifyRecordCard(
                            record = record,
                            urls = urls,
                            isHighlighted = isHighlighted,
                            onCopy = {
                                val clipboard =
                                    context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("通知内容", record.content))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            },
                            onClick = { NotifyDetailActivity.start(context, record.id) },
                            onOpenLink = {
                                if (urls.isEmpty()) {
                                    NotifyDetailActivity.start(context, record.id)
                                } else if (urls.size == 1) {
                                    openUrl(context, urls.first())
                                } else {
                                    linkPickerUrls = urls
                                }
                            },
                            onFilterByRule = { selectedSourceRule = it },
                            onFilterByOutput = { selectedOutputName = it },
                            onDelete = {
                                scope.launch(Dispatchers.IO) { dbHelper.deleteById(record.id) }
                            },
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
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
                placeholder = "搜索标题、内容...",
            )
        }
    }

    if (showFilterSheet) {
        NotifyFilterBottomSheet(
            sourceRuleOptions = sourceRuleOptions,
            selectedSourceRule = selectedSourceRule,
            onSourceRuleSelect = { selectedSourceRule = it },
            outputNameOptions = outputNameOptions,
            selectedOutputName = selectedOutputName,
            onOutputNameSelect = { selectedOutputName = it },
            selectedTimeRange = selectedTimeRange,
            onTimeRangeSelect = { selectedTimeRange = it },
            onReset = {
                selectedTimeRange = TimeRange.ALL
                selectedSourceRule = null
                selectedOutputName = null
            },
            onDismiss = onDismissFilterSheet,
        )
    }

    if (linkPickerUrls.isNotEmpty()) {
        LinkPickerSheet(
            urls = linkPickerUrls,
            onUrlClick = { url ->
                linkPickerUrls = emptyList()
                openUrl(context, url)
            },
            onDismiss = { linkPickerUrls = emptyList() },
        )
    }

    if (showClearDialog) {
        ClearNotifyHistoryDialog(
            hasActiveFilter = hasAnyFilterOrSearch,
            count = totalCount,
            onConfirm = {
                val kw = searchKeyword.ifBlank { null }
                val rule = selectedSourceRule
                val output = selectedOutputName
                val range = selectedTimeRange
                scope.launch(Dispatchers.IO) {
                    dbHelper.deleteFiltered(
                        keyword = kw,
                        sourceRule = rule,
                        outputName = output,
                        timeRange = range,
                    )
                    launch(Dispatchers.Main) {
                        onDismissClearDialog()
                        loadRecords(refreshFilterOptions = true)
                    }
                }
            },
            onDismiss = onDismissClearDialog,
        )
    }
}

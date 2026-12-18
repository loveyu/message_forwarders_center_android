@file:OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)

package info.loveyu.mfca.ui.notification

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import info.loveyu.mfca.R
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.notification.CapturedNotificationDbHelper
import info.loveyu.mfca.notification.CapturedNotificationRecord
import info.loveyu.mfca.notification.TimeRange
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 捕获通知独立页面：查看系统监听捕获的通知历史、按状态/应用/时间筛选，并支持快捷跳转到目标应用的系统通知设置。
 */
class CapturedNotificationsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MfcaTheme {
                CapturedNotificationsScreen(onBack = { finish() })
            }
        }
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, CapturedNotificationsActivity::class.java))
        }
    }
}

@Composable
private fun CapturedNotificationsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { CapturedNotificationDbHelper.getInstance(context) }
    val dbVersion by CapturedNotificationDbHelper.changeVersion.collectAsState()
    var loadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    var records by remember { mutableStateOf<List<CapturedNotificationRecord>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var totalCount by remember { mutableIntStateOf(0) }
    var keyword by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var selectedStatus by remember { mutableStateOf<String?>(null) }
    var selectedPackage by remember { mutableStateOf<String?>(null) }
    var selectedTimeRange by remember { mutableStateOf(TimeRange.ALL) }
    var appOptions by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var hasAccess by remember { mutableStateOf(NotificationCaptureService.isNotificationAccessEnabled(context)) }
    var showMenu by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var detailRecord by remember { mutableStateOf<CapturedNotificationRecord?>(null) }

    val activeFilterCount =
        (if (selectedStatus != null) 1 else 0) +
            (if (selectedPackage != null) 1 else 0) +
            (if (selectedTimeRange != TimeRange.ALL) 1 else 0)
    val hasAnyFilterOrSearch = activeFilterCount > 0 || keyword.isNotBlank()

    fun reload() {
        val kw = keyword.ifBlank { null }
        val status = selectedStatus
        val pkg = selectedPackage
        val range = selectedTimeRange
        loadJob?.cancel()
        loadJob = scope.launch {
            val loaded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val list =
                    dbHelper.query(
                        keyword = kw,
                        status = status,
                        packageName = pkg,
                        timeRange = range,
                        limit = 200,
                    )
                val count =
                    dbHelper.count(
                        keyword = kw,
                        status = status,
                        packageName = pkg,
                        timeRange = range,
                    )
                val apps = dbHelper.getDistinctApps()
                Triple(list, count, apps)
            }
            records = loaded.first
            totalCount = loaded.second
            appOptions = loaded.third
            hasAccess = NotificationCaptureService.isNotificationAccessEnabled(context)
            isLoading = false
        }
    }

    LaunchedEffect(dbVersion, selectedStatus, selectedPackage, selectedTimeRange) { reload() }
    LifecycleResumeEffect(Unit) {
        reload()
        onPauseOrDispose {}
    }
    LaunchedEffect(Unit) {
        snapshotFlow { keyword }
            .drop(1)
            .debounce(300)
            .distinctUntilChanged()
            .collect { reload() }
    }

    val selectedAppLabel =
        remember(selectedPackage, appOptions) {
            selectedPackage?.let { pkg -> appOptions.firstOrNull { it.first == pkg }?.second ?: pkg }
        }

    val activeFilterItems =
        remember(keyword, selectedTimeRange, selectedStatus, selectedPackage, selectedAppLabel) {
            buildList {
                if (keyword.isNotBlank()) {
                    add(
                        ActiveFilterItem("kw", "搜索: $keyword") {
                            keyword = ""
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
                selectedStatus?.let { status ->
                    add(
                        ActiveFilterItem("status", "状态: ${capturedStatusLabel(status)}") {
                            selectedStatus = null
                        },
                    )
                }
                if (selectedPackage != null && selectedAppLabel != null) {
                    add(
                        ActiveFilterItem("app", "应用: $selectedAppLabel") {
                            selectedPackage = null
                        },
                    )
                }
            }
        }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.notify_tab_captured)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showFilterSheet = true }) {
                        BadgedBox(
                            badge = {
                                if (activeFilterCount > 0) {
                                    Badge { Text(activeFilterCount.toString()) }
                                }
                            },
                        ) {
                            Icon(Icons.Default.FilterList, contentDescription = "筛选")
                        }
                    }
                    IconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多")
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("通知读取与屏蔽设置") },
                            onClick = {
                                showMenu = false
                                NotificationSettingsNavigator.openNotificationListenerSettings(context)
                            },
                            leadingIcon = {
                                Icon(Icons.Default.NotificationsActive, contentDescription = null)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("本应用通知设置") },
                            onClick = {
                                showMenu = false
                                NotificationSettingsNavigator.openAppNotificationSettings(context)
                            },
                            leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("清空当前记录", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                showMenu = false
                                showClearDialog = true
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.DeleteSweep,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (!hasAccess) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "未开启系统通知使用权，无法捕获通知",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    NotificationSettingsNavigator.openNotificationListenerSettings(context)
                                },
                            ) {
                                Text("去授权")
                            }
                        }
                    }
                }

                ActiveFilterBar(
                    items = activeFilterItems,
                    totalCount = totalCount,
                    onResetAll = {
                        keyword = ""
                        showSearchBar = false
                        selectedTimeRange = TimeRange.ALL
                        selectedStatus = null
                        selectedPackage = null
                    },
                )

                if (isLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (records.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text =
                                if (hasAnyFilterOrSearch) {
                                    "没有符合条件的捕获通知"
                                } else {
                                    stringResource(R.string.captured_notify_empty)
                                },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 84.dp),
                    ) {
                        items(records, key = { it.id }) { item ->
                            CapturedNotificationCard(
                                record = item,
                                onClick = { detailRecord = item },
                                onCopyText = { copyPlainText(context, item) },
                                onCopyJson = { copyRecordJson(context, item) },
                                onLaunchApp = { launchTargetApp(context, item) },
                                onOpenAppSettings = {
                                    NotificationSettingsNavigator.openAppNotificationSettings(
                                        context,
                                        item.packageName,
                                    )
                                },
                                onFilterByApp = { selectedPackage = item.packageName },
                                onDelete = {
                                    scope.launch(Dispatchers.IO) { dbHelper.deleteById(item.id) }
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
                    keyword = keyword,
                    onKeywordChange = { keyword = it },
                    onRequestShow = { showSearchBar = true },
                    onRequestHide = {
                        showSearchBar = false
                        keyword = ""
                    },
                    placeholder = "搜索应用、标题、内容...",
                )
            }
        }
    }

    if (showFilterSheet) {
        CapturedFilterBottomSheet(
            selectedStatus = selectedStatus,
            onStatusSelect = { selectedStatus = it },
            appOptions = appOptions,
            selectedPackage = selectedPackage,
            onPackageSelect = { selectedPackage = it },
            selectedTimeRange = selectedTimeRange,
            onTimeRangeSelect = { selectedTimeRange = it },
            onReset = {
                selectedStatus = null
                selectedPackage = null
                selectedTimeRange = TimeRange.ALL
            },
            onDismiss = { showFilterSheet = false },
        )
    }

    detailRecord?.let { record ->
        CapturedDetailBottomSheet(
            record = record,
            onCopyText = { copyPlainText(context, record) },
            onCopyJson = { copyRecordJson(context, record) },
            onLaunchApp = { launchTargetApp(context, record) },
            onOpenAppSettings = {
                NotificationSettingsNavigator.openAppNotificationSettings(context, record.packageName)
            },
            onFilterByApp = {
                selectedPackage = record.packageName
                detailRecord = null
            },
            onDelete = {
                detailRecord = null
                scope.launch(Dispatchers.IO) { dbHelper.deleteById(record.id) }
            },
            onDismiss = { detailRecord = null },
        )
    }

    if (showClearDialog) {
        ClearNotifyHistoryDialog(
            hasActiveFilter = hasAnyFilterOrSearch,
            count = totalCount,
            onConfirm = {
                val kw = keyword.ifBlank { null }
                val status = selectedStatus
                val pkg = selectedPackage
                val range = selectedTimeRange
                scope.launch(Dispatchers.IO) {
                    dbHelper.deleteFiltered(
                        keyword = kw,
                        status = status,
                        packageName = pkg,
                        timeRange = range,
                    )
                    launch(Dispatchers.Main) { showClearDialog = false }
                }
            },
            onDismiss = { showClearDialog = false },
        )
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

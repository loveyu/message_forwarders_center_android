@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import info.loveyu.mfca.tools.AppCheckRunResult
import info.loveyu.mfca.tools.AppCheckTarget
import info.loveyu.mfca.tools.AppRuntimeCheckTool
import info.loveyu.mfca.tools.ToolExportFormat
import info.loveyu.mfca.tools.ToolExportFormatter
import info.loveyu.mfca.tools.ToolItemCopyFormatter
import info.loveyu.mfca.ui.notification.NotificationSettingsNavigator
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AppCheckToolScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var runResult by remember { mutableStateOf<AppCheckRunResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var editingTarget by remember { mutableStateOf<AppCheckTarget?>(null) }
    var pendingDeleteTarget by remember { mutableStateOf<AppCheckTarget?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var copySheet by remember { mutableStateOf<Pair<String, List<ToolExportFormat>>?>(null) }
    var hideSystemApps by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }

    fun executeCheck() {
        if (loading) return
        scope.launch {
            loading = true
            runResult = withContext(Dispatchers.IO) { AppRuntimeCheckTool.runChecks(context, includeDisabled = true) }
            loading = false
        }
    }

    LaunchedEffect(Unit) { executeCheck() }

    val existingPackages = remember(runResult) { runResult?.results.orEmpty().map { it.target.packageName }.toSet() }
    val allOngoing = runResult?.ongoingApps.orEmpty()
    val hiddenSystemCount = allOngoing.count { it.systemApp }
    val q = query.trim().lowercase()
    val visibleOngoing =
        remember(allOngoing, hideSystemApps, q) {
            allOngoing.filter { app ->
                (!hideSystemApps || !app.systemApp) &&
                    (q.isEmpty() || app.appName.lowercase().contains(q) || app.packageName.lowercase().contains(q))
            }
        }
    val hasActiveFilter = query.isNotBlank() || !hideSystemApps

    if (showEditor) {
        AppCheckEditorScreen(
            initial = editingTarget,
            onDismiss = { showEditor = false },
            onSave = { saved ->
                showEditor = false
                scope.launch {
                    val err =
                        withContext(Dispatchers.IO) {
                            runCatching { AppRuntimeCheckTool.upsertTarget(context, saved) }.exceptionOrNull()
                        }
                    if (err != null) {
                        Toast.makeText(context, err.message ?: "保存失败", Toast.LENGTH_SHORT).show()
                    } else {
                        executeCheck()
                    }
                }
            },
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("程序运行状态")
                        runResult?.let {
                            Text(
                                text = "清单 ${it.results.size} · 常驻 ${visibleOngoing.size}/${allOngoing.size} · ${formatToolTime(it.checkedAtMs)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        bottomBar = {
            ToolBottomActionBar {
                OutlinedButton(
                    onClick = { showFilterSheet = true },
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (hasActiveFilter) "筛选*" else "筛选")
                }
                ToolExportIconButton(
                    enabled = runResult != null && (runResult!!.results.isNotEmpty() || visibleOngoing.isNotEmpty()),
                    onClick = {
                        runResult?.let { run ->
                            copySheet =
                                "导出程序状态报告" to ToolExportFormatter.buildAppCheckExports(run, visibleOngoing)
                        }
                    },
                )
                OutlinedButton(
                    onClick = {
                        editingTarget = null
                        showEditor = true
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) { Text("新增") }
                Button(
                    onClick = { executeCheck() },
                    enabled = !loading,
                    modifier = Modifier.weight(1f),
                ) {
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("执行检查")
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (runResult != null && !runResult!!.notificationAccessEnabled) {
                item {
                    PermissionHintBanner(
                        text = "未开启通知使用权，无法检测常驻前台通知（仍可检测安装/强停/文件/端口）",
                        onGrant = { NotificationSettingsNavigator.openNotificationListenerSettings(context) },
                    )
                }
            }
            val results = runResult?.results.orEmpty()
            if (results.isEmpty() && !loading) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "暂无检查项。点击底部「新增」自定义监控，或从下方常驻应用中一键加入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }
            items(results, key = { it.target.id }) { item ->
                AppCheckResultCard(
                    item = item,
                    onClick = {
                        copySheet = "复制 ${item.target.name}" to ToolItemCopyFormatter.buildAppCheckResultCopies(item)
                    },
                    onEdit = {
                        editingTarget = item.target
                        showEditor = true
                    },
                    onDelete = { pendingDeleteTarget = item.target },
                )
            }
            if (visibleOngoing.isNotEmpty()) {
                item {
                    Text(
                        text = "当前常驻应用 (${visibleOngoing.size}/${allOngoing.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                items(visibleOngoing, key = { "ongoing-${it.packageName}" }) { app ->
                    OngoingAppCard(
                        item = app,
                        alreadyAdded = app.packageName in existingPackages,
                        onClick = {
                            copySheet = "复制 ${app.appName}" to ToolItemCopyFormatter.buildOngoingAppCopies(app)
                        },
                        onAdd = {
                            scope.launch {
                                val err =
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            AppRuntimeCheckTool.upsertTarget(
                                                context,
                                                AppCheckTarget(
                                                    id = UUID.randomUUID().toString(),
                                                    name = app.appName,
                                                    packageName = app.packageName,
                                                    checkNotification = true,
                                                ),
                                            )
                                        }.exceptionOrNull()
                                    }
                                if (err != null) {
                                    Toast.makeText(context, err.message ?: "添加失败", Toast.LENGTH_SHORT).show()
                                } else {
                                    executeCheck()
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    if (showFilterSheet) {
        AppCheckFilterSheet(
            query = query,
            hideSystemApps = hideSystemApps,
            hiddenSystemCount = hiddenSystemCount,
            onQueryChange = { query = it },
            onHideSystemChange = { hideSystemApps = it },
            onReset = {
                query = ""
                hideSystemApps = true
            },
            onDismiss = { showFilterSheet = false },
        )
    }

    pendingDeleteTarget?.let { target ->
        AppCheckDeleteConfirmDialog(
            targetName = target.name,
            onDismiss = { pendingDeleteTarget = null },
            onConfirm = {
                pendingDeleteTarget = null
                scope.launch {
                    val err =
                        withContext(Dispatchers.IO) {
                            runCatching { AppRuntimeCheckTool.deleteTarget(context, target.id) }.exceptionOrNull()
                        }
                    if (err != null) {
                        Toast.makeText(context, err.message ?: "删除失败", Toast.LENGTH_SHORT).show()
                    } else {
                        executeCheck()
                    }
                }
            },
        )
    }

    copySheet?.let { (title, formats) ->
        ToolExportBottomSheet(title = title, formats = formats, onDismiss = { copySheet = null })
    }
}

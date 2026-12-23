package info.loveyu.mfca.ui.tools

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    var monitorItems by remember { mutableStateOf<List<AppMonitorItemView>>(emptyList()) }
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
            val (res, monitors) =
                withContext(Dispatchers.IO) {
                    AppRuntimeCheckTool.runChecks(context, includeDisabled = true) to loadAppMonitorItems()
                }
            runResult = res
            monitorItems = monitors
            loading = false
        }
    }

    fun runTargetWrite(errorFallback: String, block: () -> Unit) {
        scope.launch {
            val err = withContext(Dispatchers.IO) { runCatching(block).exceptionOrNull() }
            if (err != null) {
                Toast.makeText(context, err.message ?: errorFallback, Toast.LENGTH_SHORT).show()
            } else {
                executeCheck()
            }
        }
    }

    fun runMonitorAction(item: AppMonitorItemView, action: String) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { executeAppMonitorAction(item, action) }
            monitorItems = withContext(Dispatchers.IO) { loadAppMonitorItems() }
            if (!ok) Toast.makeText(context, "操作失败：监控源未运行", Toast.LENGTH_SHORT).show()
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

    if (showEditor) {
        AppCheckEditorScreen(
            initial = editingTarget,
            onDismiss = { showEditor = false },
            onSave = { saved ->
                showEditor = false
                runTargetWrite("保存失败") { AppRuntimeCheckTool.upsertTarget(context, saved) }
            },
        )
        return
    }

    Scaffold(
        topBar = {
            AppCheckTopBar(
                runResult = runResult,
                visibleOngoingCount = visibleOngoing.size,
                allOngoingCount = allOngoing.size,
                onBack = onBack,
            )
        },
        bottomBar = {
            AppCheckBottomBar(
                hasActiveFilter = query.isNotBlank() || !hideSystemApps,
                canExport = runResult != null && (runResult!!.results.isNotEmpty() || visibleOngoing.isNotEmpty()),
                loading = loading,
                onOpenFilter = { showFilterSheet = true },
                onExport = {
                    runResult?.let { run ->
                        copySheet = "导出程序状态报告" to ToolExportFormatter.buildAppCheckExports(run, visibleOngoing)
                    }
                },
                onCreate = {
                    editingTarget = null
                    showEditor = true
                },
                onExecuteCheck = ::executeCheck,
            )
        },
    ) { innerPadding ->
        AppCheckToolContentList(
            runResult = runResult,
            monitorItems = monitorItems,
            visibleOngoing = visibleOngoing,
            allOngoingCount = allOngoing.size,
            existingPackages = existingPackages,
            loading = loading,
            modifier = Modifier.padding(innerPadding),
            onGrantNotificationAccess = { NotificationSettingsNavigator.openNotificationListenerSettings(context) },
            onGrantStorageAccess = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val intent =
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                    runCatching { context.startActivity(intent) }.onFailure {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }
                    }
                }
            },
            onMonitorAction = ::runMonitorAction,
            onCopyTargetResult = { item ->
                copySheet = "复制 ${item.target.name}" to ToolItemCopyFormatter.buildAppCheckResultCopies(item)
            },
            onToggleTargetEnabled = { target ->
                runTargetWrite("切换状态失败") {
                    AppRuntimeCheckTool.setTargetEnabled(context, target.id, enabled = !target.enabled)
                }
            },
            onEditTarget = { target ->
                editingTarget = target
                showEditor = true
            },
            onDeleteTarget = { target -> pendingDeleteTarget = target },
            onCopyOngoingApp = { app ->
                copySheet = "复制 ${app.appName}" to ToolItemCopyFormatter.buildOngoingAppCopies(app)
            },
            onQuickAddOngoingApp = { app ->
                runTargetWrite("添加失败") {
                    AppRuntimeCheckTool.upsertTarget(
                        context,
                        AppCheckTarget(
                            id = UUID.randomUUID().toString(),
                            name = app.appName,
                            packageName = app.packageName,
                            checkNotification = true,
                        ),
                    )
                }
            },
        )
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
                runTargetWrite("删除失败") { AppRuntimeCheckTool.deleteTarget(context, target.id) }
            },
        )
    }

    copySheet?.let { (title, formats) ->
        ToolExportBottomSheet(title = title, formats = formats, onDismiss = { copySheet = null })
    }
}

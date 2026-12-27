@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.syncthing.SyncthingBackupManager
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.syncthing.SyncthingStatus
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Syncthing 独立进程插件状态、控制与数据迁移页。 */
@Composable
internal fun SyncthingToolScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val syncthingStateVersion by SyncthingPluginManager.stateVersion.collectAsState()
    val networkStateVersion by LinkManager.networkStateVersion.collectAsState()
    var status by remember { mutableStateOf<SyncthingStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var actionInFlight by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var loadSeq by remember { mutableLongStateOf(0L) }
    var lastAppliedSignal by remember { mutableStateOf<Triple<Long, Int, Int>?>(null) }
    var hasAllFilesAccess by remember {
        mutableStateOf(Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager())
    }
    var showExportDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showInstallDialog by remember { mutableStateOf(false) }
    var showResetIndexConfirm by remember { mutableStateOf(false) }

    // 从系统权限设置页或 Web GUI 返回前台时刷新存储权限与最新状态
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    hasAllFilesAccess =
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
                    resumeTick++
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun refresh() {
        if (busy || actionInFlight) return
        scope.launch {
            busy = true
            actionInFlight = true
            val mySeq = ++loadSeq
            try {
                val signal = Triple(SyncthingPluginManager.stateVersion.value, LinkManager.networkStateVersion.value, resumeTick)
                val latest = withContext(Dispatchers.IO) { SyncthingPluginManager.getStatus(context, includeRestSummary = true) }
                if (mySeq == loadSeq) {
                    status = latest
                    lastAppliedSignal = signal
                }
            } finally {
                actionInFlight = false
                busy = false
            }
        }
    }

    fun runAction(msgPrefix: String, block: () -> Result<Any?>) {
        if (busy || actionInFlight) return
        scope.launch {
            busy = true
            actionInFlight = true
            val mySeq = ++loadSeq
            val res =
                try {
                    val actionRes = withContext(Dispatchers.IO) { block() }
                    val signal = Triple(SyncthingPluginManager.stateVersion.value, LinkManager.networkStateVersion.value, resumeTick)
                    val directStatus = actionRes.getOrNull() as? SyncthingStatus
                    val latest =
                        if (directStatus != null && (!directStatus.running || directStatus.folders.isNotEmpty())) {
                            directStatus
                        } else {
                            withContext(Dispatchers.IO) { SyncthingPluginManager.getStatus(context, includeRestSummary = true) }
                        }
                    if (mySeq == loadSeq) {
                        status = latest
                        lastAppliedSignal = signal
                    }
                    actionRes
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    actionInFlight = false
                    busy = false
                }
            val toastText =
                res.fold(
                    onSuccess = { "$msgPrefix 成功" },
                    onFailure = { "$msgPrefix 失败: ${it.message ?: "未知错误"}" },
                )
            Toast.makeText(context, toastText, Toast.LENGTH_LONG).show()
        }
    }

    // 首次加载与后台状态/网络/回前台信号变更时自动刷新；非首次变更静默更新，避免闪烁顶部进度条
    LaunchedEffect(syncthingStateVersion, networkStateVersion, resumeTick, actionInFlight) {
        if (actionInFlight) return@LaunchedEffect
        val signal = Triple(syncthingStateVersion, networkStateVersion, resumeTick)
        if (lastAppliedSignal == signal && status != null) return@LaunchedEffect
        val isInitialLoad = status == null
        val mySeq = ++loadSeq
        if (isInitialLoad) busy = true
        try {
            val latest = withContext(Dispatchers.IO) { SyncthingPluginManager.getStatus(context, includeRestSummary = true) }
            if (mySeq == loadSeq) {
                status = latest
                lastAppliedSignal = signal
            }
        } finally {
            if (isInitialLoad) busy = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Syncthing 文件同步") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(enabled = !busy, onClick = { refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (busy) {
                item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
            }
            if (!hasAllFilesAccess) {
                item {
                    PermissionHintBanner(
                        text = "未授予所有文件访问权限（MANAGE_EXTERNAL_STORAGE），Syncthing 将无法同步 /sdcard 目录。",
                        onGrant = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        ),
                                    )
                                }.onFailure {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                    }
                                }
                            }
                        },
                    )
                }
            }
            val cur = status
            if (cur != null) {
                item { SyncthingStatusCard(cur, onCopyId = { copyToolText(context, "Device ID", it) }) }
                item {
                    SyncthingControlCard(
                        status = cur,
                        busy = busy,
                        onStart = { runAction("启动") { SyncthingPluginManager.start(context, updateModeToManual = true) } },
                        onStop = { runAction("停止") { SyncthingPluginManager.stopAndWait(context, updateModeToManual = true) } },
                        onRestart = { runAction("重启") { SyncthingPluginManager.restart(context) } },
                        onOpenWebGui = { context.startActivity(SyncthingWebGuiActivity.createIntent(context, cur.guiPort)) },
                        onSelectMode = { mode ->
                            runAction("切换模式(${mode.label})") {
                                SyncthingPluginManager.setControlModeAndSync(context, mode)
                            }
                        },
                        onToggleProxy = { enabled ->
                            runAction(if (enabled) "开启代理" else "关闭代理") {
                                SyncthingPluginManager.setProxyEnabled(context, enabled = enabled, debounced = false)
                            }
                        },
                    )
                }
                item {
                    SyncthingMaintenanceCard(
                        status = cur,
                        busy = busy,
                        onInstall = { showInstallDialog = true },
                        onRollback = { runAction("回滚插件") { SyncthingPluginManager.rollbackPlugin(context) } },
                        onExport = { showExportDialog = true },
                        onImport = { showImportDialog = true },
                        onResetIndex = { showResetIndexConfirm = true },
                        onViewLogs = {
                            context.startActivity(UnifiedLogActivity.intent(context, UnifiedLogSource.SYNCTHING))
                        },
                    )
                }
                if (cur.folders.isNotEmpty()) {
                    item { Text("同步目录 (${cur.folders.size})", style = MaterialTheme.typography.titleMedium) }
                    items(cur.folders, key = { it.id }) { folder -> SyncthingFolderCard(folder) }
                }
            }
        }
    }

    if (showExportDialog) {
        SyncthingExportDialog(
            onDismiss = { showExportDialog = false },
            onConfirm = { path, pwd, includeIndex ->
                showExportDialog = false
                runAction("导出备份") { SyncthingBackupManager.exportBackup(context, path, pwd, includeIndex) }
            },
        )
    }
    if (showImportDialog) {
        SyncthingImportDialog(
            onDismiss = { showImportDialog = false },
            onConfirm = { path, pwd ->
                showImportDialog = false
                runAction("导入备份") {
                    SyncthingBackupManager.importBackup(context, path, pwd, SyncthingPluginManager.activeGuiPort())
                }
            },
        )
    }
    if (showInstallDialog) {
        SyncthingInstallDialog(
            initialSource = SyncthingPluginManager.activeCoreUrl(),
            onDismiss = { showInstallDialog = false },
            onConfirm = { src ->
                showInstallDialog = false
                runAction("安装插件") { SyncthingPluginManager.installOrUpdatePlugin(context, src) }
            },
        )
    }
    if (showResetIndexConfirm) {
        SyncthingResetIndexDialog(
            onDismiss = { showResetIndexConfirm = false },
            onConfirm = {
                showResetIndexConfirm = false
                runAction("重置索引库") { SyncthingBackupManager.resetIndexDatabase(context) }
            },
        )
    }
}

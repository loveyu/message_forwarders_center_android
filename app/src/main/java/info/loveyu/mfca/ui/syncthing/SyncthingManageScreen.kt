@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.syncthing

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.syncthing.SyncthingDashboardSnapshot
import info.loveyu.mfca.syncthing.SyncthingDeviceConfig
import info.loveyu.mfca.syncthing.SyncthingDiskChange
import info.loveyu.mfca.syncthing.SyncthingFolderConfig
import info.loveyu.mfca.syncthing.SyncthingFolderDeviceRef
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.syncthing.SyncthingRestAdminClient
import info.loveyu.mfca.syncthing.SyncthingStatus
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import info.loveyu.mfca.ui.tools.SyncthingWebGuiActivity
import info.loveyu.mfca.ui.tools.copyToolText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 参考 Syncthing-Fork 的完整原生管理主页面（目录 / 设备 / 变更 / 状态，顶栏统一 `+` 新增入口）。 */
@Composable
internal fun SyncthingManageScreen(onBack: () -> Unit, initialTabRaw: String? = null) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val syncthingStateVersion by SyncthingPluginManager.stateVersion.collectAsState()
    val networkStateVersion by LinkManager.networkStateVersion.collectAsState()

    var selectedTab by rememberSaveable(initialTabRaw) { mutableStateOf(SyncthingManageTab.parseOrDefault(initialTabRaw)) }
    var status by remember { mutableStateOf<SyncthingStatus?>(null) }
    var dashboard by remember { mutableStateOf<SyncthingDashboardSnapshot?>(null) }
    var changes by remember { mutableStateOf<List<SyncthingDiskChange>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var isResumed by remember { mutableStateOf(true) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var loadSeq by remember { mutableLongStateOf(0L) }
    var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesAccess()) }
    var showMenu by remember { mutableStateOf(false) }
    var modal by remember { mutableStateOf(SyncthingModalState()) }

    DisposableEffect(lifecycleOwner) {
        // 注册观察者时若 Lifecycle 已处于 RESUMED，系统会立即补发一次 ON_RESUME，跳过首次避免与首屏 LaunchedEffect 双查
        var skippedFirstResume = false
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    isResumed = true
                    hasAllFilesAccess = checkAllFilesAccess()
                    if (skippedFirstResume) {
                        resumeTick++
                    } else {
                        skippedFirstResume = true
                    }
                } else if (event == Lifecycle.Event.ON_PAUSE) {
                    isResumed = false
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    suspend fun reloadAll(showSpinner: Boolean, includeChanges: Boolean) {
        val mySeq = ++loadSeq
        if (showSpinner) busy = true
        try {
            val prevDash = dashboard
            val (nextStatus, nextDash, nextChanges) =
                withContext(Dispatchers.IO) {
                    val st = SyncthingPluginManager.getStatus(context, includeRestSummary = false)
                    val dash = if (st.running) SyncthingRestAdminClient.fetchDashboardSnapshot(context, prevDash).getOrNull() else null
                    val ch = if (st.running && includeChanges) SyncthingRestAdminClient.fetchRecentChanges(context).getOrNull() else null
                    val enriched =
                        dash?.let {
                            st.copy(
                                deviceId = it.overview.myId.ifBlank { st.deviceId },
                                connectedDevices = it.devices.count { d -> d.connected },
                                totalDevices = it.devices.size,
                            )
                        } ?: st
                    Triple(enriched, dash, ch)
                }
            if (mySeq == loadSeq) {
                status = nextStatus
                dashboard = nextDash
                if (nextChanges != null) changes = nextChanges else if (!nextStatus.running) changes = emptyList()
                if (!nextStatus.running && prevDash == null && initialTabRaw == null && selectedTab == SyncthingManageTab.FOLDERS) {
                    selectedTab = SyncthingManageTab.STATUS
                }
            }
        } finally {
            if (showSpinner && mySeq == loadSeq) busy = false
        }
    }

    fun runAction(label: String, block: () -> Result<Any?>) {
        if (busy) return
        scope.launch {
            busy = true
            val res = try { withContext(Dispatchers.IO) { block() } } catch (e: Exception) { Result.failure(e) }
            reloadAll(showSpinner = false, includeChanges = selectedTab == SyncthingManageTab.CHANGES)
            busy = false
            val msg = res.fold(onSuccess = { "$label 成功" }, onFailure = { "$label 失败: ${it.message ?: "未知错误"}" })
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(syncthingStateVersion, networkStateVersion, resumeTick) {
        reloadAll(showSpinner = status == null, includeChanges = selectedTab == SyncthingManageTab.CHANGES)
    }
    LaunchedEffect(selectedTab, status?.running) {
        if (selectedTab == SyncthingManageTab.CHANGES && status?.running == true) {
            withContext(Dispatchers.IO) { SyncthingRestAdminClient.fetchRecentChanges(context).getOrNull() }?.let { changes = it }
        }
    }
    LaunchedEffect(isResumed, status?.running, selectedTab) {
        if (!isResumed || status?.running != true) return@LaunchedEffect
        while (isActive) {
            delay(4_000L)
            if (!busy && isResumed) reloadAll(showSpinner = false, includeChanges = selectedTab == SyncthingManageTab.CHANGES)
        }
    }

    val curStatus = status
    val curDash = dashboard
    val running = curStatus?.running == true
    val baseDir = curDash?.overview?.tildePath?.ifBlank { SyncthingPaths.userHomePath() } ?: SyncthingPaths.userHomePath()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Syncthing 文件同步") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") } },
                actions = {
                    if (running && (selectedTab == SyncthingManageTab.FOLDERS || selectedTab == SyncthingManageTab.DEVICES)) {
                        IconButton(
                            enabled = !busy,
                            onClick = {
                                if (selectedTab == SyncthingManageTab.FOLDERS) {
                                    modal = modal.copy(folderEditor = FolderEditorState(SyncthingFolderConfig(SyncthingFormatHelper.generateFolderId(), "", "$baseDir/"), true))
                                } else {
                                    modal = modal.copy(deviceEditor = DeviceEditorState(SyncthingDeviceConfig("", ""), emptySet(), true))
                                }
                            },
                        ) {
                            Icon(Icons.Default.Add, contentDescription = if (selectedTab == SyncthingManageTab.FOLDERS) "添加目录" else "添加设备")
                        }
                    }
                    IconButton(enabled = !busy, onClick = { scope.launch { reloadAll(true, selectedTab == SyncthingManageTab.CHANGES) } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                    IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多操作") }
                    SyncthingOverflowMenu(
                        expanded = showMenu,
                        running = running,
                        onDismiss = { showMenu = false },
                        onOpenWebGui = { curStatus?.let { context.startActivity(SyncthingWebGuiActivity.createIntent(context, it.guiPort)) } },
                        onShowQr = { modal = modal.copy(showQr = true) },
                        onRescanAll = { runAction("全部重扫") { SyncthingRestAdminClient.scanFolder(context, null) } },
                        onPauseAll = { runAction("全部暂停") { SyncthingRestAdminClient.setAllPaused(context, true) } },
                        onResumeAll = { runAction("全部恢复") { SyncthingRestAdminClient.setAllPaused(context, false) } },
                        onOpenLogs = { context.startActivity(UnifiedLogActivity.intent(context, UnifiedLogSource.SYNCTHING)) },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
                SyncthingManageTab.entries.forEach { tab ->
                    val count =
                        when (tab) {
                            SyncthingManageTab.FOLDERS -> curDash?.pendingFolders?.size ?: 0
                            SyncthingManageTab.DEVICES -> curDash?.pendingDevices?.size ?: 0
                            else -> 0
                        }
                    Tab(selected = selectedTab == tab, onClick = { selectedTab = tab }, text = { Text(if (count > 0) "${tab.label} ($count)" else tab.label) })
                }
            }
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            when (selectedTab) {
                SyncthingManageTab.FOLDERS ->
                    SyncthingFoldersTab(
                        running = running, busy = busy,
                        folders = curDash?.folders.orEmpty(), pendingFolders = curDash?.pendingFolders.orEmpty(), devices = curDash?.devices.orEmpty(),
                        onAcceptPendingFolder = { p ->
                            modal = modal.copy(folderEditor = FolderEditorState(SyncthingFolderConfig(p.folderId, p.label, "$baseDir/${p.label}", type = if (p.receiveEncrypted) "receiveencrypted" else "sendreceive", devices = listOf(SyncthingFolderDeviceRef(p.offeredByDeviceId))), true))
                        },
                        onDismissPendingFolder = { p -> runAction("忽略共享目录") { SyncthingRestAdminClient.dismissPendingFolder(context, p.folderId, p.offeredByDeviceId) } },
                        onScanFolder = { fid -> runAction("扫描目录") { SyncthingRestAdminClient.scanFolder(context, fid) } },
                        onTogglePauseFolder = { f -> runAction(if (f.config.paused) "恢复目录" else "暂停目录") { SyncthingRestAdminClient.setFolderPaused(context, f.config.id, !f.config.paused) } },
                        onEditFolder = { f -> modal = modal.copy(folderEditor = FolderEditorState(f.config, false)) },
                        onEditIgnores = { f -> modal = modal.copy(ignoresFolder = f) },
                        onRevertFolder = { f -> modal = modal.copy(destructiveFolderOp = DestructiveFolderOp(f, isRevert = true)) },
                        onOverrideFolder = { f -> modal = modal.copy(destructiveFolderOp = DestructiveFolderOp(f, isRevert = false)) },
                        onViewErrors = { f -> modal = modal.copy(errorsFolder = f) },
                    )
                SyncthingManageTab.DEVICES ->
                    SyncthingDevicesTab(
                        running = running, busy = busy, overview = curDash?.overview,
                        devices = curDash?.devices.orEmpty(), pendingDevices = curDash?.pendingDevices.orEmpty(), folders = curDash?.folders.orEmpty(),
                        onCopyDeviceId = { copyToolText(context, "Device ID", it) },
                        onShowLocalQr = { modal = modal.copy(showQr = true) },
                        onAcceptPendingDevice = { p -> modal = modal.copy(deviceEditor = DeviceEditorState(SyncthingDeviceConfig(p.deviceId, p.name), emptySet(), true)) },
                        onDismissPendingDevice = { p -> runAction("忽略待连接设备") { SyncthingRestAdminClient.dismissPendingDevice(context, p.deviceId) } },
                        onTogglePauseDevice = { d -> runAction(if (d.config.paused) "恢复设备" else "暂停设备") { SyncthingRestAdminClient.setDevicePaused(context, d.config.deviceId, !d.config.paused) } },
                        onEditDevice = { d -> modal = modal.copy(deviceEditor = DeviceEditorState(d.config, d.sharedFolderIds.toSet(), false)) },
                    )
                SyncthingManageTab.CHANGES ->
                    SyncthingChangesTab(running = running, changes = changes, folders = curDash?.folders.orEmpty())
                SyncthingManageTab.STATUS ->
                    SyncthingStatusTab(
                        status = curStatus, dashboard = curDash, busy = busy, hasAllFilesAccess = hasAllFilesAccess,
                        onGrantAllFiles = { openAllFilesPermissionSettings(context) },
                        onShowLocalQr = { modal = modal.copy(showQr = true) },
                        onStart = { runAction("启动") { SyncthingPluginManager.start(context, updateModeToManual = true) } },
                        onStop = { runAction("停止") { SyncthingPluginManager.stopAndWait(context, updateModeToManual = true) } },
                        onRestart = { runAction("重启") { SyncthingPluginManager.restart(context) } },
                        onOpenWebGui = { curStatus?.let { context.startActivity(SyncthingWebGuiActivity.createIntent(context, it.guiPort)) } },
                        onSelectMode = { mode -> runAction("切换模式(${mode.label})") { SyncthingPluginManager.setControlModeAndSync(context, mode) } },
                        onToggleProxy = { enabled -> runAction(if (enabled) "开启代理" else "关闭代理") { SyncthingPluginManager.setProxyEnabled(context, enabled = enabled, debounced = false) } },
                        onClearErrors = { runAction("清除系统错误") { SyncthingRestAdminClient.clearSystemErrors(context) } },
                        onEditOptions = { modal = modal.copy(showOptions = true) },
                        onOpenMaintenance = { modal = modal.copy(showMaintenanceSheet = true) },
                        onViewLogs = { context.startActivity(UnifiedLogActivity.intent(context, UnifiedLogSource.SYNCTHING)) },
                    )
            }
        }
    }

    SyncthingManageDialogHost(context, curStatus, curDash, busy, modal, { modal = it(modal) }, ::runAction)
}

private fun checkAllFilesAccess(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

private fun openAllFilesPermissionSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
        }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }
}

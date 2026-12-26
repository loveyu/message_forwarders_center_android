package info.loveyu.mfca.ui.terminal

import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellExecResult
import info.loveyu.mfca.shell.TerminalSessionInfo
import info.loveyu.mfca.shell.TerminalSessionListener
import info.loveyu.mfca.shell.TerminalSessionManager
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 交互式本地终端页面：
 * - 紧凑 38dp 暗色顶栏 + 左侧滑出抽屉管理多 Shell 会话，把最大面积留给终端内容；
 * - 使用原生 PTY（`libfgpty.so`）+ 离线 `xterm.js` WebView 渲染完整 VT100/xterm-256color；
 * - 会话托管在 [TerminalSessionManager]，与 PC 端 Web 控制台共享会话池。
 */
class TerminalActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF161B22.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF161B22.toInt()),
        )
        setContent {
            MfcaTheme {
                TerminalScreen(onBack = { finish() })
            }
        }
    }
}

@Composable
private fun TerminalScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    var sessions by remember { mutableStateOf<List<TerminalSessionInfo>>(emptyList()) }
    var activeSessionId by remember { mutableStateOf<String?>(null) }
    var webReady by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableIntStateOf(13) }
    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }
    var lastRows by remember { mutableIntStateOf(28) }
    var lastCols by remember { mutableIntStateOf(80) }

    var showQuickCommands by remember { mutableStateOf(false) }
    var showSingleExec by remember { mutableStateOf(false) }
    var selectOverlayText by remember { mutableStateOf<String?>(null) }
    var singleExecRunning by remember { mutableStateOf(false) }
    var singleExecResult by remember { mutableStateOf<ShellExecResult?>(null) }

    var envStatus by remember { mutableStateOf<info.loveyu.mfca.shell.ShellEnvironmentStatus?>(null) }
    LaunchedEffect(showSingleExec) {
        envStatus = withContext(Dispatchers.IO) { ShellEnvironmentInspector.inspect(context) }
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    val controller = remember {
        TerminalWebViewController(
            onReady = { webReady = true },
            onUserInput = { bytes ->
                activeSessionId?.let { id -> TerminalSessionManager.write(id, bytes) }
            },
            onResize = { rows, cols ->
                lastRows = rows
                lastCols = cols
                activeSessionId?.let { id -> TerminalSessionManager.resize(id, rows, cols) }
            },
            onModifierConsumed = {
                ctrlActive = false
                altActive = false
            },
            onOpenTextSelector = { text -> selectOverlayText = text },
        )
    }

    fun refreshSessions(selectId: String? = null) {
        val list = TerminalSessionManager.listSessions()
        sessions = list
        if (selectId != null && list.any { it.id == selectId }) {
            activeSessionId = selectId
        } else if (activeSessionId == null || list.none { it.id == activeSessionId }) {
            activeSessionId = list.firstOrNull()?.id
        }
    }

    fun createNewSession() {
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    TerminalSessionManager.createSession(
                        context = context,
                        rows = lastRows,
                        cols = lastCols,
                    )
                }
            res
                .onSuccess { created -> refreshSessions(selectId = created.id) }
                .onFailure { err ->
                    Toast.makeText(context, err.message ?: "创建终端失败", Toast.LENGTH_LONG).show()
                }
        }
    }

    LaunchedEffect(Unit) {
        val existing = TerminalSessionManager.listSessions()
        if (existing.isNotEmpty()) {
            sessions = existing
            activeSessionId = existing.lastOrNull { it.alive }?.id ?: existing.last().id
        } else {
            createNewSession()
        }
    }

    LaunchedEffect(webReady, fontSizeSp) {
        if (webReady) controller.setFontSize(fontSizeSp)
    }
    LaunchedEffect(webReady, ctrlActive, altActive) {
        if (webReady) controller.setModifiers(ctrlActive, altActive)
    }

    DisposableEffect(activeSessionId, webReady) {
        val sid = activeSessionId
        if (!webReady || sid == null) {
            onDispose { }
        } else {
            controller.clearTerminal()
            TerminalSessionManager.resize(sid, lastRows, lastCols)
            val streamLock = Any()
            var disposed = false
            var replayDone = false
            var replayEndOffset = 0L
            val buffered = ArrayDeque<Pair<Long, ByteArray>>()
            val listener =
                object : TerminalSessionListener {
                    override fun onOutput(sessionId: String, data: ByteArray, nextOffset: Long) {
                        if (sessionId != sid) return
                        synchronized(streamLock) {
                            if (disposed) return
                            if (!replayDone) {
                                buffered.addLast(nextOffset to data)
                                return
                            }
                            if (nextOffset <= replayEndOffset) return
                            replayEndOffset = nextOffset
                        }
                        controller.writeOutput(data)
                    }

                    override fun onStateChanged(session: TerminalSessionInfo) {
                        if (session.id != sid) return
                        scope.launch(Dispatchers.Main) { refreshSessions(selectId = sid) }
                    }
                }
            // 先注册监听再读取历史回放，消除回放与注册间隙丢输出及切会话串屏
            TerminalSessionManager.addListener(sid, listener)
            val replay = TerminalSessionManager.readOutput(sid, cursor = 0L, waitMs = 0L).getOrNull()
            val toWrite = mutableListOf<ByteArray>()
            synchronized(streamLock) {
                if (!disposed) {
                    if (replay != null) {
                        if (replay.data.isNotEmpty()) toWrite.add(replay.data)
                        replayEndOffset = replay.nextOffset
                    }
                    while (buffered.isNotEmpty()) {
                        val (off, bytes) = buffered.removeFirst()
                        if (off > replayEndOffset) {
                            toWrite.add(bytes)
                            replayEndOffset = off
                        }
                    }
                    replayDone = true
                }
            }
            toWrite.forEach { controller.writeOutput(it) }
            controller.focusTerminal()
            onDispose {
                synchronized(streamLock) {
                    disposed = true
                    buffered.clear()
                }
                TerminalSessionManager.removeListener(sid, listener)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { controller.destroy() }
    }

    val activeSession = sessions.firstOrNull { it.id == activeSessionId }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            TerminalSessionDrawerSheet(
                sessions = sessions,
                activeSessionId = activeSessionId,
                fontSizeSp = fontSizeSp,
                onSelectSession = { id ->
                    activeSessionId = id
                    scope.launch { drawerState.close() }
                },
                onCloseSession = { id ->
                    TerminalSessionManager.closeSession(id)
                    refreshSessions()
                },
                onCreateSession = {
                    createNewSession()
                    scope.launch { drawerState.close() }
                },
                onFontSizeDelta = { delta -> fontSizeSp = (fontSizeSp + delta).coerceIn(10, 22) },
                onOpenSingleExec = {
                    scope.launch { drawerState.close() }
                    showSingleExec = true
                },
            )
        },
    ) {
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .background(TerminalCanvasBg)
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
        ) {
            TerminalCompactTopBar(
                title = activeSession?.title ?: "终端",
                sessionCount = sessions.size,
                onOpenDrawer = { scope.launch { drawerState.open() } },
                onOpenQuickCommands = { showQuickCommands = true },
                onOpenSingleExec = { showSingleExec = true },
                onBack = onBack,
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    factory = { ctx -> controller.createWebView(ctx) },
                    onRelease = { controller.destroy() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            TerminalExtraKeysBar(
                ctrlActive = ctrlActive,
                altActive = altActive,
                onToggleCtrl = { ctrlActive = !ctrlActive },
                onToggleAlt = { altActive = !altActive },
                onSendSequence = { seq ->
                    activeSessionId?.let { id ->
                        TerminalSessionManager.write(id, seq.toByteArray(Charsets.UTF_8))
                    }
                    controller.focusTerminal()
                },
                onSelectText = {
                    controller.openTextSelector()
                },
                onCopy = {
                    controller.copySelectionOrVisible()
                },
                onPaste = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    val clip =
                        runCatching {
                            cm?.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                        }.getOrNull()
                    if (!clip.isNullOrEmpty()) {
                        activeSessionId?.let { id ->
                            TerminalSessionManager.write(id, clip.toByteArray(Charsets.UTF_8))
                        }
                    } else {
                        Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }

    selectOverlayText?.let { text ->
        TerminalTextSelectOverlay(
            text = text,
            fontSizeSp = fontSizeSp,
            onCopyAll = {
                if (text.isNotEmpty()) {
                    copyTextSafely(
                        context = context,
                        label = "FlowGate Terminal",
                        text = text,
                        successMsg = "已复制全部 (${text.length} 字)",
                        tailOnTruncate = true,
                    )
                }
                selectOverlayText = null
            },
            onDismiss = { selectOverlayText = null },
        )
    }

    if (showQuickCommands) {
        QuickCommandsDialog(
            onDismiss = { showQuickCommands = false },
            onSelectCommand = { cmd ->
                activeSessionId?.let { id ->
                    TerminalSessionManager.write(id, cmd.toByteArray(Charsets.UTF_8))
                }
            },
        )
    }

    if (showSingleExec) {
        SingleExecDialog(
            termuxLabel = envStatus?.config?.packageName ?: "com.termux",
            termuxAvailable = envStatus?.termuxInstalled == true,
            termuxDiagnostic = envStatus?.termuxDiagnostic,
            running = singleExecRunning,
            result = singleExecResult,
            onExecute = { rt, cmd ->
                if (singleExecRunning) return@SingleExecDialog
                singleExecRunning = true
                scope.launch {
                    val res =
                        withContext(Dispatchers.IO) {
                            ShellCommandExecutor.execute(
                                context,
                                ShellExecRequest(command = cmd, runtime = rt),
                            )
                        }
                    singleExecResult = res
                    singleExecRunning = false
                }
            },
            onOpenExternalTermux = {
                val pkgName = envStatus?.config?.packageName ?: "com.termux"
                val launch = context.packageManager.getLaunchIntentForPackage(pkgName)
                if (launch != null) {
                    context.startActivity(launch)
                } else {
                    Toast.makeText(context, "无法启动 $pkgName", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { showSingleExec = false },
        )
    }
}

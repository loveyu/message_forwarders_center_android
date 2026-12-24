@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.log

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import info.loveyu.mfca.m2m.models.LogLine
import info.loveyu.mfca.m2m.models.exportVpnDiagnostics
import info.loveyu.mfca.ui.theme.MfcaTheme
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 统一全屏日志中心：整合系统、m2m、Bridge、Syncthing 与 udp2raw 日志。
 * 首页保留独立 `LogSection` 作为实时问题发现入口；各子模块查看完整日志均统一跳转至此。
 */
class UnifiedLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialSource = UnifiedLogSource.fromName(intent.getStringExtra(EXTRA_SOURCE))
        val initialOnlyDns = intent.getBooleanExtra(EXTRA_ONLY_DNS, false)
        val initialUdp2Raw = intent.getStringExtra(EXTRA_UDP2RAW_NAME)
        setContent {
            MfcaTheme {
                UnifiedLogScreen(
                    initialSource = initialSource,
                    initialOnlyDns = initialOnlyDns,
                    initialUdp2RawName = initialUdp2Raw,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        private const val EXTRA_SOURCE = "log_source"
        private const val EXTRA_ONLY_DNS = "only_dns"
        private const val EXTRA_UDP2RAW_NAME = "udp2raw_name"

        fun intent(
            context: Context,
            source: UnifiedLogSource = UnifiedLogSource.SYSTEM,
            onlyDns: Boolean = false,
            udp2rawName: String? = null,
        ): Intent =
            Intent(context, UnifiedLogActivity::class.java).apply {
                putExtra(EXTRA_SOURCE, source.name)
                putExtra(EXTRA_ONLY_DNS, onlyDns)
                if (!udp2rawName.isNullOrBlank()) putExtra(EXTRA_UDP2RAW_NAME, udp2rawName)
            }
    }
}

@Composable
private fun UnifiedLogScreen(
    initialSource: UnifiedLogSource,
    initialOnlyDns: Boolean,
    initialUdp2RawName: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var sourceName by rememberSaveable { mutableStateOf(initialSource.name) }
    val source = UnifiedLogSource.fromName(sourceName)
    var udp2rawNames by remember(initialUdp2RawName) {
        mutableStateOf(listOfNotNull(initialUdp2RawName?.takeIf { it.isNotBlank() }))
    }
    var selectedUdp2Raw by rememberSaveable { mutableStateOf(initialUdp2RawName?.takeIf { it.isNotBlank() }) }
    LaunchedEffect(initialUdp2RawName) {
        val loaded = withContext(Dispatchers.IO) { UnifiedLogDataSource.listUdp2RawNames(context, initialUdp2RawName) }
        udp2rawNames = loaded
        if (selectedUdp2Raw == null || selectedUdp2Raw !in loaded) {
            selectedUdp2Raw = loaded.firstOrNull()
        }
    }
    var onlyDns by remember(source) { mutableStateOf(source == UnifiedLogSource.M2M && initialOnlyDns) }
    var onlyStderrOrWarn by remember(source) { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var initialScrolled by remember(source, selectedUdp2Raw) { mutableStateOf(false) }

    val systemLogs by LogManager.logs.collectAsState()
    var fileLines by remember(source, selectedUdp2Raw) { mutableStateOf<List<LogLine>>(emptyList()) }
    var isRunning by remember(source, selectedUdp2Raw) { mutableStateOf(false) }
    var hasEverStarted by remember(source, selectedUdp2Raw) { mutableStateOf(false) }

    LaunchedEffect(source, selectedUdp2Raw) {
        if (source == UnifiedLogSource.SYSTEM) return@LaunchedEffect
        var prevFp: String? = null
        while (isActive) {
            val (running, snapshot) =
                withContext(Dispatchers.IO) {
                    UnifiedLogDataSource.pollFileSource(context, source, selectedUdp2Raw, prevFp)
                }
            isRunning = running
            if (snapshot != null) {
                prevFp = snapshot.fingerprint
                hasEverStarted = snapshot.hasEverStarted
                fileLines = snapshot.lines
            }
            delay(1000)
        }
    }

    val dnsCount by remember(fileLines) {
        derivedStateOf {
            fileLines.count { it.text.contains("[DNS]", ignoreCase = true) || it.text.contains(":53 ") || it.text.contains(":53]") }
        }
    }
    val stderrOrWarnCount by remember(fileLines) { derivedStateOf { fileLines.count { it.isStderr } } }
    val visibleFileLines by remember(fileLines, onlyDns, onlyStderrOrWarn) {
        derivedStateOf {
            when {
                onlyStderrOrWarn -> fileLines.filter { it.isStderr }
                onlyDns -> fileLines.filter { it.text.contains("[DNS]", ignoreCase = true) || it.text.contains(":53 ") || it.text.contains(":53]") }
                else -> fileLines
            }
        }
    }

    val itemCount = if (source == UnifiedLogSource.SYSTEM) systemLogs.size else visibleFileLines.size
    val lastKey =
        if (source == UnifiedLogSource.SYSTEM) systemLogs.lastOrNull()?.id?.toString()
        else visibleFileLines.lastOrNull()?.text
    val isAtBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total == 0 || lastVisible >= total - 3
        }
    }

    LaunchedEffect(source, selectedUdp2Raw, itemCount, lastKey) {
        if (itemCount > 0 && (!initialScrolled || isAtBottom)) {
            listState.scrollToItem(itemCount - 1)
            initialScrolled = true
        }
    }

    if (showClearConfirm) {
        ClearLogConfirmDialog(
            sourceLabel = source.label,
            onDismiss = { showClearConfirm = false },
            onConfirm = {
                showClearConfirm = false
                scope.launch {
                    val res = withContext(Dispatchers.IO) { UnifiedLogDataSource.clearSource(context, source, selectedUdp2Raw) }
                    res.fold(
                        onSuccess = {
                            if (source != UnifiedLogSource.SYSTEM) fileLines = emptyList()
                            Toast.makeText(context, "已清空 ${source.label} 日志", Toast.LENGTH_SHORT).show()
                        },
                        onFailure = { Toast.makeText(context, "清空失败: ${it.message}", Toast.LENGTH_SHORT).show() },
                    )
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("日志中心 · ${source.label}")
                        if (source != UnifiedLogSource.SYSTEM) {
                            Text(
                                text = if (isRunning) "● 运行中" else "已停止",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            val full =
                                if (source == UnifiedLogSource.SYSTEM) systemLogs.joinToString("\n") { it.formatted }
                                else visibleFileLines.joinToString("\n") { it.text }
                            if (full.isEmpty()) Toast.makeText(context, "暂无日志", Toast.LENGTH_SHORT).show()
                            else copyLogText(context, "${source.name}_logs", full, "已复制")
                        },
                    ) { Text("复制") }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                        }
                        UnifiedLogOverflowMenu(
                            expanded = showOverflowMenu,
                            source = source,
                            onDismiss = { showOverflowMenu = false },
                            onClear = { showClearConfirm = true },
                            onExportVpnDiagnostics = {
                                scope.launch {
                                    val msg = withContext(Dispatchers.IO) { exportVpnDiagnostics(context) }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            if (!isAtBottom && itemCount > 0) {
                SmallFloatingActionButton(onClick = { scope.launch { listState.animateScrollToItem(itemCount - 1) } }) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "回到底部")
                }
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            UnifiedLogSourceTabs(selected = source, onSelect = { sourceName = it.name })
            UnifiedLogFilterBar(
                source = source,
                totalCount = fileLines.size,
                stderrOrWarnCount = stderrOrWarnCount,
                dnsCount = dnsCount,
                onlyStderrOrWarn = onlyStderrOrWarn,
                onlyDns = onlyDns,
                udp2rawNames = udp2rawNames,
                selectedUdp2Raw = selectedUdp2Raw,
                onSelectAll = {
                    onlyStderrOrWarn = false
                    onlyDns = false
                },
                onToggleDns = {
                    onlyDns = !onlyDns
                    if (onlyDns) onlyStderrOrWarn = false
                },
                onToggleStderrOrWarn = {
                    onlyStderrOrWarn = !onlyStderrOrWarn
                    if (onlyStderrOrWarn) onlyDns = false
                },
                onSelectUdp2Raw = { selectedUdp2Raw = it },
            )
            UnifiedLogListContent(
                source = source,
                selectedUdp2Raw = selectedUdp2Raw,
                hasEverStarted = hasEverStarted,
                systemLogs = systemLogs,
                visibleFileLines = visibleFileLines,
                listState = listState,
            )
        }
    }
}

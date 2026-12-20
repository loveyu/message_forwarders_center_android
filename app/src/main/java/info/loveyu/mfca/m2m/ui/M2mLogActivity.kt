package info.loveyu.mfca.m2m.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.models.LogLine
import info.loveyu.mfca.m2m.models.LogSource
import info.loveyu.mfca.m2m.models.exportVpnDiagnostics
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.ui.theme.MfcaTheme
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class M2mLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val source =
            intent
                .getStringExtra(EXTRA_SOURCE)
                ?.let { runCatching { LogSource.valueOf(it) }.getOrNull() } ?: LogSource.M2M
        val initialOnlyDns = intent.getBooleanExtra(EXTRA_ONLY_DNS, false)
        setContent {
            MfcaTheme {
                VpnLogScreen(
                    source = source,
                    initialOnlyDns = initialOnlyDns,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        private const val EXTRA_SOURCE = "log_source"
        private const val EXTRA_ONLY_DNS = "only_dns"

        fun intent(
            context: Context,
            source: LogSource = LogSource.M2M,
            onlyDns: Boolean = false,
        ): Intent =
            Intent(context, M2mLogActivity::class.java).apply {
                putExtra(EXTRA_SOURCE, source.name)
                putExtra(EXTRA_ONLY_DNS, onlyDns)
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnLogScreen(
    source: LogSource,
    initialOnlyDns: Boolean = false,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var lines by remember(source) { mutableStateOf<List<LogLine>>(emptyList()) }
    var isRunning by remember(source) { mutableStateOf(false) }
    var hasEverStarted by remember(source) { mutableStateOf(false) }
    var onlyStderr by remember(source) { mutableStateOf(false) }
    var onlyDns by remember(source) { mutableStateOf(initialOnlyDns) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val stderrCount by remember { derivedStateOf { lines.count { it.isStderr } } }
    val dnsCount by remember {
        derivedStateOf {
            lines.count {
                it.text.contains("[DNS]", ignoreCase = true) ||
                    it.text.contains(":53 ") ||
                    it.text.contains(":53]")
            }
        }
    }
    val visibleLines by
        remember(onlyStderr, onlyDns) {
            derivedStateOf {
                when {
                    onlyStderr -> lines.filter { it.isStderr }
                    onlyDns ->
                        lines.filter {
                            it.text.contains("[DNS]", ignoreCase = true) ||
                                it.text.contains(":53 ") ||
                                it.text.contains(":53]")
                        }
                    else -> lines
                }
            }
        }
    val isAtBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total == 0 || lastVisible >= total - 3
        }
    }

    LaunchedEffect(source) {
        var lastStdoutMod = -1L
        var lastStdoutLen = -1L
        var lastStderrMod = -1L
        var lastStderrLen = -1L
        while (isActive) {
            val logFiles = withContext(Dispatchers.IO) { getLogFiles(source) }
            isRunning =
                when (source) {
                    LogSource.M2M -> M2mProcessManager.isRunning()
                    LogSource.BRIDGE -> M2mBridgeProcessManager.isRunning()
                }
            hasEverStarted = logFiles != null
            if (logFiles != null) {
                val (stdoutFile, stderrFile) = logFiles
                val updated =
                    withContext(Dispatchers.IO) {
                        val stdoutMod = stdoutFile.lastModified()
                        val stdoutLen = stdoutFile.length()
                        val stderrMod = stderrFile.lastModified()
                        val stderrLen = stderrFile.length()
                        if (
                            stdoutMod != lastStdoutMod ||
                                stdoutLen != lastStdoutLen ||
                                stderrMod != lastStderrMod ||
                                stderrLen != lastStderrLen
                        ) {
                            lastStdoutMod = stdoutMod
                            lastStdoutLen = stdoutLen
                            lastStderrMod = stderrMod
                            lastStderrLen = stderrLen
                            val out = mutableListOf<LogLine>()
                            readTailLines(stdoutFile).mapTo(out) { LogLine(it, isStderr = false) }
                            readTailLines(stderrFile).mapTo(out) { LogLine(it, isStderr = true) }
                            out
                        } else {
                            null
                        }
                    }
                if (updated != null) lines = updated
            } else {
                lastStdoutMod = -1L
                lastStdoutLen = -1L
                lastStderrMod = -1L
                lastStderrLen = -1L
                if (lines.isNotEmpty()) lines = emptyList()
            }
            delay(1000)
        }
    }

    // 仅在用户位于底部附近时自动跟随，用 size+末行文本避免 512KB 滑窗满后行数不变导致失配
    LaunchedEffect(visibleLines.size, visibleLines.lastOrNull()?.text) {
        if (visibleLines.isNotEmpty() && isAtBottom) {
            listState.scrollToItem(visibleLines.size - 1)
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空 ${source.label} 日志") },
            text = { Text("确定要清空当前 ${source.label} 日志文件吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        scope.launch {
                            val clearError =
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                            val logFiles = getLogFiles(source)
                                            if (logFiles != null) {
                                                logFiles.first.writeText("")
                                                logFiles.second.writeText("")
                                            }
                                        }
                                        .exceptionOrNull()
                                }
                            if (clearError != null) {
                                Toast.makeText(
                                        context,
                                        "清空失败: ${clearError.message ?: clearError}",
                                        Toast.LENGTH_SHORT,
                                    )
                                    .show()
                            } else {
                                lines = emptyList()
                            }
                        }
                    },
                ) {
                    Text("清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("${source.label} 日志")
                        Text(
                            text = if (isRunning) "● 运行中" else "已停止",
                            style = MaterialTheme.typography.labelSmall,
                            color =
                                if (isRunning) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            if (visibleLines.isEmpty()) {
                                Toast.makeText(context, "暂无日志", Toast.LENGTH_SHORT).show()
                                return@TextButton
                            }
                            val text =
                                visibleLines.joinToString("\n") { it.text }.takeLast(400_000)
                            val cm =
                                context.getSystemService(Context.CLIPBOARD_SERVICE)
                                    as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("${source.label}_logs", text))
                            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Text("复制")
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(imageVector = Icons.Default.MoreVert, contentDescription = null)
                        }
                        LogOverflowMenu(
                            expanded = showOverflowMenu,
                            sourceLabel = source.label,
                            onDismiss = { showOverflowMenu = false },
                            onClearLogs = { showClearConfirm = true },
                            onExportDiagnostics = {
                                scope.launch {
                                    val msg =
                                        withContext(Dispatchers.IO) {
                                            exportVpnDiagnostics(context)
                                        }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            if (!isAtBottom && visibleLines.isNotEmpty()) {
                SmallFloatingActionButton(
                    onClick = {
                        scope.launch {
                            listState.animateScrollToItem(visibleLines.size - 1)
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "回到底部",
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (lines.isNotEmpty() || onlyStderr || onlyDns) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !onlyStderr && !onlyDns,
                        onClick = {
                            onlyStderr = false
                            onlyDns = false
                        },
                        label = { Text("全部 (${lines.size})") },
                    )
                    if (source == LogSource.M2M) {
                        FilterChip(
                            selected = onlyDns,
                            onClick = {
                                onlyDns = !onlyDns
                                if (onlyDns) onlyStderr = false
                            },
                            label = { Text("DNS ($dnsCount)") },
                        )
                    }
                    FilterChip(
                        selected = onlyStderr,
                        onClick = {
                            onlyStderr = !onlyStderr
                            if (onlyStderr) onlyDns = false
                        },
                        label = { Text("仅 stderr ($stderrCount)") },
                    )
                }
            }

            if (visibleLines.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text =
                            when {
                                !hasEverStarted -> "${source.label} 尚未启动过"
                                onlyStderr -> "暂无 stderr 输出"
                                else -> "日志为空"
                            },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier.fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    items(count = visibleLines.size, key = { it }) { index ->
                        LogLineItem(line = visibleLines[index], index = index)
                    }
                }
            }
        }
    }
}

private fun getLogFiles(source: LogSource): Pair<File, File>? =
    when (source) {
        LogSource.M2M -> M2mProcessManager.getLastLogFiles()
        LogSource.BRIDGE -> M2mBridgeProcessManager.getLastLogFiles()
    }

private fun readTailLines(file: File, maxBytes: Long = 512L * 1024L): List<String> {
    if (!file.exists()) return emptyList()
    return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len <= 0L) return@use emptyList()
                val start = (len - maxBytes).coerceAtLeast(0L)
                val buf = ByteArray((len - start).toInt())
                raf.seek(start)
                raf.readFully(buf)
                val text = String(buf, Charsets.UTF_8)
                val all = text.lines()
                val cleaned = if (start > 0L && all.size > 1) all.drop(1) else all
                cleaned.filter { it.isNotBlank() }
            }
        }
        .getOrDefault(emptyList())
}

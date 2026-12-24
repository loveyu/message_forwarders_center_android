@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.log

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme
import info.loveyu.mfca.ui.theme.LogDebugColorDark
import info.loveyu.mfca.ui.theme.LogDebugColorLight
import info.loveyu.mfca.ui.theme.LogErrorColorDark
import info.loveyu.mfca.ui.theme.LogErrorColorLight
import info.loveyu.mfca.ui.theme.LogInfoColorDark
import info.loveyu.mfca.ui.theme.LogInfoColorLight
import info.loveyu.mfca.ui.theme.LogWarnColorDark
import info.loveyu.mfca.ui.theme.LogWarnColorLight
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences

private fun LogLevel.toColor(isDark: Boolean): Color =
    when (this) {
        LogLevel.ERROR -> if (isDark) LogErrorColorDark else LogErrorColorLight
        LogLevel.WARN -> if (isDark) LogWarnColorDark else LogWarnColorLight
        LogLevel.INFO -> if (isDark) LogInfoColorDark else LogInfoColorLight
        LogLevel.DEBUG -> if (isDark) LogDebugColorDark else LogDebugColorLight
    }

@Composable
fun LogSection(
    preferences: Preferences,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isDark = LocalIsDarkTheme.current

    var isPaused by remember { mutableStateOf(LogManager.isPaused()) }
    var isFileLogging by remember { mutableStateOf(LogManager.isFileLoggingEnabled()) }
    var isAllLogcatEnabled by remember { mutableStateOf(LogManager.isAllLogcatEnabled()) }
    var expandedLogLevel by remember { mutableStateOf(false) }

    val logs by LogManager.logs.collectAsState()
    val currentLogs by rememberUpdatedState(logs)
    val currentLogLevel by LogManager.logLevelFlow.collectAsState()

    var autoScrollToBottom by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canScrollForward) ->
                // 仅在用户主动滑动时更新追底意愿，避免批量刷入日志或卡片高度变化误停追底
                if (scrolling) {
                    autoScrollToBottom = !canScrollForward
                }
            }
    }

    val lastLogId = logs.lastOrNull()?.id
    LaunchedEffect(lastLogId, autoScrollToBottom) {
        if (logs.isEmpty() || !autoScrollToBottom) return@LaunchedEffect
        listState.scrollToItem(logs.lastIndex)
    }

    fun copyAllLogs() {
        val snapshot = currentLogs
        if (snapshot.isEmpty()) {
            Toast.makeText(context, "暂无日志", Toast.LENGTH_SHORT).show()
            return
        }
        val allLogs = snapshot.joinToString(separator = "\n") { it.formatted }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("logs_all", allLogs))
        Toast.makeText(context, "已复制全部日志", Toast.LENGTH_SHORT).show()
    }

    Card(modifier = modifier) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogSectionHeader(
                currentLogLevel = currentLogLevel,
                isPaused = isPaused,
                isFileLogging = isFileLogging,
                isAllLogcatEnabled = isAllLogcatEnabled,
                onOpenLevelPicker = { expandedLogLevel = true },
                onTogglePause = {
                    if (isPaused) LogManager.resumeLogs() else LogManager.pauseLogs()
                    isPaused = LogManager.isPaused()
                },
                onOpenAllLogs = {
                    context.startActivity(
                        UnifiedLogActivity.intent(context, UnifiedLogSource.SYSTEM),
                    )
                },
                onToggleFileLogging = {
                    val next = !isFileLogging
                    LogManager.setFileLoggingEnabled(next, preferences)
                    isFileLogging = next
                    val msg = if (next) "已开始保存日志到文件" else "已停止保存日志"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                },
                onToggleAllLogcat = {
                    val newState = !isAllLogcatEnabled
                    LogManager.logWarn(
                        "UI",
                        "Toggle logcat all: $isAllLogcatEnabled -> $newState",
                    )
                    LogManager.setAllLogcatEnabled(newState, preferences)
                    isAllLogcatEnabled = LogManager.isAllLogcatEnabled()
                },
                onCopyAllLogs = ::copyAllLogs,
                onClearLogs = { LogManager.clearLogs() },
            )

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
            )

            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = listState,
                contentPadding = PaddingValues(top = 2.dp, bottom = 10.dp),
            ) {
                items(logs, key = { it.id }) { entry ->
                    Text(
                        text = entry.formatted,
                        style =
                            MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        color = entry.level.toColor(isDark),
                        softWrap = true,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                                .pointerInput(entry.id) {
                                    detectTapGestures(
                                        onTap = {
                                            val clipboard =
                                                context.getSystemService(
                                                    Context.CLIPBOARD_SERVICE,
                                                ) as ClipboardManager
                                            clipboard.setPrimaryClip(
                                                ClipData.newPlainText("log", entry.formatted),
                                            )
                                            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT)
                                                .show()
                                        },
                                        onDoubleTap = { copyAllLogs() },
                                    )
                                },
                    )
                }
            }
        }
    }

    if (expandedLogLevel) {
        LogLevelPickerDialog(
            currentLogLevel = currentLogLevel,
            onSelect = { level ->
                LogManager.setLogLevel(level, preferences)
                LogManager.appendLog(LogLevel.INFO, "UI", "日志等级已切换为 ${level.name}")
                expandedLogLevel = false
            },
            onDismiss = { expandedLogLevel = false },
        )
    }
}

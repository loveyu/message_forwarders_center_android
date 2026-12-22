package info.loveyu.mfca.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import info.loveyu.mfca.shell.ShellExecResult
import info.loveyu.mfca.shell.ShellRuntimeType

/**
 * 原生选字复制浮层：解决移动端 xterm.js 触摸无法拉出系统选区手柄的问题。
 *
 * 长按终端或点击「选字」即可打开，使用 Android 原生 [SelectionContainer]（带放大镜与双水滴手柄）
 * 精准划选任意输出片段，并支持一键复制全部。
 */
@Composable
internal fun TerminalTextSelectOverlay(
    text: String,
    fontSizeSp: Int,
    onCopyAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(text) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .background(TerminalCanvasBg)
                    .statusBarsPadding()
                    .navigationBarsPadding(),
        ) {
            Surface(color = TerminalBarBg, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(42.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "选字模式 · 长按拖动精准选择",
                        color = TerminalTextPrimary,
                        fontSize = 13.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = onCopyAll,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text("复制全部", color = TerminalTextPrimary, fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = onDismiss,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text("完成", color = Color(0xFF58A6FF), fontSize = 12.sp)
                        }
                    }
                }
            }
            HorizontalDivider(color = Color(0xFF30363D))
            SelectionContainer(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    text = text.ifEmpty { "(终端暂无输出内容)" },
                    color = TerminalTextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = fontSizeSp.sp,
                    lineHeight = (fontSizeSp + 5).sp,
                )
            }
        }
    }
}

/** 高频排障快捷命令弹窗。 */
@Composable
internal fun QuickCommandsDialog(
    onDismiss: () -> Unit,
    onSelectCommand: (String) -> Unit,
) {
    val presets = remember {
        listOf(
            "查看目录与环境变量" to "pwd && env | grep -E '^(FG_|HOME|PATH)'\n",
            "查看日志目录" to "ls -lh \"\$FG_LOGS\" 2>/dev/null || ls -lh \"\$FG_FILES\"\n",
            "查看网络接口" to "ip addr show 2>/dev/null || ifconfig\n",
            "查看监听端口" to "ss -tulnp 2>/dev/null || netstat -tuln 2>/dev/null || cat /proc/net/tcp\n",
            "查看磁盘占用" to "df -h\n",
            "查看内存与进程" to "free -h 2>/dev/null; ps -ef | head -n 30\n",
            "清屏" to "clear\n",
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("快捷排障命令") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presets.forEach { (label, cmd) ->
                    OutlinedButton(
                        onClick = {
                            onSelectCommand(cmd)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(label, style = MaterialTheme.typography.labelLarge)
                            Text(
                                cmd.trim(),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/** 单次命令执行弹窗（支持在本地 Shell 或外部 Termux / 专用包中运行并回显结果）。 */
@Composable
internal fun SingleExecDialog(
    termuxLabel: String,
    termuxAvailable: Boolean,
    termuxDiagnostic: String?,
    running: Boolean,
    result: ShellExecResult?,
    onExecute: (runtime: ShellRuntimeType, command: String) -> Unit,
    onOpenExternalTermux: () -> Unit,
    onDismiss: () -> Unit,
) {
    var runtime by remember {
        mutableStateOf(if (termuxAvailable) ShellRuntimeType.termux else ShellRuntimeType.local)
    }
    var command by remember { mutableStateOf("uname -a && id") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("单次命令执行 / Termux 调用") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = runtime == ShellRuntimeType.local,
                        onClick = { runtime = ShellRuntimeType.local },
                        label = { Text("本地 Shell") },
                    )
                    FilterChip(
                        selected = runtime == ShellRuntimeType.termux,
                        onClick = { runtime = ShellRuntimeType.termux },
                        label = { Text(termuxLabel) },
                    )
                }
                if (runtime == ShellRuntimeType.termux && !termuxDiagnostic.isNullOrBlank()) {
                    Text(
                        text = termuxDiagnostic,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text("命令 / 脚本") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (result != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "exit=${result.exitCode} · ${result.durationMs}ms · ${result.runtime}",
                                style = MaterialTheme.typography.labelSmall,
                                color =
                                    if (result.ok) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.error,
                            )
                            if (!result.error.isNullOrBlank()) {
                                Text(
                                    result.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            if (result.stdout.isNotBlank()) {
                                Text(
                                    result.stdout.take(4000),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                            }
                            if (result.stderr.isNotBlank()) {
                                Text(
                                    result.stderr.take(2000),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (termuxAvailable) {
                    TextButton(onClick = onOpenExternalTermux) { Text("打开 Termux") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
        confirmButton = {
            Button(
                enabled = !running && command.isNotBlank(),
                onClick = { onExecute(runtime, command) },
            ) {
                Text(if (running) "执行中..." else "执行")
            }
        },
    )
}

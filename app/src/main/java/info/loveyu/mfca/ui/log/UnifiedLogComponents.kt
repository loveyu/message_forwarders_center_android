package info.loveyu.mfca.ui.log

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.ui.theme.LogDebugColor
import info.loveyu.mfca.ui.theme.LogErrorColor
import info.loveyu.mfca.ui.theme.LogInfoColor
import info.loveyu.mfca.ui.theme.LogWarnColor
import info.loveyu.mfca.util.LogEntry
import info.loveyu.mfca.util.LogLevel

/** 顶部日志来源横向切换芯片栏。 */
@Composable
internal fun UnifiedLogSourceTabs(
    selected: UnifiedLogSource,
    onSelect: (UnifiedLogSource) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        UnifiedLogSource.entries.forEach { src ->
            FilterChip(
                selected = selected == src,
                onClick = { onSelect(src) },
                label = { Text(src.label) },
            )
        }
    }
}

/** 根据当前日志来源展示对应的轻量筛选条。 */
@Composable
internal fun UnifiedLogFilterBar(
    source: UnifiedLogSource,
    totalCount: Int,
    stderrOrWarnCount: Int,
    dnsCount: Int,
    onlyStderrOrWarn: Boolean,
    onlyDns: Boolean,
    udp2rawNames: List<String>,
    selectedUdp2Raw: String?,
    onSelectAll: () -> Unit,
    onToggleDns: () -> Unit,
    onToggleStderrOrWarn: () -> Unit,
    onSelectUdp2Raw: (String) -> Unit,
) {
    if (source == UnifiedLogSource.SYSTEM) return
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (source) {
            UnifiedLogSource.M2M, UnifiedLogSource.BRIDGE -> {
                FilterChip(selected = !onlyStderrOrWarn && !onlyDns, onClick = onSelectAll, label = { Text("全部 ($totalCount)") })
                if (source == UnifiedLogSource.M2M) {
                    FilterChip(selected = onlyDns, onClick = onToggleDns, label = { Text("DNS ($dnsCount)") })
                }
                FilterChip(selected = onlyStderrOrWarn, onClick = onToggleStderrOrWarn, label = { Text("仅 stderr ($stderrOrWarnCount)") })
            }
            UnifiedLogSource.SYNCTHING -> {
                FilterChip(selected = !onlyStderrOrWarn, onClick = onSelectAll, label = { Text("全部 ($totalCount)") })
                FilterChip(selected = onlyStderrOrWarn, onClick = onToggleStderrOrWarn, label = { Text("警告/错误 ($stderrOrWarnCount)") })
            }
            UnifiedLogSource.UDP2RAW -> {
                udp2rawNames.forEach { name ->
                    FilterChip(selected = selectedUdp2Raw == name, onClick = { onSelectUdp2Raw(name) }, label = { Text(name) })
                }
            }
            UnifiedLogSource.SYSTEM -> Unit
        }
    }
}

/** 单行系统日志项（点击直接复制）。 */
@Composable
internal fun SystemLogRow(entry: LogEntry) {
    val context = LocalContext.current
    val color =
        when (entry.level) {
            LogLevel.ERROR -> LogErrorColor
            LogLevel.WARN -> LogWarnColor
            LogLevel.INFO -> LogInfoColor
            LogLevel.DEBUG -> LogDebugColor
        }
    PlainLogRow(text = entry.formatted, color = color, context = context)
}

/** 通用等宽文本日志行（Syncthing / udp2raw，按级别关键字着色，点击复制）。 */
@Composable
internal fun PlainLogRow(text: String, color: Color, context: Context = LocalContext.current) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp),
        color = color,
        softWrap = true,
        modifier =
            Modifier.fillMaxWidth().padding(vertical = 2.dp).pointerInput(text) {
                detectTapGestures(
                    onTap = { copyLogText(context, "log_line", text, "已复制") },
                )
            },
    )
}

internal fun syncthingLineColor(text: String, defaultColor: Color): Color =
    when {
        text.contains(" ERR ") || text.contains(" FTL ") -> LogErrorColor
        text.contains(" WRN ") -> LogWarnColor
        else -> defaultColor
    }

@Composable
internal fun UnifiedLogOverflowMenu(
    expanded: Boolean,
    source: UnifiedLogSource,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    onExportVpnDiagnostics: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("清空 ${source.label} 日志") },
            onClick = {
                onDismiss()
                onClear()
            },
        )
        if (source == UnifiedLogSource.M2M || source == UnifiedLogSource.BRIDGE) {
            DropdownMenuItem(
                text = { Text("导出 VPN 诊断信息") },
                onClick = {
                    onDismiss()
                    onExportVpnDiagnostics()
                },
            )
        }
    }
}

@Composable
internal fun ClearLogConfirmDialog(
    sourceLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("清空 $sourceLabel 日志") },
        text = { Text("确定要清空当前 $sourceLabel 日志吗？") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("清空") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private const val MAX_CLIPBOARD_UTF8_BYTES = 128 * 1024

internal fun copyLogText(context: Context, label: String, text: String, toast: String) {
    // 按 UTF-8 字节上限安全截断，防止大段中文日志超过 Android 1MB Binder 事务上限触发 TransactionTooLargeException
    val bytes = text.toByteArray(Charsets.UTF_8)
    val truncated = bytes.size > MAX_CLIPBOARD_UTF8_BYTES
    val clipped =
        if (!truncated) {
            text
        } else {
            var start = bytes.size - MAX_CLIPBOARD_UTF8_BYTES
            // 跳过 UTF-8 多字节序列的延续字节（10xxxxxx），避免截断产生乱码
            while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) start++
            String(bytes, start, bytes.size - start, Charsets.UTF_8)
        }
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    runCatching {
        cm.setPrimaryClip(ClipData.newPlainText(label, clipped))
        Toast.makeText(context, if (truncated) "日志过长，已复制末尾约 128KB" else toast, Toast.LENGTH_SHORT).show()
    }.onFailure {
        Toast.makeText(context, "复制失败：内容超出系统剪贴板限制", Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun UnifiedLogListContent(
    source: UnifiedLogSource,
    selectedUdp2Raw: String?,
    hasEverStarted: Boolean,
    systemLogs: List<LogEntry>,
    visibleFileLines: List<info.loveyu.mfca.m2m.models.LogLine>,
    listState: androidx.compose.foundation.lazy.LazyListState,
) {
    val itemCount = if (source == UnifiedLogSource.SYSTEM) systemLogs.size else visibleFileLines.size
    if (itemCount == 0) {
        androidx.compose.foundation.layout.Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.Center,
        ) {
            Text(
                text =
                    when {
                        source == UnifiedLogSource.UDP2RAW && selectedUdp2Raw.isNullOrBlank() -> "当前配置未定义 udp2raw 实例"
                        source != UnifiedLogSource.SYSTEM && !hasEverStarted -> "${source.label} 尚未启动过"
                        else -> "暂无日志"
                    },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val defaultTextColor = MaterialTheme.colorScheme.onSurface
    androidx.compose.foundation.lazy.LazyColumn(
        state = listState,
        modifier =
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f))
                .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        if (source == UnifiedLogSource.SYSTEM) {
            items(systemLogs, key = { it.id }) { entry -> SystemLogRow(entry) }
        } else if (source == UnifiedLogSource.M2M || source == UnifiedLogSource.BRIDGE) {
            items(count = visibleFileLines.size, key = { it }) { idx ->
                info.loveyu.mfca.m2m.ui.LogLineItem(line = visibleFileLines[idx], index = idx)
            }
        } else {
            items(count = visibleFileLines.size, key = { it }) { idx ->
                val text = visibleFileLines[idx].text
                val color =
                    if (source == UnifiedLogSource.SYNCTHING) syncthingLineColor(text, defaultTextColor)
                    else defaultTextColor
                PlainLogRow(text = text, color = color)
            }
        }
    }
}

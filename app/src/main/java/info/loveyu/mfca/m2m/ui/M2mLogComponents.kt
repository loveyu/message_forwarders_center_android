package info.loveyu.mfca.m2m.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.models.LogLine
import info.loveyu.mfca.ui.theme.LogDebugColor
import info.loveyu.mfca.ui.theme.LogErrorColor
import info.loveyu.mfca.ui.theme.LogInfoColor
import info.loveyu.mfca.ui.theme.LogWarnColor

private val M2M_LINE_REGEX =
    Regex("""^\d{4}-\d{2}-\d{2}T(\d{2}:\d{2}:\d{2})(?:\.(\d+))?(?:Z|[+-]\d{2}:\d{2})\s+(?:\[([a-zA-Z]+)]\s+)?(.*)$""")
private val M2M_CONN_REGEX =
    Regex("""^\[([A-Za-z0-9]+)]\s+(\S+)\s+-->\s+(\S+)\s+(match\s+.+?|doesn't match any rule)\s+using\s+(.+)$""")

@Composable
fun LogLineItem(line: LogLine, index: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val formatted =
        remember(line.text, line.isStderr, colorScheme.onSurface, colorScheme.onSurfaceVariant, colorScheme.primary) {
            formatLogLine(
                line = line,
                textColor = colorScheme.onSurface,
                mutedColor = colorScheme.onSurfaceVariant,
                proxyColor = colorScheme.primary,
            )
        }
    Text(
        text = formatted,
        style =
            MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            ),
        softWrap = true,
        modifier =
            modifier.fillMaxWidth().padding(vertical = 2.dp).pointerInput(index, line.text) {
                detectTapGestures(
                    onLongPress = {
                        val cm =
                            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        // 复制保留原始完整行，避免丢失源端口与完整时间戳
                        cm.setPrimaryClip(ClipData.newPlainText("log_line", line.text))
                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                    },
                )
            },
    )
}

private fun formatLogLine(
    line: LogLine,
    textColor: Color,
    mutedColor: Color,
    proxyColor: Color,
): AnnotatedString = buildAnnotatedString {
    val match = M2M_LINE_REGEX.matchEntire(line.text)
    if (match == null) {
        withStyle(SpanStyle(color = if (line.isStderr) LogErrorColor else textColor)) {
            append(line.text)
        }
        return@buildAnnotatedString
    }

    val timePart = match.groupValues[1]
    val fracPart = match.groupValues[2]
    val levelRaw = match.groupValues[3].lowercase()
    val body = match.groupValues[4]

    // 简化 RFC3339 纳秒时间戳为 HH:mm:ss.SSS
    val shortTime =
        if (fracPart.isNotEmpty()) {
            "$timePart.${fracPart.padEnd(3, '0').take(3)}"
        } else {
            timePart
        }
    withStyle(SpanStyle(color = mutedColor.copy(alpha = 0.8f))) {
        append(shortTime)
        append(' ')
    }

    val (levelLabel, levelColor) =
        when (levelRaw) {
            "error", "err" -> "ERR" to LogErrorColor
            "fatal" -> "FTL" to LogErrorColor
            "warning", "warn" -> "WRN" to LogWarnColor
            "debug" -> "DBG" to LogDebugColor
            "info" -> "INF" to LogInfoColor
            "" -> if (line.isStderr) "ERR" to LogErrorColor else "" to mutedColor
            else -> levelRaw.take(3).uppercase() to mutedColor
        }
    if (levelLabel.isNotEmpty()) {
        withStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Bold)) {
            append(levelLabel)
            append(' ')
        }
    }

    val connMatch = M2M_CONN_REGEX.matchEntire(body)
    if (connMatch != null) {
        val proto = connMatch.groupValues[1].uppercase()
        val dst = connMatch.groupValues[3]
        val reasonRaw = connMatch.groupValues[4]
        val target = connMatch.groupValues[5].trim()

        withStyle(SpanStyle(color = LogDebugColor, fontWeight = FontWeight.SemiBold)) {
            append('[')
            append(proto)
            append("] ")
        }
        withStyle(SpanStyle(color = textColor, fontWeight = FontWeight.Medium)) {
            append(dst)
        }
        append(' ')

        val shortReason =
            when {
                reasonRaw == "doesn't match any rule" -> "no-match"
                reasonRaw.startsWith("match ") -> reasonRaw.removePrefix("match ")
                else -> reasonRaw
            }
        withStyle(SpanStyle(color = mutedColor)) {
            append(shortReason)
            append(" → ")
        }

        val targetUpper = target.uppercase()
        val targetColor =
            when {
                targetUpper == "DIRECT" -> LogInfoColor
                targetUpper.contains("REJECT") ||
                    targetUpper.contains("BLOCK") ||
                    targetUpper.contains("DROP") -> LogErrorColor
                else -> proxyColor
            }
        withStyle(SpanStyle(color = targetColor, fontWeight = FontWeight.Bold)) {
            append(target)
        }
    } else {
        val bodyColor =
            when {
                line.isStderr || levelRaw == "error" || levelRaw == "err" || levelRaw == "fatal" ->
                    LogErrorColor
                levelRaw == "warning" || levelRaw == "warn" -> LogWarnColor
                else -> textColor
            }
        withStyle(SpanStyle(color = bodyColor)) {
            append(body)
        }
    }
}

@Composable
fun LogOverflowMenu(
    expanded: Boolean,
    sourceLabel: String,
    onDismiss: () -> Unit,
    onClearLogs: () -> Unit,
    onExportDiagnostics: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("清空 $sourceLabel 日志") },
            onClick = {
                onDismiss()
                onClearLogs()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.vpn_export_diagnostics)) },
            onClick = {
                onDismiss()
                onExportDiagnostics()
            },
        )
    }
}

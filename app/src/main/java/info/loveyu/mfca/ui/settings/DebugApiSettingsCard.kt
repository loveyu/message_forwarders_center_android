package info.loveyu.mfca.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.debug.DebugApiState
import info.loveyu.mfca.ui.component.copyTextSafely
import java.util.Locale
import kotlinx.coroutines.delay

/** 系统设置页：远程调试 API 开关、连接信息与自动关闭倒计时卡片。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DebugApiSettingsCard(
    state: DebugApiState,
    onToggle: (Boolean) -> Unit,
    onExtend: () -> Unit,
    onRegenerateToken: () -> Unit,
) {
    val context = LocalContext.current
    var showRegenConfirm by remember { mutableStateOf(false) }
    var remainingMs by remember(state.isRunning, state.expiresAtMs) {
        mutableLongStateOf(state.remainingMs())
    }

    LaunchedEffect(state.isRunning, state.expiresAtMs) {
        while (state.isRunning && state.expiresAtMs > 0L) {
            remainingMs = state.remainingMs()
            if (remainingMs <= 0L) break
            delay(1_000L)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("远程调试 API")
                Switch(checked = state.isRunning, onCheckedChange = onToggle)
            }
            Text(
                text = "默认关闭。开启后自动绑定局域网随机可用端口并生成随机 Token，默认 1 小时后自动关闭；端口与 Token 自动保留复用，端口占用时自动轮换。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            state.lastError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (state.isRunning) {
                HorizontalDivider()

                val primaryUrl = buildPrimaryUrl(state)
                val adbForwardCmd = "adb forward tcp:${state.port} tcp:${state.port}"

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "运行中 · 剩余 ${formatCountdown(remainingMs)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    TextButton(onClick = onExtend) { Text("延长 1 小时") }
                }

                val urls =
                    if (state.lanAddresses.isNotEmpty()) {
                        state.lanAddresses.map { "http://$it:${state.port}" }
                    } else {
                        listOf("http://127.0.0.1:${state.port}")
                    }
                Text(
                    text = "地址: ${urls.joinToString(" / ")}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                Text(
                    text = "ADB 转发: $adbForwardCmd",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Token: ${state.token}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val webUrl = "$primaryUrl/#token=${state.token}"
                            copyText(context, "Web 控制台链接", webUrl)
                        },
                    ) {
                        Text("复制 Web 链接")
                    }
                    OutlinedButton(
                        onClick = { copyText(context, "调试地址", primaryUrl) },
                    ) {
                        Text("复制地址")
                    }
                    OutlinedButton(
                        onClick = { copyText(context, "调试 Token", state.token) },
                    ) {
                        Text("复制 Token")
                    }
                    OutlinedButton(
                        onClick = {
                            val envSnippet =
                                "export FG_DEBUG_URL=\"$primaryUrl\" FG_DEBUG_PORT=\"${state.port}\" FG_DEBUG_TOKEN=\"${state.token}\""
                            copyText(context, "CLI 环境变量", envSnippet)
                        },
                    ) {
                        Text("复制 CLI 配置")
                    }
                    TextButton(onClick = { showRegenConfirm = true }) { Text("重置 Token") }
                }
            } else if (state.port > 0 || state.token.isNotBlank()) {
                val hint = buildString {
                    if (state.port > 0) append("保留端口: ${state.port}")
                    if (state.token.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append("已保留 Token（下次开启优先复用）")
                    }
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showRegenConfirm) {
        AlertDialog(
            onDismissRequest = { showRegenConfirm = false },
            title = { Text("确认重置调试 Token") },
            text = { Text("重置后原有 Token 与 Web GUI 会话将立即失效，所有已连接的 PC 控制台和 CLI 需重新认证。确定继续吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRegenConfirm = false
                        onRegenerateToken()
                    },
                ) { Text("确认重置", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showRegenConfirm = false }) { Text("取消") }
            },
        )
    }
}

private fun buildPrimaryUrl(state: DebugApiState): String {
    val host = state.lanAddresses.firstOrNull() ?: "127.0.0.1"
    return "http://$host:${state.port}"
}

private fun formatCountdown(remainingMs: Long): String {
    val totalSec = (remainingMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSec / 60L
    val seconds = totalSec % 60L
    return String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
}

private fun copyText(context: Context, label: String, text: String) {
    copyTextSafely(context, label, text, successMsg = "已复制 $label")
}

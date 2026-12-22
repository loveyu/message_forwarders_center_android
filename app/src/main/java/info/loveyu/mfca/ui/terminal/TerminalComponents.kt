package info.loveyu.mfca.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.shell.TerminalSessionInfo

internal val TerminalBarBg = Color(0xFF161B22)
internal val TerminalCanvasBg = Color(0xFF0D1117)
internal val TerminalKeyBg = Color(0xFF21262D)
internal val TerminalKeyActiveBg = Color(0xFF1F6FEB)
internal val TerminalTextPrimary = Color(0xFFE6EDF3)
internal val TerminalTextMuted = Color(0xFF8B949E)

/** 左侧滑出的 Shell 会话抽屉（类 Termux 风格，不占主界面垂直高度）。 */
@Composable
internal fun TerminalSessionDrawerSheet(
    sessions: List<TerminalSessionInfo>,
    activeSessionId: String?,
    fontSizeSp: Int,
    onSelectSession: (String) -> Unit,
    onCloseSession: (String) -> Unit,
    onCreateSession: () -> Unit,
    onFontSizeDelta: (Int) -> Unit,
    onOpenSingleExec: () -> Unit,
) {
    ModalDrawerSheet(
        drawerContainerColor = TerminalBarBg,
        drawerContentColor = TerminalTextPrimary,
        modifier = Modifier.width(276.dp).fillMaxHeight(),
    ) {
        Column(
            modifier =
                Modifier.fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "终端会话 (${sessions.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = TerminalTextPrimary,
                )
                Button(
                    onClick = onCreateSession,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = TerminalKeyActiveBg,
                            contentColor = Color.White,
                        ),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("新建", fontSize = 12.sp)
                }
            }

            HorizontalDivider(color = Color(0xFF30363D))

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(sessions, key = { it.id }) { session ->
                    val selected = session.id == activeSessionId
                    Surface(
                        color = if (selected) Color(0xFF1F2937) else TerminalCanvasBg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth().clickable { onSelectSession(session.id) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier =
                                    Modifier.size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (session.alive) Color(0xFF3FB950) else Color(0xFFD29922),
                                        ),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (session.alive) session.title else "${session.title} (已退出)",
                                    color = TerminalTextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "PID ${session.pid} · ${session.cols}x${session.rows}",
                                    color = TerminalTextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                )
                            }
                            IconButton(
                                onClick = { onCloseSession(session.id) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "关闭会话",
                                    tint = TerminalTextMuted,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = Color(0xFF30363D))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("字号 ${fontSizeSp}sp", fontSize = 12.sp, color = TerminalTextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    KeyButton("A-") { onFontSizeDelta(-1) }
                    KeyButton("A+") { onFontSizeDelta(1) }
                }
            }

            OutlinedButton(
                onClick = onOpenSingleExec,
                modifier = Modifier.fillMaxWidth().height(36.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Termux / 单次命令执行", fontSize = 12.sp, color = TerminalTextPrimary)
            }
        }
    }
}

/** 底部紧凑暗色终端扩展键栏（ESC/TAB/CTRL/ALT/符号/方向键/粘贴）。 */
@Composable
internal fun TerminalExtraKeysBar(
    ctrlActive: Boolean,
    altActive: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendSequence: (String) -> Unit,
    onSelectText: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
) {
    Surface(
        color = TerminalBarBg,
        modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            KeyButton("ESC") { onSendSequence("\u001B") }
            KeyButton("TAB") { onSendSequence("\t") }
            KeyButton("CTRL", active = ctrlActive, onClick = onToggleCtrl)
            KeyButton("ALT", active = altActive, onClick = onToggleAlt)
            KeyButton("^C") { onSendSequence("\u0003") }
            KeyButton("^D") { onSendSequence("\u0004") }
            KeyButton("^L") { onSendSequence("\u000C") }
            KeyButton("↑") { onSendSequence("\u001B[A") }
            KeyButton("↓") { onSendSequence("\u001B[B") }
            KeyButton("←") { onSendSequence("\u001B[D") }
            KeyButton("→") { onSendSequence("\u001B[C") }
            KeyButton("/") { onSendSequence("/") }
            KeyButton("-") { onSendSequence("-") }
            KeyButton("|") { onSendSequence("|") }
            KeyButton("~") { onSendSequence("~") }
            KeyButton("选字", onClick = onSelectText)
            KeyButton("复制", onClick = onCopy)
            KeyButton("粘贴", onClick = onPaste)
        }
    }
}

@Composable
private fun KeyButton(
    label: String,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(6.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = if (active) TerminalKeyActiveBg else TerminalKeyBg,
                contentColor = if (active) Color.White else TerminalTextPrimary,
            ),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
        modifier = Modifier.height(30.dp),
    ) {
        Text(label, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

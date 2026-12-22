package info.loveyu.mfca.ui.terminal

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 38dp 超紧凑暗色终端顶栏：点击左侧或左滑呼出会话抽屉，右侧保留高频操作。 */
@Composable
internal fun TerminalCompactTopBar(
    title: String,
    sessionCount: Int,
    onOpenDrawer: () -> Unit,
    onOpenQuickCommands: () -> Unit,
    onOpenSingleExec: () -> Unit,
    onBack: () -> Unit,
) {
    Surface(color = TerminalBarBg, modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            IconButton(onClick = onOpenDrawer, modifier = Modifier.size(34.dp)) {
                Icon(
                    Icons.Default.Menu,
                    contentDescription = "会话列表",
                    tint = TerminalTextPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }

            Row(
                modifier =
                    Modifier.weight(1f)
                        .clickable(onClick = onOpenDrawer)
                        .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    color = TerminalTextPrimary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sessionCount > 1) {
                    Surface(color = TerminalKeyBg, shape = RoundedCornerShape(4.dp)) {
                        Text(
                            text = "$sessionCount",
                            color = TerminalTextMuted,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            TextButton(
                onClick = onOpenQuickCommands,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(30.dp),
            ) {
                Text("快捷", color = TerminalTextPrimary, fontSize = 12.sp)
            }

            IconButton(onClick = onOpenSingleExec, modifier = Modifier.size(34.dp)) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = "Termux/单次执行",
                    tint = TerminalTextPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }

            IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = TerminalTextMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

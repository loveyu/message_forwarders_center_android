@file:OptIn(ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.shell.CliPluginManager
import info.loveyu.mfca.shell.ShellEnvironmentInspector

/**
 * 终端与外部 Termux / 专用包插件配置卡片。
 *
 * 允许自定义目标包名、Service 类名、Action、权限与默认工作目录，便于对接官方 Termux 或第三方专用包。
 */
@Composable
internal fun TermuxSettingsCard() {
    val context = LocalContext.current

    var refreshTick by remember { mutableIntStateOf(0) }
    val status = remember(refreshTick) { ShellEnvironmentInspector.inspect(context) }
    val cliStatus = remember(refreshTick) { CliPluginManager.getStatus(context) }
    var expanded by remember { mutableStateOf(false) }

    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshTick++
            Toast.makeText(
                context,
                if (granted) "已授予 Termux 命令执行权限" else "未授予权限，请到系统应用权限页手动开启",
                Toast.LENGTH_SHORT,
            ).show()
        }

    val termuxStateLabel =
        when {
            !status.termuxInstalled -> "未安装"
            !status.termuxPermissionGranted -> "待授权"
            else -> "就绪"
        }
    val cliLabel =
        when {
            cliStatus.running -> "${cliStatus.commands.size} 条命令"
            cliStatus.installed -> "已安装"
            else -> "未安装"
        }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("终端与 Termux 插件", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "配置")
                    Icon(
                        imageVector =
                            if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TermuxStatusBadge("Shell: ${if (status.zshAvailable) "zsh" else "sh"}", ready = true)
                TermuxStatusBadge("PTY: ${if (status.ptyAvailable) "就绪" else "不可用"}", ready = status.ptyAvailable)
                TermuxStatusBadge("CLI 插件: $cliLabel", ready = cliStatus.installed || cliStatus.running)
                TermuxStatusBadge(
                    "Termux: $termuxStateLabel",
                    ready = status.termuxInstalled && status.termuxPermissionGranted,
                )
            }

            if (status.termuxInstalled && !status.termuxPermissionGranted && status.config.permission.isNotBlank()) {
                Button(
                    onClick = { permLauncher.launch(status.config.permission) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("申请 Termux 执行权限")
                }
            }

            if (expanded) {
                TermuxSettingsExpandedForm(
                    refreshTick = refreshTick,
                    initialConfig = status.config,
                    termuxInstalled = status.termuxInstalled,
                    onConfigUpdated = { refreshTick++ },
                )
            }
        }
    }
}

@Composable
private fun TermuxStatusBadge(label: String, ready: Boolean) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color =
                if (ready) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

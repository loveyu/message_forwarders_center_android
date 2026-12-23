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
import androidx.compose.runtime.LaunchedEffect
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
import info.loveyu.mfca.shell.CliPluginStatus
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellEnvironmentStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 终端与外部 Termux / 专用包插件配置卡片。
 *
 * 允许自定义目标包名、Service 类名、Action、权限与默认工作目录，便于对接官方 Termux 或第三方专用包。
 */
@Composable
internal fun TermuxSettingsCard() {
    val context = LocalContext.current

    var refreshTick by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<ShellEnvironmentStatus?>(null) }
    var cliStatus by remember { mutableStateOf<CliPluginStatus?>(null) }
    var expanded by remember { mutableStateOf(false) }

    LaunchedEffect(refreshTick) {
        val (envSnap, cliSnap) =
            withContext(Dispatchers.IO) {
                ShellEnvironmentInspector.inspect(context) to CliPluginManager.getStatus(context)
            }
        status = envSnap
        cliStatus = cliSnap
    }

    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshTick++
            Toast.makeText(
                context,
                if (granted) "已授予 Termux 命令执行权限" else "未授予权限，请到系统应用权限页手动开启",
                Toast.LENGTH_SHORT,
            ).show()
        }

    val curStatus = status
    val curCli = cliStatus
    val termuxStateLabel =
        when {
            curStatus == null -> "检测中…"
            !curStatus.termuxInstalled -> "未安装"
            !curStatus.termuxPermissionGranted -> "待授权"
            else -> "就绪"
        }
    val cliLabel =
        when {
            curCli == null -> "检测中…"
            curCli.running -> "${curCli.commands.size} 条命令"
            curCli.installed -> "已安装"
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
                TermuxStatusBadge("Shell: ${if (curStatus?.zshAvailable == true) "zsh" else "sh"}", ready = true)
                TermuxStatusBadge(
                    "PTY: ${if (curStatus?.ptyAvailable == true) "就绪" else if (curStatus == null) "检测中" else "不可用"}",
                    ready = curStatus?.ptyAvailable == true,
                )
                TermuxStatusBadge("CLI 插件: $cliLabel", ready = curCli?.installed == true || curCli?.running == true)
                TermuxStatusBadge(
                    "Termux: $termuxStateLabel",
                    ready = curStatus?.termuxInstalled == true && curStatus.termuxPermissionGranted,
                )
            }

            if (curStatus != null && curStatus.termuxInstalled && !curStatus.termuxPermissionGranted && curStatus.config.permission.isNotBlank()) {
                Button(
                    onClick = { permLauncher.launch(curStatus.config.permission) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("申请 Termux 执行权限")
                }
            }

            if (expanded && curStatus != null) {
                TermuxSettingsExpandedForm(
                    refreshTick = refreshTick,
                    initialConfig = curStatus.config,
                    termuxInstalled = curStatus.termuxInstalled,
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

package info.loveyu.mfca.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.shell.CliPluginManager
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.shell.TermuxPluginConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 终端与外部 Termux / 专用包插件配置卡片。
 *
 * 允许自定义目标包名、Service 类名、Action、权限与默认工作目录，便于对接官方 Termux 或第三方专用包。
 */
@Composable
internal fun TermuxSettingsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var refreshTick by remember { mutableIntStateOf(0) }
    val status = remember(refreshTick) { ShellEnvironmentInspector.inspect(context) }
    val cliStatus = remember(refreshTick) { CliPluginManager.getStatus(context) }

    var expanded by remember { mutableStateOf(false) }
    var cliSource by remember { mutableStateOf("") }
    var installingCli by remember { mutableStateOf(false) }
    var defaultRuntime by remember(refreshTick) { mutableStateOf(status.config.defaultRuntime) }
    var packageName by remember(refreshTick) { mutableStateOf(status.config.packageName) }
    var serviceClass by remember(refreshTick) { mutableStateOf(status.config.serviceClass) }
    var runCommandAction by remember(refreshTick) { mutableStateOf(status.config.runCommandAction) }
    var permission by remember(refreshTick) { mutableStateOf(status.config.permission) }
    var workDir by remember(refreshTick) { mutableStateOf(status.config.workDir) }
    var testing by remember { mutableStateOf(false) }

    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshTick++
            Toast.makeText(
                context,
                if (granted) "已授予 Termux 命令执行权限" else "未授予权限，请到系统应用权限页手动开启",
                Toast.LENGTH_SHORT,
            ).show()
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("终端与 Termux 插件", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text =
                            "Shell: ${if (status.zshAvailable) "zsh" else "sh"} · " +
                                "PTY: ${if (status.ptyAvailable) "就绪" else "不可用"} · " +
                                "CLI插件: ${if (cliStatus.running) "${cliStatus.commands.size}命令" else if (cliStatus.installed) "已装" else "未装"} · " +
                                "外部[${status.config.packageName}]: " +
                                when {
                                    !status.termuxInstalled -> "未装"
                                    !status.termuxPermissionGranted -> "待授权"
                                    else -> "就绪"
                                },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "配置")
                }
            }

            if (status.termuxInstalled && !status.termuxPermissionGranted && status.config.permission.isNotBlank()) {
                Button(
                    onClick = { permLauncher.launch(status.config.permission) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("申请权限: ${status.config.permission}")
                }
            }

            if (expanded) {
                OutlinedTextField(
                    value = cliSource,
                    onValueChange = { cliSource = it },
                    label = { Text("CLI 插件 (libcli_plugin.so URL 或本地路径)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        enabled = !installingCli && cliSource.isNotBlank(),
                        onClick = {
                            installingCli = true
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        CliPluginManager.installAndStart(context, cliSource)
                                    }
                                installingCli = false
                                refreshTick++
                                val msg =
                                    res.fold(
                                        onSuccess = { s ->
                                            if (s.running) "CLI 插件已就绪（${s.commands.size} 条命令）"
                                            else "CLI 插件已安装，重启应用生效"
                                        },
                                        onFailure = { e -> "安装失败: ${e.message}" },
                                    )
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (installingCli) "安装中..." else "安装/更新 CLI 插件")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = defaultRuntime == ShellRuntimeType.local,
                        onClick = { defaultRuntime = ShellRuntimeType.local },
                        label = { Text("默认本地 Shell") },
                    )
                    FilterChip(
                        selected = defaultRuntime == ShellRuntimeType.termux,
                        onClick = { defaultRuntime = ShellRuntimeType.termux },
                        label = { Text("默认 Termux") },
                    )
                }

                OutlinedTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    label = { Text("目标包名（默认 com.termux，可填专用包）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = serviceClass,
                    onValueChange = { serviceClass = it },
                    label = { Text("Service 类名（留空默认 <包名>.app.RunCommandService）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = runCommandAction,
                    onValueChange = { runCommandAction = it },
                    label = { Text("RUN_COMMAND Action") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = permission,
                    onValueChange = { permission = it },
                    label = { Text("权限名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = workDir,
                    onValueChange = { workDir = it },
                    label = { Text("默认工作目录（留空自动推导）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            TermuxPluginConfig.save(
                                context,
                                TermuxPluginConfig(
                                    defaultRuntime = defaultRuntime,
                                    packageName = packageName,
                                    serviceClass = serviceClass,
                                    runCommandAction = runCommandAction,
                                    permission = permission,
                                    workDir = workDir,
                                ),
                            )
                            refreshTick++
                            Toast.makeText(context, "已保存终端与 Termux 配置", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("保存配置")
                    }
                    OutlinedButton(
                        enabled = !testing && status.termuxInstalled,
                        onClick = {
                            testing = true
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        ShellCommandExecutor.execute(
                                            context,
                                            ShellExecRequest(
                                                command = "id && uname -m",
                                                runtime = ShellRuntimeType.termux,
                                                timeoutMs = 8_000L,
                                            ),
                                        )
                                    }
                                testing = false
                                val msg =
                                    if (res.ok) "Termux 连通成功: ${res.stdout.trim().take(80)}"
                                    else "测试失败: ${res.error ?: res.stderr.take(120)}"
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        },
                    ) {
                        Text(if (testing) "测试中..." else "测试连通")
                    }
                }
            }
        }
    }
}

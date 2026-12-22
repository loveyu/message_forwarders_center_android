package info.loveyu.mfca.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.shell.CliPluginManager
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.shell.TermuxPluginConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 终端与外部 Termux 卡片的展开表单区（CLI 插件安装 + 外部 Termux 参数与连通测试）。 */
@Composable
internal fun TermuxSettingsExpandedForm(
    refreshTick: Int,
    initialConfig: TermuxPluginConfig,
    termuxInstalled: Boolean,
    onConfigUpdated: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var cliSource by remember { mutableStateOf("") }
    var installingCli by remember { mutableStateOf(false) }
    var defaultRuntime by remember(refreshTick) { mutableStateOf(initialConfig.defaultRuntime) }
    var packageName by remember(refreshTick) { mutableStateOf(initialConfig.packageName) }
    var serviceClass by remember(refreshTick) { mutableStateOf(initialConfig.serviceClass) }
    var runCommandAction by remember(refreshTick) { mutableStateOf(initialConfig.runCommandAction) }
    var permission by remember(refreshTick) { mutableStateOf(initialConfig.permission) }
    var workDir by remember(refreshTick) { mutableStateOf(initialConfig.workDir) }
    var testing by remember { mutableStateOf(false) }

    HorizontalDivider()

    Text(
        text = "CLI 工具集插件",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = cliSource,
        onValueChange = { cliSource = it },
        label = { Text("libcli_plugin.so 下载地址或本地路径") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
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
                onConfigUpdated()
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
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (installingCli) "安装中..." else "安装/更新 CLI 插件")
    }

    HorizontalDivider()

    Text(
        text = "默认环境与外部 Termux",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
        label = { Text("目标包名（默认 com.termux）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = serviceClass,
        onValueChange = { serviceClass = it },
        label = { Text("Service 类名（留空默认 RunCommandService）") },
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
                onConfigUpdated()
                Toast.makeText(context, "已保存终端与 Termux 配置", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.weight(1f),
        ) {
            Text("保存配置")
        }
        OutlinedButton(
            enabled = !testing && termuxInstalled,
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
            modifier = Modifier.weight(1f),
        ) {
            Text(if (testing) "测试中..." else "测试连通")
        }
    }
}

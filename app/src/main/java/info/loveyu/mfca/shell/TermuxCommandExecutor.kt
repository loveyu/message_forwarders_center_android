package info.loveyu.mfca.shell

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import info.loveyu.mfca.util.LogManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 外部 Termux / 兼容专用包命令执行器。
 *
 * 通过标准 `RUN_COMMAND` Service Intent 启动目标包，并以显式 `PendingIntent`
 * 接收 [TermuxCommandResultReceiver] 回传的 `stdout` / `stderr` / `exitCode`。
 */
internal object TermuxCommandExecutor {
    private const val TAG = "SHELL_TERMUX"
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

    private val pendingIntentSeq = AtomicInteger(1)
    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun execute(context: Context?, request: ShellExecRequest): ShellExecResult {
        val startMs = System.currentTimeMillis()
        if (context == null) {
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                runtime = ShellRuntimeType.termux.name,
                error = "缺少 Android Context，无法调用外部 Termux / 专用包",
            )
        }

        val status = ShellEnvironmentInspector.inspect(context)
        if (!status.termuxInstalled) {
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error = "目标 Termux/专用包 [${status.config.packageName}] 未安装",
            )
        }
        if (!status.termuxPermissionGranted) {
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error = "未授予权限 [${status.config.permission}]，请在系统设置页申请授权",
            )
        }

        val cfg = status.config
        val (commandPath, commandArgs) = buildTermuxCommand(cfg, request)
        val workDir = request.workingDir?.takeIf { it.isNotBlank() } ?: cfg.resolvedWorkDir()

        val requestId = UUID.randomUUID().toString()
        val future = TermuxCommandResultReceiver.registerRequest(requestId)

        val callbackIntent =
            Intent(context, TermuxCommandResultReceiver::class.java).apply {
                putExtra(TermuxCommandResultReceiver.EXTRA_REQUEST_ID, requestId)
            }
        val pendingIntent =
            PendingIntent.getBroadcast(
                context,
                pendingIntentSeq.getAndIncrement(),
                callbackIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE,
            )

        val serviceIntent =
            Intent().apply {
                action = cfg.runCommandAction
                component = ComponentName(cfg.packageName, cfg.resolvedServiceClass())
                putExtra(EXTRA_COMMAND_PATH, commandPath)
                if (commandArgs.isNotEmpty()) {
                    putExtra(EXTRA_ARGUMENTS, commandArgs.toTypedArray())
                }
                if (workDir.isNotBlank()) {
                    putExtra(EXTRA_WORKDIR, workDir)
                }
                putExtra(EXTRA_BACKGROUND, request.background)
                putExtra(EXTRA_SESSION_ACTION, "0")
                putExtra(EXTRA_PENDING_INTENT, pendingIntent)
            }

        try {
            // Android 8+ 跨应用启动后台 Service：优先 startForegroundService，失败再降级 startService
            try {
                context.startForegroundService(serviceIntent)
            } catch (_: Exception) {
                context.startService(serviceIntent)
            }
        } catch (e: SecurityException) {
            TermuxCommandResultReceiver.unregisterRequest(requestId)
            LogManager.logWarn(TAG, "调用 Termux Service 被拒绝: ${e.message}")
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error = "调用目标包被系统拒绝（请检查 ${cfg.permission} 权限及目标包 allow-external-apps=true 配置）: ${e.message}",
            )
        } catch (e: Exception) {
            TermuxCommandResultReceiver.unregisterRequest(requestId)
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error = "启动目标包 [${cfg.packageName}] 服务失败: ${e.message}",
            )
        }

        return try {
            val callback = future.get(request.timeoutMs, TimeUnit.MILLISECONDS)
            val durationMs = System.currentTimeMillis() - startMs
            val (stdout, outTrunc) = truncateUtf8(callback.stdout, request.maxOutputBytes)
            val (stderr, errTrunc) = truncateUtf8(callback.stderr, request.maxOutputBytes)
            val errMsg =
                when {
                    callback.err != 0 ->
                        callback.errmsg?.takeIf { it.isNotBlank() }
                            ?: "Termux 执行错误 (err=${callback.err})"
                    else -> null
                }
            ShellExecResult(
                exitCode = callback.exitCode,
                stdout = stdout,
                stderr = stderr,
                timedOut = false,
                truncated = outTrunc || errTrunc,
                durationMs = durationMs,
                runtime = ShellRuntimeType.termux.name,
                error = errMsg,
            )
        } catch (_: TimeoutException) {
            TermuxCommandResultReceiver.unregisterRequest(requestId)
            ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                timedOut = true,
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error =
                    "等待 Termux/专用包回调超时 (${request.timeoutMs}ms)；" +
                        "请确认目标包已开启 allow-external-apps=true 且允许后台运行",
            )
        } catch (e: Exception) {
            TermuxCommandResultReceiver.unregisterRequest(requestId)
            ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = System.currentTimeMillis() - startMs,
                runtime = ShellRuntimeType.termux.name,
                error = "等待 Termux 回调异常: ${e.message}",
            )
        }
    }

    /**
     * 构造 Termux `RUN_COMMAND` 所需的 `(commandPath, arguments)`：
     * - 纯绝对可执行文件路径且无需 env/stdin 注入时，直接传递路径和参数；
     * - 否则通过 `<termux>/usr/bin/sh -c <script>` 包装，用单引号安全转义环境变量和 stdin，避免命令注入。
     */
    fun buildTermuxCommand(
        config: TermuxPluginConfig,
        request: ShellExecRequest,
    ): Pair<String, List<String>> {
        val raw = request.command.trim()
        val isPlainAbsolutePath =
            raw.startsWith("/") && !raw.any { it.isWhitespace() || it in ";|&><$`'\"\\()" }
        if (isPlainAbsolutePath && request.env.isEmpty() && request.stdin.isNullOrEmpty()) {
            return raw to request.args
        }

        val script = buildString {
            request.env.forEach { (k, v) ->
                if (ENV_KEY_REGEX.matches(k)) {
                    append("export ")
                    append(k)
                    append('=')
                    append(shellSingleQuote(v))
                    append('\n')
                }
            }
            val cmdPart = if (isPlainAbsolutePath) shellSingleQuote(raw) else raw
            val stdinVal = request.stdin
            if (!stdinVal.isNullOrEmpty()) {
                append("printf '%s' ")
                append(shellSingleQuote(stdinVal))
                append(" | ( ")
                append(cmdPart)
                append(" )")
            } else {
                append(cmdPart)
            }
        }

        val args = mutableListOf("-c", script, "--")
        args.addAll(request.args)
        return config.defaultTermuxShellPath() to args
    }

    fun shellSingleQuote(value: String): String {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    private fun truncateUtf8(text: String, maxBytes: Int): Pair<String, Boolean> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text to false
        return String(bytes, 0, maxBytes, Charsets.UTF_8) to true
    }
}

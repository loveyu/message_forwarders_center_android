package info.loveyu.mfca.shell

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** 单次非交互式命令执行请求（供规则引擎 call/output 及调试 API 共用）。 */
internal data class ShellExecRequest(
    val command: String,
    val runtime: ShellRuntimeType = ShellRuntimeType.local,
    val args: List<String> = emptyList(),
    val stdin: String? = null,
    val env: Map<String, String> = emptyMap(),
    val workingDir: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    val background: Boolean = true,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val MAX_TIMEOUT_MS = 120_000L
        const val DEFAULT_MAX_OUTPUT_BYTES = 128 * 1024
        const val MAX_OUTPUT_BYTES_LIMIT = 1024 * 1024
    }
}

/** 单次命令执行结果。 */
internal data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    val durationMs: Long = 0L,
    val runtime: String = ShellRuntimeType.local.name,
    val error: String? = null,
) {
    val ok: Boolean
        get() = error == null && !timedOut && exitCode == 0

    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("ok", ok)
            put("exitCode", exitCode)
            put("stdout", stdout)
            put("stderr", stderr)
            put("timedOut", timedOut)
            put("truncated", truncated)
            put("durationMs", durationMs)
            put("runtime", runtime)
            if (!error.isNullOrBlank()) put("error", error)
        }
    }

    fun toMap(): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>(
            "ok" to ok,
            "exitCode" to exitCode,
            "stdout" to stdout,
            "stderr" to stderr,
            "timedOut" to timedOut,
            "truncated" to truncated,
            "durationMs" to durationMs,
            "runtime" to runtime,
        )
        if (!error.isNullOrBlank()) map["error"] = error
        return map
    }
}

/**
 * 统一命令执行器：支持 `local`（内置系统 sh）与 `termux`（委托 [TermuxCommandExecutor]）。
 */
internal object ShellCommandExecutor {
    private const val MAX_CONCURRENT = 4
    private val concurrencyLimiter = Semaphore(MAX_CONCURRENT, true)

    fun execute(context: Context?, request: ShellExecRequest): ShellExecResult {
        val cmd = request.command.trim()
        if (cmd.isEmpty()) {
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                runtime = request.runtime.name,
                error = "command 不能为空",
            )
        }

        val timeoutMs = request.timeoutMs.coerceIn(500L, ShellExecRequest.MAX_TIMEOUT_MS)
        val maxOutputBytes =
            request.maxOutputBytes.coerceIn(1024, ShellExecRequest.MAX_OUTPUT_BYTES_LIMIT)
        val normalized = request.copy(command = cmd, timeoutMs = timeoutMs, maxOutputBytes = maxOutputBytes)

        val acquired =
            try {
                concurrencyLimiter.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ShellExecResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    runtime = normalized.runtime.name,
                    error = "等待命令执行槽位被中断",
                )
            }
        if (!acquired) {
            return ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                runtime = normalized.runtime.name,
                timedOut = true,
                error = "并发命令数已满（上限 $MAX_CONCURRENT），等待超时",
            )
        }

        return try {
            when (normalized.runtime) {
                ShellRuntimeType.local -> executeLocal(context, normalized)
                ShellRuntimeType.termux -> TermuxCommandExecutor.execute(context, normalized)
            }
        } finally {
            concurrencyLimiter.release()
        }
    }

    internal fun buildTermuxCommand(
        config: TermuxPluginConfig,
        request: ShellExecRequest,
    ): Pair<String, List<String>> = TermuxCommandExecutor.buildTermuxCommand(config, request)

    // ── local 执行 ──

    private fun executeLocal(context: Context?, request: ShellExecRequest): ShellExecResult {
        val startMs = System.currentTimeMillis()
        val shellPath = ShellEnvironmentInspector.resolveLocalShellPath()
        val cmdList = mutableListOf(shellPath, "-c", request.command, "--")
        cmdList.addAll(request.args)

        val pb = ProcessBuilder(cmdList)
        val env = ShellEnvironmentInspector.buildLocalEnv(context, request.env)
        pb.environment().apply {
            clear()
            putAll(env)
        }

        val workDirFile = resolveLocalWorkDir(context, request.workingDir)
        if (workDirFile != null && workDirFile.isDirectory) {
            pb.directory(workDirFile)
        }

        val process =
            try {
                pb.start()
            } catch (e: Exception) {
                return ShellExecResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    durationMs = System.currentTimeMillis() - startMs,
                    runtime = ShellRuntimeType.local.name,
                    error = "启动本地 Shell 失败: ${e.message}",
                )
            }

        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val truncated = AtomicBoolean(false)

        val stdoutThread =
            Thread({ readBounded(process.inputStream, stdoutBuf, request.maxOutputBytes, truncated) }, "fg-sh-out")
                .apply {
                    isDaemon = true
                    start()
                }
        val stderrThread =
            Thread({ readBounded(process.errorStream, stderrBuf, request.maxOutputBytes, truncated) }, "fg-sh-err")
                .apply {
                    isDaemon = true
                    start()
                }

        val stdinThread =
            Thread(
                {
                    try {
                        process.outputStream.use { out ->
                            if (!request.stdin.isNullOrEmpty()) {
                                out.write(request.stdin.toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        }
                    } catch (_: Exception) {
                        // 子进程提前退出关闭 stdin 属于正常现象
                    }
                },
                "fg-sh-in",
            ).apply {
                isDaemon = true
                start()
            }

        val finished =
            try {
                process.waitFor(request.timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                closeProcessStreams(process)
                stdoutThread.interrupt()
                stderrThread.interrupt()
                stdinThread.interrupt()
                return ShellExecResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    durationMs = System.currentTimeMillis() - startMs,
                    runtime = ShellRuntimeType.local.name,
                    error = "命令执行被中断",
                )
            }

        var timedOut = false
        val exitCode =
            if (finished) {
                process.exitValue()
            } else {
                timedOut = true
                process.destroyForcibly()
                closeProcessStreams(process)
                try {
                    process.waitFor(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                -1
            }

        runCatching { stdoutThread.join(500) }
        runCatching { stderrThread.join(500) }
        runCatching { stdinThread.join(200) }
        if (stdoutThread.isAlive || stderrThread.isAlive || stdinThread.isAlive) {
            // 若孙进程仍持有管道写端导致读线程阻塞，强制关流并中断防止线程/FD 泄漏
            closeProcessStreams(process)
            stdoutThread.interrupt()
            stderrThread.interrupt()
            stdinThread.interrupt()
            runCatching { stdoutThread.join(200) }
            runCatching { stderrThread.join(200) }
        }

        val stdoutText = synchronized(stdoutBuf) { stdoutBuf.toByteArray().toString(Charsets.UTF_8) }
        val stderrText = synchronized(stderrBuf) { stderrBuf.toByteArray().toString(Charsets.UTF_8) }

        return ShellExecResult(
            exitCode = exitCode,
            stdout = stdoutText,
            stderr = stderrText,
            timedOut = timedOut,
            truncated = truncated.get(),
            durationMs = System.currentTimeMillis() - startMs,
            runtime = ShellRuntimeType.local.name,
            error = if (timedOut) "命令执行超时 (${request.timeoutMs}ms)" else null,
        )
    }

    private fun resolveLocalWorkDir(context: Context?, workingDir: String?): File? {
        if (!workingDir.isNullOrBlank()) {
            val dir = File(workingDir)
            if (dir.isDirectory) return dir
        }
        return context?.let { ShellEnvironmentInspector.ensureLocalHomeDir(it) }
    }

    private fun closeProcessStreams(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun readBounded(
        stream: InputStream,
        out: ByteArrayOutputStream,
        maxBytes: Int,
        truncated: AtomicBoolean,
    ) {
        val buf = ByteArray(4096)
        var written = 0
        try {
            stream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (written < maxBytes) {
                        val toWrite = minOf(n, maxBytes - written)
                        synchronized(out) { out.write(buf, 0, toWrite) }
                        written += toWrite
                        if (toWrite < n) truncated.set(true)
                    } else {
                        truncated.set(true)
                    }
                }
            }
        } catch (_: Exception) {
            // 进程销毁关闭流属于正常退出路径
        }
    }
}

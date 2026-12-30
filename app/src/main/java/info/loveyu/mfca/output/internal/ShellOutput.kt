package info.loveyu.mfca.output.internal

import android.content.Context
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shell 命令内部输出目标：支持调用本地 `/system/bin/sh` 或外部 Termux / 专用包。
 *
 * 消息内容默认通过 `stdin`（`passDataAsStdin=true`）和环境变量 `FG_DATA` / `FG_HEADER_*` 安全传入，
 * 避免直接拼接外部消息引发命令注入。
 */
internal class ShellOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig,
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config
    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    companion object {
        private const val TAG = "SHELL_OUTPUT"
        private const val MAX_QUEUED_TASKS = 64
        private val workerPool =
            ThreadPoolExecutor(
                4,
                4,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUED_TASKS),
            ) { r ->
                Thread(r, "fg-shell-output").apply { isDaemon = true }
            }.apply { allowCoreThreadTimeOut(true) }

        /** 解析 options 中的 Shell 执行规格（方便单测直接验证）。 */
        internal fun parseOptions(options: Map<String, Any>?): ShellOutputSpec {
            val runtime = ShellRuntimeType.parse(options?.get("runtime") as? String)
            val command = (options?.get("command") as? String)?.trim() ?: ""
            val args =
                when (val rawArgs = options?.get("args")) {
                    is List<*> -> rawArgs.mapNotNull { it?.toString() }
                    is String -> if (rawArgs.isNotBlank()) listOf(rawArgs) else emptyList()
                    else -> emptyList()
                }
            val workingDir = (options?.get("workingDir") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val timeoutMs =
                when (val rawTimeout = options?.get("timeout")) {
                    is Number -> rawTimeout.toLong()
                    is String -> Duration(rawTimeout).millis
                    else -> ShellExecRequest.DEFAULT_TIMEOUT_MS
                }
            val env = linkedMapOf<String, String>()
            (options?.get("env") as? Map<*, *>)?.forEach { (k, v) ->
                if (k != null && v != null) env[k.toString()] = v.toString()
            }
            val passDataAsStdin = options?.get("passDataAsStdin") as? Boolean ?: true
            val background = options?.get("background") as? Boolean ?: true
            return ShellOutputSpec(
                runtime = runtime,
                command = command,
                args = args,
                workingDir = workingDir,
                timeoutMs = timeoutMs,
                env = env,
                passDataAsStdin = passDataAsStdin,
                background = background,
            )
        }

        internal const val MAX_ENV_DATA_CHARS = 32 * 1024
        internal const val MAX_ENV_HEADER_CHARS = 4 * 1024

        private val HEADER_ENV_CLEAN_REGEX = Regex("[^A-Z0-9_]")

        internal fun buildMessageEnv(
            baseEnv: Map<String, String>,
            item: QueueItem,
        ): Map<String, String> {
            val merged = linkedMapOf<String, String>()
            // Linux 单条环境变量上限 128KB (MAX_ARG_STRLEN)，超限截断以防 E2BIG，大负载请通过 stdin 传递
            val rawText = String(item.data, Charsets.UTF_8)
            merged["FG_DATA"] =
                if (rawText.length > MAX_ENV_DATA_CHARS) rawText.take(MAX_ENV_DATA_CHARS) else rawText
            if (item.tag.isNotBlank()) merged["FG_TAG"] = item.tag
            item.metadata["source"]?.let { merged["FG_SOURCE"] = it }
            item.metadata["rule"]?.let { merged["FG_RULE"] = it }
            item.headers.forEach { (k, v) ->
                val normalized =
                    k.uppercase().replace(HEADER_ENV_CLEAN_REGEX, "_").trim('_')
                if (normalized.isNotEmpty()) {
                    merged["FG_HEADER_$normalized"] =
                        if (v.length > MAX_ENV_HEADER_CHARS) v.take(MAX_ENV_HEADER_CHARS) else v
                }
            }
            merged.putAll(baseEnv)
            return merged
        }
    }

    internal data class ShellOutputSpec(
        val runtime: ShellRuntimeType,
        val command: String,
        val args: List<String>,
        val workingDir: String?,
        val timeoutMs: Long,
        val env: Map<String, String>,
        val passDataAsStdin: Boolean,
        val background: Boolean,
    )

    override fun isAvailable(): Boolean = unavailableReason() == null

    override fun unavailableReason(): String? {
        val eval = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
        if (!eval.enabled) {
            return "output 网络条件不满足: ${eval.reason ?: "disabled"}"
        }
        val spec = parseOptions(config.options)
        if (spec.command.isBlank()) {
            return "shell output [$name] 缺少 options.command"
        }
        if (spec.runtime == ShellRuntimeType.termux) {
            val status = ShellEnvironmentInspector.inspect(context)
            if (status.termuxDiagnostic != null) {
                return status.termuxDiagnostic
            }
        }
        return null
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        val delivered = AtomicBoolean(false)
        fun deliverOnce(ok: Boolean) {
            if (delivered.compareAndSet(false, true)) callback?.invoke(ok)
        }

        val eval = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
        if (!eval.enabled) {
            LogManager.logDebug(TAG, "[$name] 跳过执行: output 网络条件不满足: ${eval.reason ?: "disabled"}")
            deliverOnce(false)
            return
        }
        val reason = unavailableReason()
        if (reason != null) {
            LogManager.logWarn(TAG, "[$name] 跳过执行: $reason")
            deliverOnce(false)
            return
        }

        val spec = parseOptions(config.options)
        val env = buildMessageEnv(spec.env, item)
        val stdinText = if (spec.passDataAsStdin) String(item.data, Charsets.UTF_8) else null
        val request =
            ShellExecRequest(
                command = spec.command,
                runtime = spec.runtime,
                args = spec.args,
                stdin = stdinText,
                env = env,
                workingDir = spec.workingDir,
                timeoutMs = spec.timeoutMs,
                background = spec.background,
            )

        try {
            workerPool.execute {
                var ok = false
                try {
                    val result = ShellCommandExecutor.execute(context, request)
                    ok = result.ok
                    if (result.ok) {
                        LogManager.logDebug(
                            TAG,
                            "[$name] (${spec.runtime}) exit=0 duration=${result.durationMs}ms stdoutLen=${result.stdout.length}",
                        )
                    } else {
                        LogManager.logWarn(
                            TAG,
                            "[$name] (${spec.runtime}) 失败 exit=${result.exitCode} timedOut=${result.timedOut} err=${result.error ?: result.stderr.take(200)}",
                        )
                    }
                } catch (e: Throwable) {
                    LogManager.logWarn(TAG, "[$name] (${spec.runtime}) 执行异常: ${e.message}")
                } finally {
                    deliverOnce(ok)
                }
            }
        } catch (_: RejectedExecutionException) {
            LogManager.logWarn(TAG, "[$name] 执行队列已满（>$MAX_QUEUED_TASKS），拒绝本次 Shell 输出以防内存堆积")
            deliverOnce(false)
        } catch (e: Throwable) {
            LogManager.logWarn(TAG, "[$name] 提交执行失败: ${e.message}")
            deliverOnce(false)
        }
    }
}

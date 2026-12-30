package info.loveyu.mfca.script

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 单次脚本执行的截止时间与主动取消控制器。
 *
 * 用于在脚本超时时主动打断阻塞在宿主原生回调中的在途 HTTP Call 或弹窗等待。
 */
class ScriptExecutionControl(
    val deadlineMs: Long,
) {
    private val cancelled = AtomicBoolean(false)
    private val timedOut = AtomicBoolean(false)
    private val cancelHooks = CopyOnWriteArrayList<() -> Unit>()

    fun remainingMs(): Long = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)

    fun isCancelled(): Boolean = cancelled.get()

    fun isTimedOut(): Boolean = timedOut.get()

    /** 注册取消钩子并返回注销句柄；若当前已取消则立即执行钩子。 */
    fun registerCancelHook(hook: () -> Unit): () -> Unit {
        if (cancelled.get()) {
            runCatching { hook() }
            return {}
        }
        cancelHooks.add(hook)
        if (cancelled.get()) {
            cancelHooks.remove(hook)
            runCatching { hook() }
            return {}
        }
        return { cancelHooks.remove(hook) }
    }

    internal fun cancel(dueToTimeout: Boolean = false) {
        if (dueToTimeout) timedOut.set(true)
        if (cancelled.compareAndSet(false, true)) {
            val snapshot = cancelHooks.toList()
            cancelHooks.clear()
            snapshot.forEach { runCatching { it() } }
        }
    }
}

/**
 * QuickJS 独立脚本执行引擎。
 *
 * 每次执行创建独立的短生命周期 Context，用完即销毁，确保隔离性与热更新能力；
 * 通过独立超时控制与异常捕获避免脚本阻塞或拖垮宿主服务。
 */
class ScriptEngine(
    private val hostInstaller: (suspend (QuickJs, ScriptExecutionContext, MutableList<String>, ScriptExecutionControl) -> Unit)? = null,
) {
    companion object {
        internal const val QUICKJS_MEMORY_LIMIT_BYTES = 32L * 1024L * 1024L
        internal const val QUICKJS_MAX_STACK_BYTES = 1L * 1024L * 1024L
    }
    /**
     * 同步执行一段 JavaScript 脚本。
     *
     * @param script 待执行的 JS 源码
     * @param context 执行上下文（脚本名、事件 JSON、超时等）
     */
    fun execute(
        script: String,
        context: ScriptExecutionContext = ScriptExecutionContext(scriptName = "inline"),
    ): ScriptResult {
        val startMs = System.currentTimeMillis()
        val capturedLogs = BoundedScriptLogList()
        val control = ScriptExecutionControl(deadlineMs = startMs + context.timeoutMs)

        return try {
            val output =
                runBlocking(Dispatchers.IO) {
                    val quickJs = QuickJs.create(Dispatchers.IO)
                    val watchdog =
                        launch(Dispatchers.Default) {
                            delay(context.timeoutMs)
                            control.cancel(dueToTimeout = true)
                        }
                    try {
                        // 超时与内存硬限制：防止死循环与指数级字符串/数组分配拉垮宿主进程
                        quickJs.memoryLimit = QUICKJS_MEMORY_LIMIT_BYTES
                        quickJs.maxStackSize = QUICKJS_MAX_STACK_BYTES
                        quickJs.evaluationTimeoutMillis = context.timeoutMs
                        installBaseConsole(quickJs, capturedLogs)
                        hostInstaller?.invoke(quickJs, context, capturedLogs, control)

                        // 注入标准化 event 与 config 对象
                        val eventExpr =
                            context.eventJson
                                ?.takeIf { it.isNotBlank() }
                                ?.let { "JSON.parse(${JSONObject.quote(it)})" }
                                ?: "null"
                        val configExpr =
                            context.configJson
                                ?.takeIf { it.isNotBlank() }
                                ?.let { "JSON.parse(${JSONObject.quote(it)})" }
                                ?: "{}"

                        withTimeout(context.timeoutMs + 500L) {
                            quickJs.evaluate<Any?>("globalThis.event = $eventExpr; globalThis.config = $configExpr;")
                            val raw = quickJs.evaluate<Any?>(script)
                            formatOutput(raw)
                        }
                    } finally {
                        watchdog.cancel()
                        control.cancel()
                        quickJs.close()
                    }
                }

            if (control.isTimedOut()) {
                return ScriptResult(
                    ok = false,
                    logs = capturedLogs.toList(),
                    error = "脚本执行超时（>${context.timeoutMs}ms）",
                    durationMs = System.currentTimeMillis() - startMs,
                )
            }

            ScriptResult(
                ok = true,
                output = output,
                logs = capturedLogs.toList(),
                durationMs = System.currentTimeMillis() - startMs,
            )
        } catch (e: TimeoutCancellationException) {
            control.cancel(dueToTimeout = true)
            ScriptResult(
                ok = false,
                logs = capturedLogs.toList(),
                error = "脚本执行超时（>${context.timeoutMs}ms）",
                durationMs = System.currentTimeMillis() - startMs,
            )
        } catch (e: Exception) {
            control.cancel()
            val elapsedMs = System.currentTimeMillis() - startMs
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val msg =
                if (control.isTimedOut() ||
                    (
                        elapsedMs >= context.timeoutMs &&
                            (rawMsg.contains("stack overflow", ignoreCase = true) || rawMsg.contains("interrupt", ignoreCase = true))
                    )
                ) {
                    "脚本执行超时（>${context.timeoutMs}ms，原始中断：$rawMsg）"
                } else {
                    rawMsg
                }
            ScriptResult(
                ok = false,
                logs = capturedLogs.toList(),
                error = msg,
                durationMs = elapsedMs,
            )
        }
    }

    /**
     * 仅做 QuickJS 语法编译校验，不执行脚本逻辑与任何宿主副作用。
     */
    fun validateSyntax(
        script: String,
        timeoutMs: Long = 3_000L,
    ): ScriptResult {
        val startMs = System.currentTimeMillis()
        if (script.isBlank()) {
            return ScriptResult(
                ok = false,
                error = "脚本内容不能为空",
                durationMs = System.currentTimeMillis() - startMs,
            )
        }
        return try {
            runBlocking(Dispatchers.IO) {
                val quickJs = QuickJs.create(Dispatchers.IO)
                try {
                    val effectiveTimeout = timeoutMs.coerceIn(500L, 10_000L)
                    quickJs.memoryLimit = QUICKJS_MEMORY_LIMIT_BYTES
                    quickJs.maxStackSize = QUICKJS_MAX_STACK_BYTES
                    quickJs.evaluationTimeoutMillis = effectiveTimeout
                    withTimeout(effectiveTimeout + 500L) {
                        // 使用 QuickJS 原生 Script 编译路径，与 evaluate() 语义完全一致且不执行业务代码
                        quickJs.compile(script, "<script>", false)
                    }
                } finally {
                    quickJs.close()
                }
            }
            ScriptResult(
                ok = true,
                output = "valid",
                durationMs = System.currentTimeMillis() - startMs,
            )
        } catch (e: Exception) {
            ScriptResult(
                ok = false,
                error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
                durationMs = System.currentTimeMillis() - startMs,
            )
        }
    }

    // ── Helpers ──

    private fun installBaseConsole(
        quickJs: QuickJs,
        logs: MutableList<String>,
    ) {
        quickJs.define("console") {
            function("log") { args ->
                logs += args.joinToString(" ") { it?.toString() ?: "null" }
            }
            function("warn") { args ->
                logs += "[WARN] " + args.joinToString(" ") { it?.toString() ?: "null" }
            }
            function("error") { args ->
                logs += "[ERROR] " + args.joinToString(" ") { it?.toString() ?: "null" }
            }
        }
    }

    private fun formatOutput(raw: Any?): String? =
        when (raw) {
            null, Unit -> null
            is String -> raw
            else -> raw.toString()
        }

    /** 有界线程安全脚本日志缓冲：限制总条数、单条长度与总字符数，防止死循环打日志引发 OOM。 */
    private class BoundedScriptLogList(
        private val maxEntries: Int = 500,
        private val maxLineChars: Int = 4_096,
        private val maxTotalChars: Int = 256 * 1024,
    ) : AbstractMutableList<String>() {
        private val delegate = ArrayList<String>()
        private var totalChars = 0
        private var truncatedMarkerAdded = false

        override val size: Int
            @Synchronized get() = delegate.size

        @Synchronized
        override fun get(index: Int): String = delegate[index]

        @Synchronized
        override fun add(index: Int, element: String) {
            if (truncatedMarkerAdded) return
            val clipped = if (element.length > maxLineChars) element.take(maxLineChars) + "…(truncated)" else element
            if (delegate.size >= maxEntries || totalChars + clipped.length > maxTotalChars) {
                truncatedMarkerAdded = true
                delegate.add("[WARN] 脚本日志已达上限（${maxEntries}条/${maxTotalChars / 1024}KB），后续输出已截断")
                return
            }
            delegate.add(index, clipped)
            totalChars += clipped.length
        }

        @Synchronized
        override fun removeAt(index: Int): String = delegate.removeAt(index)

        @Synchronized
        override fun set(index: Int, element: String): String = delegate.set(index, element)
    }
}

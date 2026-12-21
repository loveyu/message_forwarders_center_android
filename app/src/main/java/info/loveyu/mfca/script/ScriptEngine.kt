package info.loveyu.mfca.script

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.Collections

/**
 * QuickJS 独立脚本执行引擎。
 *
 * 每次执行创建独立的短生命周期 Context，用完即销毁，确保隔离性与热更新能力；
 * 通过独立超时控制与异常捕获避免脚本阻塞或拖垮宿主服务。
 */
class ScriptEngine(
    private val hostInstaller: (suspend (QuickJs, ScriptExecutionContext, MutableList<String>) -> Unit)? = null,
) {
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
        val capturedLogs = Collections.synchronizedList(mutableListOf<String>())

        return try {
            val output =
                runBlocking(Dispatchers.IO) {
                    val quickJs = QuickJs.create(Dispatchers.IO)
                    try {
                        // 超时硬中断：防止死循环无法响应协程取消
                        quickJs.evaluationTimeoutMillis = context.timeoutMs
                        installBaseConsole(quickJs, capturedLogs)
                        hostInstaller?.invoke(quickJs, context, capturedLogs)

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
                        quickJs.close()
                    }
                }

            ScriptResult(
                ok = true,
                output = output,
                logs = capturedLogs.toList(),
                durationMs = System.currentTimeMillis() - startMs,
            )
        } catch (e: TimeoutCancellationException) {
            ScriptResult(
                ok = false,
                logs = capturedLogs.toList(),
                error = "脚本执行超时（>${context.timeoutMs}ms）",
                durationMs = System.currentTimeMillis() - startMs,
            )
        } catch (e: Exception) {
            val elapsedMs = System.currentTimeMillis() - startMs
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val msg =
                if (elapsedMs >= context.timeoutMs &&
                    (rawMsg.contains("stack overflow", ignoreCase = true) || rawMsg.contains("interrupt", ignoreCase = true))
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
}

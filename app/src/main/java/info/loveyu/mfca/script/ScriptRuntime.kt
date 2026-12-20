package info.loveyu.mfca.script

import android.content.Context
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.WifiEvent
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 脚本运行时单例入口。
 *
 * 统一持有 [ScriptEngine]、[ScriptRegistry] 与 [ScriptHostApi]，
 * 负责在独立后台线程池中响应 WiFi 事件并触发匹配脚本。
 */
internal class ScriptRuntime private constructor(
    context: Context,
) {
    private val appCtx = context.applicationContext
    private val hostApi = ScriptHostApi(appCtx)
    private val workerSeq = AtomicInteger(1)
    // 使用有界小线程池，避免某个脚本 waitForResult 阻塞弹窗时饿死后续 WiFi 事件
    private val executor =
        Executors.newFixedThreadPool(2) { r ->
            Thread(r, "fg-script-worker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        }

    val registry = ScriptRegistry(appCtx)
    val engine =
        ScriptEngine { quickJs, execCtx, logs ->
            hostApi.install(quickJs, execCtx, logs)
        }

    /** 异步派发 WiFi 事件到所有匹配的启用脚本。 */
    fun dispatchWifiEvent(event: WifiEvent) {
        executor.submit {
            // 规则匹配涉及磁盘读取，放在工作线程中执行以避免阻塞 ConnectivityThread
            val matched = registry.matchRules(event.event, event.ssid, event.captivePortal)
            if (matched.isEmpty()) return@submit

            matched.forEach { rule ->
                val script = registry.readScript(rule.name)
                if (script == null) {
                    LogManager.logWarn("SCRIPT", "Matched rule '${rule.name}' but script file not found")
                    return@forEach
                }
                val result =
                    engine.execute(
                        script = script,
                        context =
                            ScriptExecutionContext(
                                scriptName = rule.name,
                                eventJson = event.toJsonString(),
                                networkHandle = event.networkHandle,
                            ),
                    )
                if (result.ok) {
                    LogManager.logInfo(
                        "SCRIPT",
                        "Script '${rule.name}' completed in ${result.durationMs}ms (output=${result.output})",
                    )
                } else {
                    LogManager.logError(
                        "SCRIPT",
                        "Script '${rule.name}' failed in ${result.durationMs}ms: ${result.error}",
                    )
                }
            }
        }
    }

    companion object {
        @Volatile
        private var instance: ScriptRuntime? = null

        fun getInstance(context: Context): ScriptRuntime =
            instance ?: synchronized(this) {
                instance ?: ScriptRuntime(context).also { instance = it }
            }
    }
}

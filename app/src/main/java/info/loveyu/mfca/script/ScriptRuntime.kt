package info.loveyu.mfca.script

import android.content.Context
import info.loveyu.mfca.config.models.ScriptItemConfig
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.WifiEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 脚本运行时单例入口。
 *
 * 统一持有 [ScriptEngine]、[ScriptRegistry] 与 [ScriptHostApi]，
 * 合并主 YAML `scripts` 托管脚本与本地调试脚本，在后台线程池中响应 WiFi 事件。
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

    @Volatile
    private var configScripts: Map<String, ScriptItemConfig> = emptyMap()

    val registry = ScriptRegistry(appCtx)
    val engine =
        ScriptEngine { quickJs, execCtx, logs ->
            hostApi.install(quickJs, execCtx, logs)
        }

    /** 同步主 YAML 配置中声明的 `scripts` 列表到内存运行时。 */
    fun syncConfigScripts(scripts: List<ScriptItemConfig>) {
        configScripts = scripts.associateBy { it.name }
        LogManager.logInfo("SCRIPT", "Synced ${configScripts.size} scripts from AppConfig")
    }

    /** 列出合并后的全部有效脚本（本地调试覆盖优先于主 YAML 同名脚本）。 */
    fun listEffectiveScripts(): List<EffectiveScript> {
        val cfgMap = configScripts
        val localNames = registry.listScripts().toSet()
        val localRules = registry.loadRules().associateBy { it.name }
        val allNames = (cfgMap.keys + localNames).sorted()

        return allNames.mapNotNull { name ->
            resolveEffectiveScript(name, cfgMap[name], localNames.contains(name), localRules[name])
        }
    }

    /** 按名称获取单个有效脚本（含源码与配置 JSON）。 */
    fun getEffectiveScript(name: String): EffectiveScript? {
        val safeName = name.trim().removeSuffix(".js")
        val cfg = configScripts[safeName]
        val localContent = runCatching { registry.readScript(safeName) }.getOrNull()
        val localRule = registry.loadRules().firstOrNull { it.name == safeName }
        return resolveEffectiveScript(safeName, cfg, localContent != null, localRule, localContent)
    }

    /** 异步派发 WiFi 事件到所有匹配的启用脚本。 */
    fun dispatchWifiEvent(event: WifiEvent) {
        executor.submit {
            val matched =
                listEffectiveScripts().filter { script ->
                    if (!script.enabled) return@filter false
                    if (script.events.isNotEmpty() && event.event !in script.events) return@filter false
                    if (script.captivePortalOnly && !event.captivePortal) return@filter false
                    if (script.ssid != null && script.ssid != event.ssid) return@filter false
                    true
                }
            if (matched.isEmpty()) return@submit

            matched.forEach { script ->
                if (script.content.isBlank()) {
                    LogManager.logWarn("SCRIPT", "Matched script '${script.name}' has empty content")
                    return@forEach
                }
                val result =
                    engine.execute(
                        script = script.content,
                        context =
                            ScriptExecutionContext(
                                scriptName = script.name,
                                eventJson = event.toJsonString(),
                                configJson = script.configJson,
                                networkHandle = event.networkHandle,
                                timeoutMs = script.timeoutMs,
                            ),
                    )
                if (result.ok) {
                    LogManager.logInfo(
                        "SCRIPT",
                        "Script '${script.name}' completed in ${result.durationMs}ms (output=${result.output})",
                    )
                } else {
                    LogManager.logError(
                        "SCRIPT",
                        "Script '${script.name}' failed in ${result.durationMs}ms: ${result.error}",
                    )
                }
            }
        }
    }

    private fun resolveEffectiveScript(
        name: String,
        cfg: ScriptItemConfig?,
        hasLocal: Boolean,
        localRule: ScriptRule?,
        preloadedLocalContent: String? = null,
    ): EffectiveScript? {
        val localContent =
            if (hasLocal) {
                preloadedLocalContent ?: runCatching { registry.readScript(name) }.getOrNull()
            } else {
                null
            }
        val content = localContent ?: cfg?.content ?: return null
        val source =
            when {
                localContent != null && cfg != null -> "override"
                localContent != null -> "local"
                else -> "config"
            }
        val timeoutMs =
            (cfg?.timeout?.millis ?: ScriptExecutionContext.DEFAULT_TIMEOUT_MS)
                .coerceIn(200L, 60_000L)
        val configJson = cfg?.config?.takeIf { it.isNotEmpty() }?.let { encodeMapToJson(it) }

        return EffectiveScript(
            name = name,
            source = source,
            enabled = localRule?.enabled ?: cfg?.enabled ?: true,
            events = localRule?.events ?: cfg?.events.orEmpty(),
            ssid = localRule?.ssid ?: cfg?.ssid,
            captivePortalOnly = localRule?.captivePortalOnly ?: cfg?.captivePortalOnly ?: false,
            timeoutMs = timeoutMs,
            configJson = configJson,
            content = content,
        )
    }

    companion object {
        @Volatile
        private var instance: ScriptRuntime? = null

        fun getInstance(context: Context): ScriptRuntime =
            instance ?: synchronized(this) {
                instance ?: ScriptRuntime(context).also { instance = it }
            }

        internal fun encodeMapToJson(map: Map<String, Any?>): String = toJsonObject(map).toString()

        private fun toJsonObject(map: Map<*, *>): JSONObject =
            JSONObject().apply {
                map.forEach { (k, v) ->
                    val key = k?.toString() ?: return@forEach
                    put(key, toJsonValue(v))
                }
            }

        private fun toJsonValue(value: Any?): Any =
            when (value) {
                null -> JSONObject.NULL
                is Map<*, *> -> toJsonObject(value)
                is Iterable<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
                is Array<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
                is Boolean, is Number, is String -> value
                else -> value.toString()
            }
    }
}

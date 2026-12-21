package info.loveyu.mfca.script

import android.content.Context
import info.loveyu.mfca.config.models.ScriptItemConfig
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkConditionChecker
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

    /** 列出合并后的全部有效脚本摘要（不读取本地 `.js` 全文，供列表轮询与事件预过滤使用）。 */
    fun listEffectiveScriptSummaries(): List<EffectiveScriptSummary> {
        val cfgMap = configScripts
        val localSizes = registry.listScriptSizes()
        val localRules = registry.loadRules().associateBy { it.name }
        val allNames = (cfgMap.keys + localSizes.keys).sorted()

        return allNames.mapNotNull { name ->
            resolveEffectiveSummary(name, cfgMap[name], localSizes[name], localRules[name])
        }
    }

    /** 列出合并后的全部有效脚本（含源码，本地调试覆盖优先于主 YAML 同名脚本）。 */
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
            // 防止前序脚本阻塞导致积压的陈旧 WiFi 事件延迟误触发
            val ageMs = System.currentTimeMillis() - event.timestamp
            if (ageMs > STALE_EVENT_MAX_AGE_MS) {
                LogManager.logDebug(
                    "SCRIPT",
                    "Dropped stale WiFi event=${event.event} (age=${ageMs}ms > ${STALE_EVENT_MAX_AGE_MS}ms)",
                )
                return@submit
            }

            // 先按元数据过滤，仅对命中的脚本按需读取源码
            val matchedSummaries =
                listEffectiveScriptSummaries().filter { summary ->
                    matchesWifiEvent(summary, event)
                }
            if (matchedSummaries.isEmpty()) return@submit

            matchedSummaries.forEach { summary ->
                val script = getEffectiveScript(summary.name) ?: return@forEach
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
        val summary =
            resolveEffectiveSummary(
                name = name,
                cfg = cfg,
                localSizeBytes = localContent?.toByteArray(Charsets.UTF_8)?.size?.toLong(),
                localRule = localRule,
            ) ?: return null
        val configJson = cfg?.config?.takeIf { it.isNotEmpty() }?.let { encodeMapToJson(it) }

        return EffectiveScript(
            name = summary.name,
            source = summary.source,
            enabled = summary.enabled,
            events = summary.events,
            ssids = summary.ssids,
            wifiGroups = summary.wifiGroups,
            captivePortalOnly = summary.captivePortalOnly,
            timeoutMs = summary.timeoutMs,
            configJson = configJson,
            content = content,
        )
    }

    companion object {
        private const val STALE_EVENT_MAX_AGE_MS = 30_000L

        @Volatile
        private var instance: ScriptRuntime? = null

        fun getInstance(context: Context): ScriptRuntime =
            instance ?: synchronized(this) {
                instance ?: ScriptRuntime(context).also { instance = it }
            }

        /** 判断单条脚本摘要规则是否匹配给定 WiFi 事件（支持 wifiGroups 与多 SSID/正则）。 */
        internal fun matchesWifiEvent(
            summary: EffectiveScriptSummary,
            event: WifiEvent,
        ): Boolean {
            if (!summary.enabled) return false
            if (summary.events.isNotEmpty() && event.event !in summary.events) return false
            if (summary.captivePortalOnly && !event.captivePortal) return false
            return NetworkConditionChecker.matchesWifiFilter(
                ssid = event.ssid,
                bssid = event.bssid,
                wifiGroups = summary.wifiGroups,
                ssids = summary.ssids,
            )
        }

        /**
         * 合并主配置与本地覆盖规则元数据；当存在 [localRule] 时显式采纳其 `ssids` / `wifiGroups`（允许清空回退为不限）。
         */
        internal fun resolveEffectiveSummary(
            name: String,
            cfg: ScriptItemConfig?,
            localSizeBytes: Long?,
            localRule: ScriptRule?,
        ): EffectiveScriptSummary? {
            if (localSizeBytes == null && cfg == null) return null
            val source =
                when {
                    localSizeBytes != null && cfg != null -> "override"
                    localSizeBytes != null -> "local"
                    else -> "config"
                }
            val sizeBytes =
                localSizeBytes
                    ?: cfg?.content?.toByteArray(Charsets.UTF_8)?.size?.toLong()
                    ?: 0L
            val timeoutMs =
                (localRule?.timeoutMs ?: cfg?.timeout?.millis ?: ScriptExecutionContext.DEFAULT_TIMEOUT_MS)
                    .coerceIn(200L, 60_000L)

            return EffectiveScriptSummary(
                name = name,
                source = source,
                enabled = localRule?.enabled ?: cfg?.enabled ?: true,
                events = localRule?.events ?: cfg?.events.orEmpty(),
                ssids = if (localRule != null) localRule.ssids else cfg?.ssids.orEmpty(),
                wifiGroups = if (localRule != null) localRule.wifiGroups else cfg?.wifiGroups.orEmpty(),
                captivePortalOnly = localRule?.captivePortalOnly ?: cfg?.captivePortalOnly ?: false,
                timeoutMs = timeoutMs,
                hasConfig = cfg?.config?.isNotEmpty() == true,
                sizeBytes = sizeBytes,
            )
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

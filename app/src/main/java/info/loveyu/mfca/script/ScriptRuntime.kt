package info.loveyu.mfca.script

import android.content.Context
import info.loveyu.mfca.config.models.ScriptItemConfig
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.StoragePathResolver
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.network.NetworkConditionChecker
import info.loveyu.mfca.util.network.WifiEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 脚本运行时单例入口。
 *
 * 统一持有 [ScriptEngine]、[ScriptRegistry] 与 [ScriptHostApi]，
 * 合并主 YAML `scripts`（内联或 `contentUrl` 远端缓存）与本地调试脚本，在后台线程池中响应 WiFi 事件。
 */
internal class ScriptRuntime private constructor(
    context: Context,
) {
    private val appCtx = context.applicationContext
    private val hostApi = ScriptHostApi(appCtx)
    private val workerSeq = AtomicInteger(1)
    // 使用有界小线程池，避免某个脚本 waitForResult 阻塞弹窗时饿死后续 WiFi 事件（空闲 60s 回收线程）
    private val executor =
        ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
            Thread(r, "fg-script-worker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

    @Volatile
    private var configScripts: Map<String, ScriptItemConfig> = emptyMap()

    @Volatile
    private var configuredDownloadProxy: String? = null

    private val remoteErrors = ConcurrentHashMap<String, String>()

    val registry = ScriptRegistry(appCtx)
    val engine =
        ScriptEngine { quickJs, execCtx, logs, control ->
            hostApi.install(quickJs, execCtx, logs, control)
        }

    private val remoteRefreshExecutor =
        ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
            Thread(r, "fg-script-remote").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    private val scriptExecLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val remoteRefreshLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val configGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /** 同步主 YAML 配置中声明的 `scripts` 列表到内存运行时，并后台预热未缓存的 `contentUrl` 脚本。 */
    fun syncConfigScripts(
        scripts: List<ScriptItemConfig>,
        downloadProxy: String? = null,
    ) {
        val myGen = configGeneration.incrementAndGet()
        val nextMap = scripts.associateBy { it.name }
        configScripts = nextMap
        configuredDownloadProxy = downloadProxy?.trim()?.takeIf { it.isNotEmpty() }
        remoteErrors.keys.retainAll(nextMap.keys)
        LogManager.logInfo("SCRIPT", "Synced ${nextMap.size} scripts from AppConfig")

        // 清理 contentUrl 已变更的旧缓存，避免新配置在重新下载前误执行旧 URL 脚本
        scripts.forEach { cfg ->
            if (cfg.contentUrl.isNotBlank() &&
                registry.getRemoteCacheMeta(cfg.name) != null &&
                !registry.isRemoteCachedFor(cfg.name, cfg.contentUrl)
            ) {
                registry.deleteRemoteCache(cfg.name)
            }
        }

        // 对未缓存或 URL 发生变更的 contentUrl 脚本在独立下载线程异步预热，避免占满事件执行线程池
        val pendingRemote =
            scripts.filter { cfg ->
                cfg.content.isBlank() &&
                    cfg.contentUrl.isBlank().not() &&
                    !registry.isRemoteCachedFor(cfg.name, cfg.contentUrl)
            }
        if (pendingRemote.isNotEmpty()) {
            remoteRefreshExecutor.submit {
                pendingRemote.forEach { cfg ->
                    if (configGeneration.get() != myGen) return@submit
                    fetchAndCacheRemoteScript(cfg, expectedGen = myGen)
                }
            }
        }
    }

    /** 手动强制拉取指定或全部配置了 `contentUrl` 的远端脚本并更新本地缓存（校验语法通过后才原子覆盖）。 */
    fun refreshRemoteScripts(targetName: String? = null): List<ScriptRemoteRefreshResult> {
        val trimmedTarget = targetName?.trim()?.removeSuffix(".js")?.takeIf { it.isNotEmpty() }
        val candidates =
            configScripts.values
                .filter { it.contentUrl.isNotBlank() }
                .filter { trimmedTarget == null || it.name == trimmedTarget }
                .sortedBy { it.name }
        if (trimmedTarget != null && candidates.isEmpty()) {
            return listOf(
                ScriptRemoteRefreshResult(
                    name = trimmedTarget,
                    success = false,
                    error = "脚本 '$trimmedTarget' 未配置 contentUrl",
                ),
            )
        }
        return candidates.map { fetchAndCacheRemoteScript(it) }
    }

    /** 列出合并后的全部有效脚本摘要（不读取本地 `.js` 全文，供列表轮询与事件预过滤使用）。 */
    fun listEffectiveScriptSummaries(): List<EffectiveScriptSummary> {
        val cfgMap = configScripts
        val localSizes = registry.listScriptSizes()
        val expectedUrls =
            cfgMap.mapNotNull { (k, v) ->
                v.contentUrl.trim().takeIf { it.isNotEmpty() }?.let { k to it }
            }.toMap()
        val remoteMeta = registry.listRemoteCacheMeta(expectedUrls)
        val localRules = registry.loadRules().associateBy { it.name }
        val allNames = (cfgMap.keys + localSizes.keys).sorted()

        return allNames.mapNotNull { name ->
            resolveEffectiveSummary(
                name = name,
                cfg = cfgMap[name],
                localSizeBytes = localSizes[name],
                localRule = localRules[name],
                remoteMeta = remoteMeta[name],
                remoteError = remoteErrors[name],
            )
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
                val execLock = scriptExecLocks.computeIfAbsent(summary.name) { Any() }
                synchronized(execLock) {
                    val script = getEffectiveScript(summary.name) ?: return@forEach
                    // 二次校验 enabled，防止过滤与执行间隙被热更/禁用后仍继续运行
                    if (!script.enabled) return@forEach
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
                        val safeOutput =
                            result.output?.let { raw ->
                                // 先脱敏再截断，避免长前缀后的敏感查询参数/密钥被截断破坏正则边界而明文泄露
                                val bounded =
                                    if (raw.length > MAX_REDACT_INPUT_CHARS) raw.take(MAX_REDACT_INPUT_CHARS) else raw
                                val redacted = SensitiveRedactor.redactText(bounded)
                                if (redacted.length > MAX_LOG_OUTPUT_CHARS) {
                                    redacted.take(MAX_LOG_OUTPUT_CHARS) + "…"
                                } else {
                                    redacted
                                }
                            }
                        LogManager.logInfo(
                            "SCRIPT",
                            "Script '${script.name}' completed in ${result.durationMs}ms (output=$safeOutput)",
                        )
                    } else {
                        LogManager.logError(
                            "SCRIPT",
                            "Script '${script.name}' failed in ${result.durationMs}ms: ${SensitiveRedactor.redactText(result.error.orEmpty())}",
                        )
                    }
                }
            }
        }
    }

    private fun fetchAndCacheRemoteScript(
        cfg: ScriptItemConfig,
        expectedGen: Long? = null,
    ): ScriptRemoteRefreshResult {
        val url = cfg.contentUrl.trim()
        val redacted = SensitiveRedactor.redactUrl(url)
        val refreshLock = remoteRefreshLocks.computeIfAbsent(cfg.name) { Any() }
        return synchronized(refreshLock) {
            runCatching {
                require(url.isNotEmpty()) { "contentUrl 为空" }
                val isLocal =
                    url.startsWith("data://") || url.startsWith("sdcard://") ||
                        url.startsWith("cache://") || url.startsWith("file://")

                val rawScript =
                    if (isLocal) {
                        val file = StoragePathResolver.resolveFile(appCtx, url, allowRawPath = true)
                        require(file.exists() && file.isFile) { "本地脚本文件不存在: $redacted" }
                        require(file.length() <= MAX_REMOTE_SCRIPT_BYTES) { "本地脚本超过 2MB 上限" }
                        file.readText(Charsets.UTF_8)
                    } else {
                        require(url.startsWith("http://") || url.startsWith("https://")) {
                            "不支持的 contentUrl 协议: $redacted"
                        }
                        HttpDownloader.downloadString(
                            url,
                            HttpDownloader.Config(
                                connectTimeoutMs = 15_000L,
                                readTimeoutMs = 30_000L,
                                callTimeoutMs = 60_000L,
                                proxyAddress = configuredDownloadProxy,
                                sslRetryCount = 2,
                                tag = "script_remote_${cfg.name}",
                                userAgent = "FlowGate-Android",
                                insecure = cfg.insecure,
                                maxSizeBytes = MAX_REMOTE_SCRIPT_BYTES,
                                headers = cfg.contentHeaders,
                            ),
                        )
                    }

                require(rawScript.isNotBlank()) { "远端脚本内容为空" }
                // 先通过 QuickJS 编译校验，避免将 HTML 错误页或语法错误的响应覆写掉旧缓存
                val syntax = engine.validateSyntax(rawScript)
                require(syntax.ok) { "远端脚本语法校验失败: ${syntax.error ?: "未知错误"}" }

                // 落盘前复核当前配置仍指向同 URL，避免慢下载的旧配置倒挂覆写新缓存
                val currentCfg = configScripts[cfg.name]
                if ((expectedGen != null && configGeneration.get() != expectedGen) ||
                    currentCfg == null || currentCfg.contentUrl.trim() != url
                ) {
                    return@synchronized ScriptRemoteRefreshResult(
                        name = cfg.name,
                        success = false,
                        error = "配置已更新，跳过过期的远端脚本缓存写入",
                    )
                }

                val (sizeBytes, updatedMs) = registry.saveRemoteCache(cfg.name, url, rawScript)
                remoteErrors.remove(cfg.name)
                LogManager.logInfo(
                    "SCRIPT",
                    "Refreshed remote script '${cfg.name}' from $redacted ($sizeBytes bytes)",
                )
                ScriptRemoteRefreshResult(
                    name = cfg.name,
                    success = true,
                    sizeBytes = sizeBytes,
                    updatedMs = updatedMs,
                )
            }.getOrElse { e ->
                val rawErr = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                val errMsg = SensitiveRedactor.redactText(rawErr)
                val currentCfg = configScripts[cfg.name]
                if (currentCfg != null && currentCfg.contentUrl.trim() == url) {
                    remoteErrors[cfg.name] = errMsg
                }
                LogManager.logError("SCRIPT", "Failed to refresh remote script '${cfg.name}' ($redacted): $errMsg")
                ScriptRemoteRefreshResult(
                    name = cfg.name,
                    success = false,
                    error = errMsg,
                )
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
        val expectedUrl = cfg?.contentUrl?.trim()?.takeIf { it.isNotEmpty() }
        val remoteMeta = if (expectedUrl != null) registry.getRemoteCacheMeta(name, expectedUrl) else null
        val remoteContent =
            if (localContent == null && cfg != null && cfg.content.isBlank() && expectedUrl != null) {
                runCatching { registry.readRemoteCache(name, expectedUrl) }.getOrNull()
            } else {
                null
            }
        val content =
            when {
                localContent != null -> localContent
                cfg != null && cfg.content.isNotBlank() -> cfg.content
                remoteContent != null -> remoteContent
                cfg != null && cfg.contentUrl.isNotBlank() -> ""
                else -> return null
            }
        val summary =
            resolveEffectiveSummary(
                name = name,
                cfg = cfg,
                localSizeBytes = localContent?.toByteArray(Charsets.UTF_8)?.size?.toLong(),
                localRule = localRule,
                remoteMeta = remoteMeta,
                remoteError = remoteErrors[name],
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
            contentUrl = summary.contentUrl,
            remoteCached = summary.remoteCached,
            remoteUpdatedMs = summary.remoteUpdatedMs,
            remoteError = summary.remoteError,
        )
    }

    companion object {
        private const val STALE_EVENT_MAX_AGE_MS = 30_000L
        private const val MAX_REMOTE_SCRIPT_BYTES = 2L * 1024L * 1024L
        private const val MAX_LOG_OUTPUT_CHARS = 256
        private const val MAX_REDACT_INPUT_CHARS = 16 * 1024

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
            remoteMeta: Pair<Long, Long>? = null,
            remoteError: String? = null,
        ): EffectiveScriptSummary? {
            if (localSizeBytes == null && cfg == null) return null
            val source =
                when {
                    localSizeBytes != null && cfg != null -> "override"
                    localSizeBytes != null -> "local"
                    else -> "config"
                }
            val inlineBytes = cfg?.content?.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8)?.size?.toLong()
            val sizeBytes =
                localSizeBytes
                    ?: inlineBytes
                    ?: remoteMeta?.first
                    ?: 0L
            val timeoutMs =
                (localRule?.timeoutMs ?: cfg?.timeout?.millis ?: ScriptExecutionContext.DEFAULT_TIMEOUT_MS)
                    .coerceIn(200L, 60_000L)
            val contentUrl = cfg?.contentUrl?.takeIf { it.isNotBlank() }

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
                contentUrl = contentUrl,
                remoteCached = remoteMeta != null,
                remoteUpdatedMs = remoteMeta?.second ?: 0L,
                remoteError = remoteError,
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

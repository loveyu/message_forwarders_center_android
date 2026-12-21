package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.script.ScriptExecutionContext
import info.loveyu.mfca.script.ScriptRule
import info.loveyu.mfca.script.ScriptRuntime
import info.loveyu.mfca.ui.popup.PopupManager
import info.loveyu.mfca.ui.popup.PopupRequest
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.network.NetworkConditionChecker
import info.loveyu.mfca.util.network.WifiEventMonitor
import org.json.JSONArray
import org.json.JSONObject

/**
 * 脚本引擎、通用弹窗与 WiFi 事件监听的调试 API 处理器。
 */
internal class DebugApiScriptHandlers(
    private val context: Context,
) {
    private val runtime get() = ScriptRuntime.getInstance(context)

    fun handleListScripts(query: Map<String, String> = emptyMap()): ApiResult {
        val targetName = query["name"]?.trim()?.takeIf { it.isNotEmpty() }
        if (targetName != null) {
            val item =
                runtime.getEffectiveScript(targetName)
                    ?: return ApiResult.error(
                        NanoHTTPD.Response.Status.NOT_FOUND,
                        "未找到脚本：$targetName",
                    )
            return ApiResult.ok(
                JSONObject().apply {
                    put("name", item.name)
                    put("source", item.source)
                    put("content", item.content)
                    put("timeoutMs", item.timeoutMs)
                    if (item.contentUrl != null) {
                        put("contentUrl", SensitiveRedactor.redactUrl(item.contentUrl))
                        put("remoteCached", item.remoteCached)
                        put("remoteUpdatedMs", item.remoteUpdatedMs)
                        put("remoteError", item.remoteError ?: JSONObject.NULL)
                    }
                    if (item.configJson != null) {
                        put("config", JSONObject(item.configJson))
                    } else {
                        put("config", JSONObject.NULL)
                    }
                    put(
                        "rule",
                        JSONObject().apply {
                            put("name", item.name)
                            put("enabled", item.enabled)
                            put("events", JSONArray(item.events))
                            put("ssids", JSONArray(item.ssids))
                            put("wifiGroups", JSONArray(item.wifiGroups))
                            if (item.ssids.isNotEmpty()) put("ssid", item.ssids.joinToString(","))
                            put("captivePortalOnly", item.captivePortalOnly)
                            put("timeoutMs", item.timeoutMs)
                        },
                    )
                },
            )
        }

        val summaries = runtime.listEffectiveScriptSummaries()
        val scriptsArr = JSONArray()
        val rulesArr = JSONArray()
        val itemsArr = JSONArray()
        summaries.forEach { item ->
            scriptsArr.put(item.name)
            rulesArr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("enabled", item.enabled)
                    put("events", JSONArray(item.events))
                    put("ssids", JSONArray(item.ssids))
                    put("wifiGroups", JSONArray(item.wifiGroups))
                    if (item.ssids.isNotEmpty()) put("ssid", item.ssids.joinToString(","))
                    put("captivePortalOnly", item.captivePortalOnly)
                    put("timeoutMs", item.timeoutMs)
                },
            )
            itemsArr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("source", item.source)
                    put("enabled", item.enabled)
                    put("events", JSONArray(item.events))
                    put("ssids", JSONArray(item.ssids))
                    put("wifiGroups", JSONArray(item.wifiGroups))
                    if (item.ssids.isNotEmpty()) put("ssid", item.ssids.joinToString(","))
                    put("captivePortalOnly", item.captivePortalOnly)
                    put("timeoutMs", item.timeoutMs)
                    put("hasConfig", item.hasConfig)
                    put("sizeBytes", item.sizeBytes)
                    if (item.contentUrl != null) {
                        put("contentUrl", SensitiveRedactor.redactUrl(item.contentUrl))
                        put("remoteCached", item.remoteCached)
                        put("remoteUpdatedMs", item.remoteUpdatedMs)
                        put("remoteError", item.remoteError ?: JSONObject.NULL)
                    }
                },
            )
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("scripts", scriptsArr)
                put("rules", rulesArr)
                put("items", itemsArr)
                put("networkGroups", JSONArray(NetworkConditionChecker.getNetworkGroups().keys.sorted()))
            },
        )
    }

    fun handleSaveScript(body: String): ApiResult =
        runCatching {
            val obj = JSONObject(body)
            val name = obj.getString("name")
            val content = obj.getString("content")
            runtime.registry.saveScript(name, content)

            obj.optJSONObject("rule")?.let { rObj ->
                val events = parseJsonStringList(rObj.optJSONArray("events"))
                val ssids =
                    if (rObj.has("ssids")) {
                        parseJsonStringList(rObj.optJSONArray("ssids"))
                    } else {
                        rObj.optString("ssid", "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    }.distinct()
                val wifiGroups =
                    if (rObj.has("wifiGroups")) {
                        parseJsonStringList(rObj.optJSONArray("wifiGroups"))
                    } else {
                        rObj.optString("wifiGroup", "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    }.distinct()
                runtime.registry.upsertRule(
                    ScriptRule(
                        name = name,
                        enabled = rObj.optBoolean("enabled", true),
                        events = events,
                        ssids = ssids,
                        wifiGroups = wifiGroups,
                        captivePortalOnly = rObj.optBoolean("captivePortalOnly", false),
                        timeoutMs =
                            rObj
                                .optLong("timeoutMs", 0L)
                                .takeIf { it > 0L }
                                ?.coerceIn(200L, 60_000L),
                    ),
                )
            }
            ApiResult.ok(JSONObject().put("name", name))
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    fun handleDeleteScript(body: String): ApiResult =
        runCatching {
            val name = JSONObject(body).getString("name")
            val deleted = runtime.registry.deleteScript(name)
            ApiResult.ok(JSONObject().put("deleted", deleted))
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    fun handleRunScript(body: String): ApiResult =
        runCatching {
            val obj = JSONObject(body)
            val scriptName = obj.optString("name").takeIf { it.isNotBlank() } ?: "inline"
            val effective = if (scriptName != "inline") runtime.getEffectiveScript(scriptName) else null
            val scriptCode =
                obj.optString("script").takeIf { it.isNotBlank() }
                    ?: effective?.content
                    ?: error("缺少 script 内容且未找到脚本：$scriptName")

            val hasEvent = obj.has("event") && !obj.isNull("event")
            val hasNetworkHandle = obj.has("networkHandle") && !obj.isNull("networkHandle")
            // 同一请求内只读取一次 WiFi 快照，避免网络切换瞬间 event 与 networkHandle 不一致
            val currentWifi = if (!hasEvent || !hasNetworkHandle) WifiEventMonitor.getCurrentWifi(context) else null
            val eventJson =
                if (hasEvent) obj.get("event").toString() else currentWifi?.toJsonString()
            val configJson =
                when {
                    obj.has("config") && !obj.isNull("config") -> obj.get("config").toString()
                    else -> effective?.configJson
                }
            val networkHandle =
                if (hasNetworkHandle) obj.optLong("networkHandle") else currentWifi?.networkHandle
            val timeoutMs =
                obj
                    .optLong("timeoutMs", effective?.timeoutMs ?: ScriptExecutionContext.DEFAULT_TIMEOUT_MS)
                    .coerceIn(200L, 60_000L)

            val result =
                runtime.engine.execute(
                    script = scriptCode,
                    context =
                        ScriptExecutionContext(
                            scriptName = scriptName,
                            eventJson = eventJson,
                            configJson = configJson,
                            networkHandle = networkHandle,
                            timeoutMs = timeoutMs,
                        ),
                )

            val data =
                JSONObject().apply {
                    put("scriptOk", result.ok)
                    if (result.output != null) put("output", result.output)
                    put("logs", JSONArray(result.logs))
                    if (result.error != null) put("error", result.error)
                    put("durationMs", result.durationMs)
                }
            // 脚本已正常进入引擎执行，统一返回 HTTP 200 并以 scriptOk/error/logs 表达结果，避免前端丢弃日志
            ApiResult.ok(data)
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    /** 仅使用 QuickJS 编译解析脚本语法，不执行业务代码与宿主副作用。 */
    fun handleValidateScript(body: String): ApiResult =
        runCatching {
            val obj = JSONObject(body)
            val scriptName = obj.optString("name").takeIf { it.isNotBlank() }
            val scriptCode =
                obj.optString("script").takeIf { it.isNotBlank() }
                    ?: scriptName?.let { runtime.getEffectiveScript(it)?.content }
                    ?: error("缺少待校验的 script 内容")
            val result = runtime.engine.validateSyntax(scriptCode)
            ApiResult.ok(
                JSONObject().apply {
                    put("valid", result.ok)
                    if (result.error != null) put("error", result.error)
                    put("durationMs", result.durationMs)
                },
            )
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    /** 手动拉取指定或全部配置了 contentUrl 的远端脚本并更新本地缓存。 */
    fun handleRefreshScripts(body: String): ApiResult =
        runCatching {
            val targetName =
                if (body.isNotBlank()) {
                    JSONObject(body).optString("name", "").trim().takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            val results = runtime.refreshRemoteScripts(targetName)
            var refreshedCount = 0
            var failedCount = 0
            val items = JSONArray()
            results.forEach { res ->
                if (res.success) refreshedCount++ else failedCount++
                items.put(
                    JSONObject().apply {
                        put("name", res.name)
                        put("success", res.success)
                        put("sizeBytes", res.sizeBytes)
                        put("updatedMs", res.updatedMs)
                        put("error", res.error ?: JSONObject.NULL)
                    },
                )
            }
            ApiResult.ok(
                JSONObject().apply {
                    put("refreshedCount", refreshedCount)
                    put("failedCount", failedCount)
                    put("totalCount", results.size)
                    put("items", items)
                },
            )
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    fun handlePopupTest(body: String): ApiResult =
        runCatching {
            val obj = JSONObject(body)
            val req = PopupRequest.fromJsonObject(obj)
            val result = PopupManager.show(context, req)
            ApiResult.ok(JSONObject().put("result", result.toJsonObject()))
        }.getOrElse { e ->
            ApiResult.error(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: e.javaClass.simpleName,
            )
        }

    fun handleWifiStatus(): ApiResult {
        val current = WifiEventMonitor.getCurrentWifi(context)
        val last = WifiEventMonitor.getLastEvent()
        return ApiResult.ok(
            JSONObject().apply {
                put("current", current?.toJsonObject() ?: JSONObject.NULL)
                put("lastEvent", last?.toJsonObject() ?: JSONObject.NULL)
            },
        )
    }

    private fun parseJsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }
}

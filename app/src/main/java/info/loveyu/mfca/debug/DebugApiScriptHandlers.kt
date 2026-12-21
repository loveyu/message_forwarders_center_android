package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.script.ScriptExecutionContext
import info.loveyu.mfca.script.ScriptRule
import info.loveyu.mfca.script.ScriptRuntime
import info.loveyu.mfca.ui.popup.PopupManager
import info.loveyu.mfca.ui.popup.PopupRequest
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
                            if (item.ssid != null) put("ssid", item.ssid)
                            put("captivePortalOnly", item.captivePortalOnly)
                        },
                    )
                },
            )
        }

        val effective = runtime.listEffectiveScripts()
        val scriptsArr = JSONArray()
        val rulesArr = JSONArray()
        val itemsArr = JSONArray()
        effective.forEach { item ->
            scriptsArr.put(item.name)
            rulesArr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("enabled", item.enabled)
                    put("events", JSONArray(item.events))
                    if (item.ssid != null) put("ssid", item.ssid)
                    put("captivePortalOnly", item.captivePortalOnly)
                },
            )
            itemsArr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("source", item.source)
                    put("enabled", item.enabled)
                    put("events", JSONArray(item.events))
                    if (item.ssid != null) put("ssid", item.ssid)
                    put("captivePortalOnly", item.captivePortalOnly)
                    put("timeoutMs", item.timeoutMs)
                    put("hasConfig", item.configJson != null)
                    put("sizeBytes", item.content.toByteArray(Charsets.UTF_8).size)
                },
            )
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("scripts", scriptsArr)
                put("rules", rulesArr)
                put("items", itemsArr)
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
                val eventsArr = rObj.optJSONArray("events")
                val events =
                    if (eventsArr != null) {
                        (0 until eventsArr.length()).map { eventsArr.getString(it) }
                    } else {
                        emptyList()
                    }
                runtime.registry.upsertRule(
                    ScriptRule(
                        name = name,
                        enabled = rObj.optBoolean("enabled", true),
                        events = events,
                        ssid = rObj.optString("ssid", "").takeIf { it.isNotBlank() },
                        captivePortalOnly = rObj.optBoolean("captivePortalOnly", false),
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

            val eventJson =
                when {
                    obj.has("event") && !obj.isNull("event") -> obj.get("event").toString()
                    else -> WifiEventMonitor.getCurrentWifi(context)?.toJsonString()
                }
            val configJson =
                when {
                    obj.has("config") && !obj.isNull("config") -> obj.get("config").toString()
                    else -> effective?.configJson
                }
            val networkHandle =
                if (obj.has("networkHandle") && !obj.isNull("networkHandle")) {
                    obj.optLong("networkHandle")
                } else {
                    WifiEventMonitor.getCurrentWifi(context)?.networkHandle
                }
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
            if (result.ok) {
                ApiResult.ok(data)
            } else {
                ApiResult.error(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR,
                    result.error ?: "脚本执行失败",
                    data,
                )
            }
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
}

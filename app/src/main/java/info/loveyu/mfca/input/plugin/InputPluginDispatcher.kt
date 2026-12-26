package info.loveyu.mfca.input.plugin

import android.util.Base64
import info.loveyu.mfca.config.models.InputPluginConfig
import info.loveyu.mfca.config.models.PluginMode
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.plugin.core.PluginAppliedResult
import info.loveyu.mfca.plugin.core.PluginEngine
import org.json.JSONObject

class InputPluginDispatcher(
    private val engine: PluginEngine,
    private val config: InputPluginConfig?,
) {
    /**
     * 执行前置插件拦截；若插件返回 action="drop"，返回 null 表示丢弃该消息。
     */
    fun interceptFront(message: InputMessage): InputMessage? {
        if (config == null || !config.enabled) return message
        val slots = config.front.slots
        if (slots.isEmpty()) return message

        val result = when (config.front.mode) {
            PluginMode.PARALLEL -> engine.processParallel(buildFrontInput(message, null), slots)
            else -> engine.processSerial({ _, prev -> buildFrontInput(message, prev) }, slots)
        }

        if (result?.dropped == true) return null
        return if (result != null) applyFrontResult(message, result) else message
    }

    fun interceptRear(
        sourceName: String,
        uri: String,
        method: String,
        statusCode: Int,
        responseBody: String,
        responseHeaders: Map<String, String>,
    ): PluginAppliedHttpResult? {
        if (config == null || !config.enabled) return null
        val slots = config.rear.slots
        if (slots.isEmpty()) return null

        val result = when (config.rear.mode) {
            PluginMode.PARALLEL -> engine.processRearParallel(
                buildRearInput(sourceName, uri, method, statusCode, responseBody, responseHeaders, null),
                slots,
            )
            else -> engine.processRearSerial(
                { _, prev ->
                    buildRearInput(sourceName, uri, method, statusCode, responseBody, responseHeaders, prev)
                },
                slots,
            )
        }

        return if (result != null) {
            PluginAppliedHttpResult(
                statusCode = result.statusCode ?: statusCode,
                responseBody = result.responseBody ?: responseBody,
                responseHeaders =
                    if (result.responseHeaders != null) responseHeaders + result.responseHeaders else responseHeaders,
            )
        } else null
    }

    data class PluginAppliedHttpResult(
        val statusCode: Int,
        val responseBody: String,
        val responseHeaders: Map<String, String>,
    )

    private fun buildFrontInput(
        message: InputMessage,
        prev: PluginAppliedResult?,
    ): String {
        val dataBase64 = prev?.dataBase64 ?: Base64.encodeToString(message.data, Base64.NO_WRAP)
        val mergedHeaders = if (prev?.headers != null) message.headers + prev.headers else message.headers
        val mergedMetadata = if (prev?.metadata != null) message.metadata + prev.metadata else message.metadata
        return JSONObject().apply {
            put("version", 1)
            put("type", "input_front")
            put("source", message.source)
            put("dataBase64", dataBase64)
            put("headers", JSONObject(mergedHeaders))
            put("metadata", JSONObject(mergedMetadata))
        }.toString()
    }

    private fun buildRearInput(
        sourceName: String,
        uri: String,
        method: String,
        statusCode: Int,
        responseBody: String,
        responseHeaders: Map<String, String>,
        prev: PluginAppliedResult?,
    ): String {
        val mergedHeaders =
            if (prev?.responseHeaders != null) responseHeaders + prev.responseHeaders else responseHeaders
        return JSONObject().apply {
            put("version", 1)
            put("type", "input_rear")
            put("source", sourceName)
            put("method", method)
            put("uri", uri)
            put("statusCode", prev?.statusCode ?: statusCode)
            put("responseBody", prev?.responseBody ?: responseBody)
            put("responseHeaders", JSONObject(mergedHeaders))
        }.toString()
    }

    private fun applyFrontResult(message: InputMessage, result: info.loveyu.mfca.plugin.core.PluginAppliedResult): InputMessage {
        var data = message.data
        var headers = message.headers
        var metadata = message.metadata

        result.dataBase64?.let { b64 ->
            try {
                data = Base64.decode(b64, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                info.loveyu.mfca.util.LogManager.logWarn("INPUT.Plugin", "Invalid dataBase64 from input plugin: ${e.message}")
            }
        }
        result.headers?.let { h ->
            headers = headers + h
        }
        result.metadata?.let { m ->
            metadata = metadata + m
        }
        return message.copy(data = data, headers = headers, metadata = metadata)
    }
}

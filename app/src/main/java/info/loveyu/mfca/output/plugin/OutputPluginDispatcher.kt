package info.loveyu.mfca.output.plugin

import android.util.Base64
import info.loveyu.mfca.config.models.OutputPluginConfig
import info.loveyu.mfca.config.models.PluginMode
import info.loveyu.mfca.plugin.core.PluginEngine
import org.json.JSONObject

class OutputPluginDispatcher(
    private val engine: PluginEngine,
    private val config: OutputPluginConfig?,
) {
    /**
     * 执行输出前置插件拦截；若插件返回 action="drop"，返回 null 表示丢弃本次输出。
     */
    fun intercept(
        outputName: String,
        outputTypeName: String,
        data: ByteArray,
        headers: Map<String, String>,
        ruleName: String,
        source: String,
    ): Pair<ByteArray, Map<String, String>>? {
        if (config == null || !config.enabled) return data to headers
        val slots = config.front.slots
        if (slots.isEmpty()) return data to headers

        val baseJson = buildOutputInput(outputName, outputTypeName, data, headers, ruleName, source)
        val result = when (config.front.mode) {
            PluginMode.PARALLEL -> engine.processParallel(baseJson, slots)
            else -> engine.processSerial(
                { buildOutputInput(outputName, outputTypeName, data, headers, ruleName, source) },
                slots,
            )
        }

        if (result?.dropped == true) return null
        return if (result?.dataBase64 != null) {
            val decoded =
                try {
                    Base64.decode(result.dataBase64, Base64.DEFAULT)
                } catch (e: IllegalArgumentException) {
                    info.loveyu.mfca.util.LogManager.logWarn("OUTPUT.Plugin", "Invalid dataBase64 from output plugin: ${e.message}")
                    data
                }
            decoded to (headers + (result.headers ?: emptyMap()))
        } else if (result?.headers != null) {
            data to (headers + result.headers)
        } else data to headers
    }

    private fun buildOutputInput(
        outputName: String,
        outputTypeName: String,
        data: ByteArray,
        headers: Map<String, String>,
        ruleName: String,
        source: String,
    ): String {
        return JSONObject().apply {
            put("version", 1)
            put("type", "output")
            put("source", outputName)
            put("outputType", outputTypeName)
            put("dataBase64", Base64.encodeToString(data, Base64.NO_WRAP))
            put("headers", JSONObject(headers))
            put("metadata", JSONObject().apply {
                put("rule", ruleName)
                put("source", source)
                put("outputName", outputName)
            })
        }.toString()
    }
}

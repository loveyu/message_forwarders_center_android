package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.config.models.TransformConfig
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.pipeline.enrich.Enricher
import info.loveyu.mfca.pipeline.expression.*
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

internal fun applyTransform(
    transform: TransformConfig,
    data: ByteArray,
    preParsedJson: JSONObject?,
    inputMessage: InputMessage,
    expressionEngine: ExpressionEngine,
    ruleName: String = ""
): Pair<ByteArray, Map<String, String>>? {
    if (transform.extract == null && transform.formatSteps == null && transform.format == null) {
        return data to inputMessage.headers
    }

    var currentData = data
    var currentJson = preParsedJson

    if (transform.extract != null) {
        val context = buildRuleContext(ruleName, inputMessage)
        val extracted = expressionEngine.evaluateExtractExpression(
            data, currentJson, transform.extract, inputMessage.headers, context
        )
        if (extracted != null) {
            currentData = extracted
            currentJson = try {
                JSONObject(String(currentData))
            } catch (_: Exception) {
                null
            }
        } else {
            return null
        }
    }

    transform.formatSteps?.let { steps ->
        val context =
            mapOf(
                "rule" to ruleName,
                "source" to inputMessage.source,
                "timestamp" to (System.currentTimeMillis() / 1000).toString(),
                "unix" to System.currentTimeMillis().toString(),
                "receivedAt" to (inputMessage.headers["X-ReceivedAt"] ?: System.currentTimeMillis().toString())
            )
        return expressionEngine.applyFormatSteps(steps, currentData, inputMessage.headers, context, initialJson = currentJson)
    }
    transform.format?.let { template ->
        val context =
            mapOf(
                "rule" to ruleName,
                "source" to inputMessage.source,
                "timestamp" to (System.currentTimeMillis() / 1000).toString(),
                "unix" to System.currentTimeMillis().toString(),
                "receivedAt" to (inputMessage.headers["X-ReceivedAt"] ?: System.currentTimeMillis().toString())
            )
        return expressionEngine.evaluateFormatTemplate(template, currentData, currentJson, inputMessage.headers, context) to inputMessage.headers
    }

    return currentData to inputMessage.headers
}

internal suspend fun applyEnrich(
    enrichSpec: String,
    data: ByteArray,
    preParsedJson: JSONObject?,
    enrichers: java.util.concurrent.ConcurrentHashMap<String, Enricher>
): ByteArray? = applyEnrichWithJson(enrichSpec, data, preParsedJson, enrichers)?.first

/** 执行 enrich 并同时返回已更新的 [JSONObject]，供规则管线复用以省去序列化后的立即重解析。 */
internal suspend fun applyEnrichWithJson(
    enrichSpec: String,
    data: ByteArray,
    preParsedJson: JSONObject?,
    enrichers: java.util.concurrent.ConcurrentHashMap<String, Enricher>
): Pair<ByteArray, JSONObject>? {
    val colonIndex = enrichSpec.indexOf(':')
    if (colonIndex == -1) {
        LogManager.logWarn("RULE", "Invalid enrich spec: $enrichSpec (expected type:parameter)")
        return null
    }
    val type = enrichSpec.substring(0, colonIndex)
    val parameter = enrichSpec.substring(colonIndex + 1)

    val enricher = enrichers[type]
    if (enricher == null) {
        LogManager.logWarn("RULE", "Unknown enricher type: $type")
        return null
    }

    val json = preParsedJson ?: try {
        JSONObject(String(data))
    } catch (e: Exception) {
        LogManager.logWarn("RULE", "Enrich requires JSON data, got non-JSON")
        return null
    }

    val enriched = enricher.enrich(json, parameter) ?: return null
    return enriched.toString().toByteArray() to enriched
}

internal fun applyOutputFormat(
    expressionEngine: ExpressionEngine,
    output: Output,
    data: ByteArray,
    headers: Map<String, String>,
    context: Map<String, String>,
): Pair<ByteArray, Map<String, String>> {
    val steps = output.formatSteps ?: return Pair(data, headers)
    return expressionEngine.applyFormatSteps(steps, data, headers, context)
}

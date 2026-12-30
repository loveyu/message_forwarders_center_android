package info.loveyu.mfca.pipeline.core

import org.json.JSONArray
import org.json.JSONObject

private const val MAX_PREVIEW_CHARS = 512

// ── 追踪数据模型 ──

internal data class RuleTraceResult(
    val source: String,
    val dryRun: Boolean,
    val executeCalls: Boolean,
    val elapsedMs: Long,
    val matchedRules: List<RuleExecutionTrace>,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("source", source)
            put("dryRun", dryRun)
            put("executeCalls", executeCalls)
            put("elapsedMs", elapsedMs)
            put("matchedRuleCount", matchedRules.size)
            put("rules", JSONArray(matchedRules.map { it.toJson() }))
        }
}

internal data class RuleExecutionTrace(
    val ruleName: String,
    val steps: List<StepTrace>,
    val error: String? = null,
    val skippedReason: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("ruleName", ruleName)
            put("stepCount", steps.size)
            if (error != null) put("error", error)
            if (skippedReason != null) put("skippedReason", skippedReason)
            put("steps", JSONArray(steps.map { it.toJson() }))
        }
}

internal data class StepTrace(
    val stepIndex: Int,
    val call: JSONObject? = null,
    val decode: JSONObject? = null,
    val detect: JSONObject? = null,
    val enrich: JSONObject? = null,
    val filter: JSONObject? = null,
    val transform: JSONObject? = null,
    val skipped: Boolean = false,
    val breakTriggered: Boolean = false,
    val outputs: List<OutputTrace> = emptyList(),
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("stepIndex", stepIndex)
            if (call != null) put("call", call)
            if (decode != null) put("decode", decode)
            if (detect != null) put("detect", detect)
            if (enrich != null) put("enrich", enrich)
            if (filter != null) put("filter", filter)
            if (transform != null) put("transform", transform)
            put("skipped", skipped)
            put("breakTriggered", breakTriggered)
            put("outputs", JSONArray(outputs.map { it.toJson() }))
        }
}

internal data class OutputTrace(
    val name: String,
    val found: Boolean,
    val type: String? = null,
    val available: Boolean = false,
    val queueName: String? = null,
    val status: String,
    val reason: String? = null,
    val elapsedMs: Long? = null,
    val dataLength: Int = 0,
    val dataPreview: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("found", found)
            if (type != null) put("type", type)
            put("available", available)
            if (queueName != null) put("queueName", queueName)
            put("status", status)
            if (reason != null) put("reason", reason)
            if (elapsedMs != null) put("elapsedMs", elapsedMs)
            put("dataLength", dataLength)
            if (dataPreview != null) put("dataPreview", dataPreview)
            if (headers.isNotEmpty()) {
                val hdr = JSONObject()
                info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(headers).forEach { (k, v) -> hdr.put(k, v) }
                put("headers", hdr)
            }
        }
}

internal fun previewBytes(data: ByteArray): String {
    if (data.isEmpty()) return ""
    val probeLen = minOf(data.size, 256)
    for (i in 0 until probeLen) {
        if (data[i].toInt() == 0) {
            return "[binary ${data.size} bytes]"
        }
    }
    // 仅解码前端有界字节切片，避免 5MB 图片/大包透传时全量转 String 与正则脱敏引发内存尖峰
    val maxSliceBytes = MAX_PREVIEW_CHARS * 4
    val sliceLen = minOf(data.size, maxSliceBytes)
    val text = info.loveyu.mfca.util.SensitiveRedactor.redactText(String(data, 0, sliceLen, Charsets.UTF_8))
    return if (data.size <= maxSliceBytes && text.length <= MAX_PREVIEW_CHARS) {
        text
    } else {
        text.take(MAX_PREVIEW_CHARS) + "...(truncated, total=${data.size} bytes)"
    }
}

package info.loveyu.mfca.debug

import info.loveyu.mfca.pipeline.core.RuleExecutionTrace
import info.loveyu.mfca.pipeline.core.StepTrace
import org.json.JSONArray
import org.json.JSONObject

/**
 * 单条输入消息的实时调用链会话。
 *
 * 支持同源并发命中多条规则的聚合落库，以及无队列直发回调返回后的结果回填。
 */
internal class LiveMessageTraceSession(
    val traceId: String,
    val createdAt: Long,
    private val startNs: Long,
    val source: String,
    val triggerType: String,
    private val inputSize: Int,
    private val inputPreview: String,
    private val inputHeaders: Map<String, String>,
    expectedRuleCount: Int,
    private val onPersist: (RuleTraceRecord) -> Unit,
    private val onUpdate: (String, String, String, String, Long) -> Unit,
) {
    private val lock = Any()
    private val ruleTraces = arrayOfNulls<RuleExecutionTrace>(expectedRuleCount)
    private val events = mutableListOf<TraceTimelineEvent>()
    private var remainingRules = expectedRuleCount
    private var persistedSubmitted = false

    // 记录直发异步回调前后的状态覆写：key = "ruleIdx:stepIdx:outputIdx"
    private val pendingAsyncResults = mutableMapOf<String, AsyncOutputOutcome>()

    private data class AsyncOutputOutcome(
        val status: String,
        val reason: String?,
        val elapsedMs: Long,
    )

    init {
        addEvent(
            stage = "input",
            status = "received",
            detail = "source=$source, size=$inputSize bytes, matchedRules=$expectedRuleCount",
        )
    }

    fun addEvent(
        stage: String,
        status: String,
        ruleName: String? = null,
        stepIndex: Int? = null,
        target: String? = null,
        detail: String? = null,
    ) {
        synchronized(lock) {
            events.add(
                TraceTimelineEvent(
                    atMs = System.currentTimeMillis(),
                    stage = stage,
                    status = status,
                    ruleName = ruleName,
                    stepIndex = stepIndex,
                    target = target,
                    detail = detail,
                ),
            )
        }
    }

    fun completeRule(ruleIndex: Int, trace: RuleExecutionTrace) {
        synchronized(lock) {
            val patched = applyPendingAsyncOverridesLocked(ruleIndex, trace)
            if (ruleIndex in ruleTraces.indices) {
                ruleTraces[ruleIndex] = patched
            }
            remainingRules = (remainingRules - 1).coerceAtLeast(0)
            if (remainingRules == 0 && !persistedSubmitted) {
                persistedSubmitted = true
                // onPersist 仅向单线程写库队列非阻塞入队，放锁内保证 INSERT 严格先于后续异步回调 UPDATE
                onPersist(buildRecordLocked())
            }
        }
    }

    /** 直发异步发送回调回来后更新对应 OutputTrace 的最终状态，若已落库则提交 SQLite 更新。 */
    fun recordAsyncOutputResult(
        ruleIndex: Int,
        stepIndex: Int,
        outputIndex: Int,
        ruleName: String,
        outputName: String,
        success: Boolean,
        sendElapsedMs: Long,
    ) {
        val status = if (success) "sent" else "send_failed"
        val reason = if (success) null else "output send callback returned false"

        synchronized(lock) {
            events.add(
                TraceTimelineEvent(
                    atMs = System.currentTimeMillis(),
                    stage = "output_callback",
                    status = status,
                    ruleName = ruleName,
                    stepIndex = stepIndex,
                    target = outputName,
                    detail = if (success) "发送成功 (${sendElapsedMs}ms)" else "发送失败 (${sendElapsedMs}ms)",
                ),
            )
            val key = "$ruleIndex:$stepIndex:$outputIndex"
            val existingRule = ruleTraces.getOrNull(ruleIndex)
            if (existingRule == null) {
                pendingAsyncResults[key] = AsyncOutputOutcome(status, reason, sendElapsedMs)
                return
            }
            val updatedRule =
                patchOutputInRule(existingRule, stepIndex, outputIndex, status, reason, sendElapsedMs)
            ruleTraces[ruleIndex] = updatedRule
            if (persistedSubmitted) {
                // 在锁内按快照生成顺序入队 UPDATE，防止多路异步回调乱序覆写
                val rec = buildRecordLocked()
                onUpdate(rec.traceId, rec.status, rec.summary, rec.detailJson ?: "{}", rec.elapsedMs)
            }
        }
    }

    private fun applyPendingAsyncOverridesLocked(
        ruleIndex: Int,
        trace: RuleExecutionTrace,
    ): RuleExecutionTrace {
        var current = trace
        val prefix = "$ruleIndex:"
        val matchedKeys = pendingAsyncResults.keys.filter { it.startsWith(prefix) }
        matchedKeys.forEach { key ->
            val outcome = pendingAsyncResults.remove(key) ?: return@forEach
            val parts = key.split(':')
            val stepIdx = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
            val outIdx = parts.getOrNull(2)?.toIntOrNull() ?: return@forEach
            current =
                patchOutputInRule(
                    current,
                    stepIdx,
                    outIdx,
                    outcome.status,
                    outcome.reason,
                    outcome.elapsedMs,
                )
        }
        return current
    }

    private fun patchOutputInRule(
        ruleTrace: RuleExecutionTrace,
        stepIndex: Int,
        outputIndex: Int,
        newStatus: String,
        reason: String?,
        sendElapsedMs: Long,
    ): RuleExecutionTrace {
        val updatedSteps =
            ruleTrace.steps.map { step ->
                if (step.stepIndex != stepIndex || outputIndex !in step.outputs.indices) {
                    step
                } else {
                    val updatedOutputs =
                        step.outputs.mapIndexed { idx, out ->
                            if (idx != outputIndex) {
                                out
                            } else {
                                out.copy(
                                    status = newStatus,
                                    reason = reason ?: out.reason,
                                    elapsedMs = sendElapsedMs,
                                )
                            }
                        }
                    step.copy(outputs = updatedOutputs)
                }
            }
        return ruleTrace.copy(steps = updatedSteps)
    }

    private fun buildRecordLocked(): RuleTraceRecord {
        val completedRules = ruleTraces.filterNotNull()
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val ruleNames = completedRules.map { it.ruleName }.distinct()
        val outputNames =
            completedRules
                .flatMap { r -> r.steps.flatMap { s -> s.outputs.map { it.name } } }
                .distinct()
        val (status, summary) = summarizeTraceExecution(completedRules)
        val detailJson =
            buildDetailJson(
                traceId = traceId,
                source = source,
                triggerType = triggerType,
                createdAt = createdAt,
                elapsedMs = elapsedMs,
                inputSize = inputSize,
                inputPreview = inputPreview,
                inputHeaders = inputHeaders,
                rules = completedRules,
                events = events.toList(),
            )
        return RuleTraceRecord(
            traceId = traceId,
            createdAt = createdAt,
            elapsedMs = elapsedMs,
            source = source,
            triggerType = triggerType,
            status = status,
            ruleNames = ruleNames,
            outputNames = outputNames,
            summary = summary,
            inputSize = inputSize,
            inputPreview = inputPreview,
            detailJson = detailJson,
        )
    }
}

// ── 汇总与 JSON 构造（纯 JVM 可测） ──

internal fun summarizeTraceExecution(rules: List<RuleExecutionTrace>): Pair<String, String> {
    if (rules.isEmpty()) {
        return RuleTraceRecord.STATUS_NO_RULE to "未匹配到任何规则"
    }

    val hasRuleError = rules.any { !it.error.isNullOrBlank() }
    val blockedEnrichRule =
        rules.firstNotNullOfOrNull { r ->
            r.steps.firstOrNull { it.enrich?.optBoolean("blocked") == true }?.let { step ->
                r.ruleName to (step.enrich?.optString("error").orEmpty().ifBlank { "enrich aborted" })
            }
        }
    val allOutputs =
        rules.flatMap { r -> r.steps.flatMap { s -> s.outputs.map { r.ruleName to it } } }

    if (allOutputs.isEmpty()) {
        if (hasRuleError) {
            val firstErr = rules.first { !it.error.isNullOrBlank() }
            return RuleTraceRecord.STATUS_ERROR to "${firstErr.ruleName}: ${firstErr.error}"
        }
        if (blockedEnrichRule != null) {
            return RuleTraceRecord.STATUS_ERROR to "${blockedEnrichRule.first}: enrich 阻断 (${blockedEnrichRule.second})"
        }
        val firstRule = rules.first()
        val skipReason = describeFirstSkipReason(firstRule.steps)
        val summary =
            if (skipReason != null) "${firstRule.ruleName}: $skipReason"
            else "${firstRule.ruleName}: 所有步骤未产生输出"
        return RuleTraceRecord.STATUS_SKIPPED to summary
    }

    var sentCount = 0
    var enqueuedCount = 0
    var dispatchingCount = 0
    var errorCount = if (hasRuleError) 1 else 0
    var skippedCount = 0

    for ((_, out) in allOutputs) {
        when (out.status) {
            "sent",
            "dispatched" -> sentCount++
            "enqueued" -> enqueuedCount++
            "dispatching" -> dispatchingCount++
            "send_failed",
            "enqueue_failed",
            "queue_not_found",
            "not_found" -> errorCount++
            else -> skippedCount++
        }
    }

    val successCount = sentCount + enqueuedCount
    val status =
        when {
            errorCount > 0 && successCount > 0 -> RuleTraceRecord.STATUS_PARTIAL
            errorCount > 0 -> RuleTraceRecord.STATUS_ERROR
            successCount > 0 && skippedCount > 0 -> RuleTraceRecord.STATUS_PARTIAL
            dispatchingCount > 0 && successCount == 0 && skippedCount == 0 ->
                RuleTraceRecord.STATUS_DISPATCHING
            sentCount > 0 -> RuleTraceRecord.STATUS_SENT
            enqueuedCount > 0 -> RuleTraceRecord.STATUS_ENQUEUED
            dispatchingCount > 0 -> RuleTraceRecord.STATUS_DISPATCHING
            else -> RuleTraceRecord.STATUS_SKIPPED
        }

    // 摘要优先突出异常或跳过的目标，便于列表一眼定位根因
    val headline =
        allOutputs.firstOrNull { (_, o) ->
            o.status in setOf("send_failed", "enqueue_failed", "queue_not_found", "not_found")
        }
            ?: allOutputs.firstOrNull { (_, o) ->
                o.status.startsWith("skipped") || o.status == "dropped_by_plugin"
            }
            ?: allOutputs.first()

    val (rName, out) = headline
    val reasonSuffix = out.reason?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
    val moreSuffix = if (allOutputs.size > 1) " 等 ${allOutputs.size} 项输出" else ""
    val summary = "$rName -> ${out.name}: ${out.status}$reasonSuffix$moreSuffix"
    return status to summary
}

private fun describeFirstSkipReason(steps: List<StepTrace>): String? {
    for (step in steps) {
        if (!step.skipped) continue
        if (step.enrich?.optBoolean("blocked") == true) {
            val err = step.enrich.optString("error").orEmpty()
            return if (err.isNotBlank()) "enrich 阻断: $err" else "enrich 阻断"
        }
        if (step.decode?.optBoolean("passed", true) == false) return "decode 未通过"
        if (step.detect?.optBoolean("passed", true) == false) return "detect 未匹配"
        if (step.filter?.optBoolean("passed", true) == false) return "filter 已过滤"
        if (step.transform?.optBoolean("passed", true) == false) return "extract 为空"
        return "步骤已跳过"
    }
    return null
}

private const val MAX_DETAIL_JSON_CHARS = 256 * 1024

internal fun buildDetailJson(
    traceId: String,
    source: String,
    triggerType: String,
    createdAt: Long,
    elapsedMs: Long,
    inputSize: Int,
    inputPreview: String,
    inputHeaders: Map<String, String>,
    rules: List<RuleExecutionTrace>,
    events: List<TraceTimelineEvent>,
): String {
    val hdrObj = JSONObject()
    info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(inputHeaders).forEach { (k, v) -> hdrObj.put(k, v) }

    val fullJson =
        JSONObject()
            .apply {
                put("traceId", traceId)
                put("source", source)
                put("triggerType", triggerType)
                put("createdAt", createdAt)
                put("elapsedMs", elapsedMs)
                put("inputSize", inputSize)
                put("inputPreview", inputPreview)
                put("inputHeaders", hdrObj)
                put("matchedRuleCount", rules.size)
                put("rules", JSONArray(rules.map { it.toJson() }))
                put("events", JSONArray(events.map { it.toJson() }))
            }
            .toString()

    if (fullJson.length <= MAX_DETAIL_JSON_CHARS) {
        return fullJson
    }

    // 超出单行 SQLite 安全上限时，退化为精简合法 JSON，避免 SQLiteBlobTooBigException
    return JSONObject()
        .apply {
            put("traceId", traceId)
            put("source", source)
            put("triggerType", triggerType)
            put("createdAt", createdAt)
            put("elapsedMs", elapsedMs)
            put("inputSize", inputSize)
            put("inputPreview", inputPreview.take(512))
            put("inputHeaders", hdrObj)
            put("matchedRuleCount", rules.size)
            put("truncated", true)
            put("originalDetailLength", fullJson.length)
            put("rules", JSONArray())
            put("events", JSONArray(events.takeLast(32).map { it.toJson() }))
        }
        .toString()
}

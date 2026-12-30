package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.config.models.RuleConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.pipeline.enrich.EnrichAbortException
import info.loveyu.mfca.pipeline.expression.evaluateDecodePipeline
import info.loveyu.mfca.pipeline.expression.executeTwoPhaseFilter
import info.loveyu.mfca.service.ForwardService
import kotlinx.coroutines.runBlocking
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

// ── 规则管道追踪执行 ──

/**
 * 同步追踪一条消息在规则引擎中的完整执行路径。
 *
 * @param inputMessage 注入的输入消息
 * @param dryRun true 时仅演练不触发真实 Output 发送与剪贴板时间戳副作用
 * @param executeCalls dryRun 模式下是否允许执行外部 HTTP call 步骤（默认 false 避免副作用）
 * @param targetRuleName 可选：仅追踪指定名称的规则
 */
internal fun RuleEngine.traceMessage(
    inputMessage: InputMessage,
    dryRun: Boolean = true,
    executeCalls: Boolean = false,
    targetRuleName: String? = null,
): RuleTraceResult {
    val startNs = System.nanoTime()
    val candidateRules =
        if (!targetRuleName.isNullOrBlank()) {
            val fromSource = getRulesForInput(inputMessage.source).filter { it.name == targetRuleName }
            if (fromSource.isNotEmpty()) {
                fromSource
            } else {
                listOfNotNull(getAllRules()[targetRuleName])
            }
        } else {
            getRulesForInput(inputMessage.source)
        }

    val traces =
        candidateRules.map { rule ->
            try {
                traceRule(rule, inputMessage, dryRun, executeCalls)
            } catch (e: Exception) {
                RuleExecutionTrace(
                    ruleName = rule.name,
                    steps = emptyList(),
                    error = e.message ?: e::class.java.simpleName,
                )
            }
        }

    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
    return RuleTraceResult(
        source = inputMessage.source,
        dryRun = dryRun,
        executeCalls = executeCalls,
        elapsedMs = elapsedMs,
        matchedRules = traces,
    )
}

private fun RuleEngine.traceRule(
    rule: RuleConfig,
    inputMessage: InputMessage,
    dryRun: Boolean,
    executeCalls: Boolean,
): RuleExecutionTrace {
    val ctx = context
    if (ctx != null && (!rule.whenCondition.isNullOrBlank() || !rule.deny.isNullOrBlank())) {
        val eval = info.loveyu.mfca.util.network.NetworkChecker.getEnableReason(ctx, rule.whenCondition, rule.deny)
        if (!eval.enabled) {
            return RuleExecutionTrace(
                ruleName = rule.name,
                steps = emptyList(),
                skippedReason = eval.reason ?: "rule when/deny condition not met",
            )
        }
    }
    var currentData = inputMessage.data
    var currentHeaders = inputMessage.headers
    var currentJson: JSONObject? = parseJson(currentData)
    val stepTraces = mutableListOf<StepTrace>()

    for ((index, step) in rule.pipeline.withIndex()) {
        val transform = step.transform
        var skipStep = false
        var callTrace: JSONObject? = null
        var decodeTrace: JSONObject? = null
        var detectTrace: JSONObject? = null
        var enrichTrace: JSONObject? = null
        var filterTrace: JSONObject? = null
        var transformTrace: JSONObject? = null

        // 1. call 步骤
        if (transform?.call != null) {
            if (!dryRun || executeCalls) {
                try {
                    val (newData, newHeaders) =
                        callHandler.executeCallStepsSync(
                            transform.call,
                            currentData,
                            currentHeaders,
                            buildRuleContext(rule.name, inputMessage.copy(headers = currentHeaders)),
                            rule.name,
                        )
                    val dataChanged = newData !== currentData
                    val headersChanged = newHeaders != currentHeaders
                    if (dataChanged) {
                        currentData = newData
                        currentJson = parseJson(currentData)
                    }
                    currentHeaders = newHeaders
                    callTrace =
                        JSONObject().apply {
                            put("executed", true)
                            put("stepCount", transform.call.size)
                            put("dataChanged", dataChanged)
                            put("headersChanged", headersChanged)
                            if (dataChanged) put("outputPreview", previewBytes(currentData))
                        }
                } catch (e: Exception) {
                    callTrace =
                        JSONObject().apply {
                            put("executed", true)
                            put("stepCount", transform.call.size)
                            put("error", e.message ?: e::class.java.simpleName)
                        }
                }
            } else {
                callTrace =
                    JSONObject().apply {
                        put("executed", false)
                        put("stepCount", transform.call.size)
                        put("skippedReason", "dry_run")
                    }
            }
        }

        // 2. decode 步骤
        if (transform?.decode != null) {
            val decoded = expressionEngine.evaluateDecodePipeline(transform.decode!!, currentData)
            if (decoded != null) {
                currentData = decoded
                currentJson = parseJson(currentData)
                decodeTrace =
                    JSONObject().apply {
                        put("spec", transform.decode)
                        put("passed", true)
                        put("outputLength", currentData.size)
                        put("outputPreview", previewBytes(currentData))
                    }
            } else {
                decodeTrace =
                    JSONObject().apply {
                        put("spec", transform.decode)
                        put("passed", false)
                    }
                skipStep = true
            }
        }

        // 3. detect 步骤
        if (!skipStep && transform?.detect != null) {
            val passed = detectMedia(currentData, transform.detect)
            detectTrace =
                JSONObject().apply {
                    put("spec", transform.detect)
                    put("passed", passed)
                }
            if (!passed) {
                skipStep = true
            }
        }

        // 4. enrich 步骤
        if (!skipStep && transform?.enrich != null) {
            if (dryRun && !executeCalls) {
                enrichTrace =
                    JSONObject().apply {
                        put("spec", transform.enrich)
                        put("applied", false)
                        put("skippedReason", "dry_run")
                    }
            } else {
                try {
                    val enriched =
                        runBlocking {
                            applyEnrich(transform.enrich, currentData, currentJson, enrichers)
                        }
                    if (enriched != null) {
                        currentData = enriched
                        currentJson = parseJson(currentData)
                        enrichTrace =
                            JSONObject().apply {
                                put("spec", transform.enrich)
                                put("applied", true)
                                put("outputPreview", previewBytes(currentData))
                            }
                    } else {
                        enrichTrace =
                            JSONObject().apply {
                                put("spec", transform.enrich)
                                put("applied", false)
                            }
                    }
                } catch (e: EnrichAbortException) {
                    enrichTrace =
                        JSONObject().apply {
                            put("spec", transform.enrich)
                            put("applied", false)
                            put("blocked", true)
                            put("error", e.message ?: e::class.java.simpleName)
                        }
                    skipStep = true
                } catch (e: Exception) {
                    enrichTrace =
                        JSONObject().apply {
                            put("spec", transform.enrich)
                            put("applied", false)
                            put("error", e.message ?: e::class.java.simpleName)
                        }
                }
            }
        }

        // 5. filter 步骤
        if (!skipStep && transform?.filter != null) {
            val passed =
                expressionEngine.executeTwoPhaseFilter(
                    transform.filter!!,
                    currentJson,
                    currentData,
                    currentHeaders,
                )
            filterTrace =
                JSONObject().apply {
                    put("spec", transform.filter)
                    put("passed", passed)
                }
            if (!passed) {
                skipStep = true
            } else if (
                !dryRun &&
                    (transform.filter!!.contains("clipboardUpdateBefore") || transform.filter!!.contains("clipboardNew"))
            ) {
                ClipboardHistoryDbHelper.updateLastPassedTime(String(currentData))
            }
        }

        // 6. extract / format 转换步骤
        if (
            !skipStep &&
                transform != null &&
                (transform.extract != null || transform.format != null || transform.formatSteps != null)
        ) {
            val msgForTransform = inputMessage.copy(headers = currentHeaders)
            val transformedPair =
                applyTransform(transform, currentData, currentJson, msgForTransform, expressionEngine, rule.name)
            if (transformedPair == null) {
                transformTrace =
                    JSONObject().apply {
                        if (transform.extract != null) put("extract", transform.extract)
                        if (transform.format != null) put("format", transform.format)
                        put("passed", false)
                    }
                skipStep = true
            } else {
                val (transformedData, transformedHeaders) = transformedPair
                val changed = transformedData !== currentData
                currentHeaders = transformedHeaders
                if (changed) {
                    currentData = transformedData
                    currentJson = parseJson(currentData)
                }
                transformTrace =
                    JSONObject().apply {
                        if (transform.extract != null) put("extract", transform.extract)
                        if (transform.format != null) put("format", transform.format)
                        put("passed", true)
                        put("changed", changed)
                        put("outputLength", currentData.size)
                        put("outputPreview", previewBytes(currentData))
                    }
            }
        }

        if (skipStep) {
            val breakTriggered = transform?.breakOnReject == true
            stepTraces.add(
                StepTrace(
                    stepIndex = index,
                    call = callTrace,
                    decode = decodeTrace,
                    detect = detectTrace,
                    enrich = enrichTrace,
                    filter = filterTrace,
                    transform = transformTrace,
                    skipped = true,
                    breakTriggered = breakTriggered,
                ),
            )
            if (breakTriggered) break
            continue
        }

        // 7. output 分发/演练
        val outputTraces =
            step.to.map { outputName ->
                val output = OutputManager.getOutput(outputName)
                if (output == null) {
                    OutputTrace(
                        name = outputName,
                        found = false,
                        status = "not_found",
                    )
                } else {
                    val effectiveMsg = inputMessage.copy(headers = currentHeaders)
                    val ruleCtx = buildRuleContext(rule.name, effectiveMsg)
                    val (outData, outHeaders) =
                        applyOutputFormat(expressionEngine, output, currentData, currentHeaders, ruleCtx)
                    val available = output.isAvailable()
                    val canQueueUnavailable = !available && output.canQueueWhenUnavailable()
                    val unavailableReason = if (available) null else output.unavailableReason()
                    val forwardingBlocked =
                        !ForwardService.isForwardingEnabled && output.type != OutputType.internal
                    val (status, reason) =
                        when {
                            forwardingBlocked -> "skipped_forwarding_paused" to "全局转发已暂停"
                            !available && !canQueueUnavailable ->
                                "skipped_unavailable" to (unavailableReason ?: "output unavailable")
                            dryRun -> "dry_run" to (if (canQueueUnavailable) "输出暂不可用，将入队补偿" else null)
                            else -> {
                                val outcome =
                                    outputDispatcher.dispatchToOutput(
                                        output,
                                        outputName,
                                        outData,
                                        outHeaders,
                                        rule.name,
                                        inputMessage.source,
                                        onForwarded,
                                        inputMessage.isDeadLetter,
                                    )
                                outcome.status to outcome.reason
                            }
                        }
                    OutputTrace(
                        name = outputName,
                        found = true,
                        type = output.type.name,
                        available = available,
                        queueName = output.queueRef?.name,
                        status = status,
                        reason = reason,
                        dataLength = outData.size,
                        dataPreview = previewBytes(outData),
                        headers = outHeaders,
                    )
                }
            }

        stepTraces.add(
            StepTrace(
                stepIndex = index,
                call = callTrace,
                decode = decodeTrace,
                detect = detectTrace,
                enrich = enrichTrace,
                filter = filterTrace,
                transform = transformTrace,
                skipped = false,
                breakTriggered = false,
                outputs = outputTraces,
            ),
        )
    }

    return RuleExecutionTrace(ruleName = rule.name, steps = stepTraces)
}

internal fun previewBytes(data: ByteArray): String {
    if (data.isEmpty()) return ""
    val probeLen = minOf(data.size, 256)
    for (i in 0 until probeLen) {
        if (data[i].toInt() == 0) {
            return "[binary ${data.size} bytes]"
        }
    }
    val text = String(data, Charsets.UTF_8)
    return if (text.length <= MAX_PREVIEW_CHARS) {
        text
    } else {
        text.take(MAX_PREVIEW_CHARS) + "...(truncated, total=${data.size} bytes)"
    }
}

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
import org.json.JSONObject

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
                    error = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName),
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

        // 1. call 步骤（dryRun 即使勾选 executeCalls 也隔离本地 shell 写副作用命令）
        if (transform?.call != null) {
            val hasShellCall = callHandler.hasShellCall(transform.call)
            if (!dryRun || (executeCalls && !hasShellCall)) {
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
                            put("error", info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName))
                        }
                }
            } else {
                callTrace =
                    JSONObject().apply {
                        put("executed", false)
                        put("stepCount", transform.call.size)
                        put("skippedReason", if (dryRun && executeCalls && hasShellCall) "dry_run_shell_blocked" else "dry_run")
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

        // 4. enrich 步骤（dryRun 下即使勾选 executeCalls 也强制隔离带外部写副作用的 Enricher，防覆盖线上中继槽位/写库）
        if (!skipStep && transform?.enrich != null) {
            val enrichType = transform.enrich.substringBefore(':').trim()
            val targetEnricher = enrichers[enrichType]
            val blockedByDryRunSideEffect = dryRun && targetEnricher?.hasWriteSideEffect == true
            if ((dryRun && !executeCalls) || blockedByDryRunSideEffect) {
                enrichTrace =
                    JSONObject().apply {
                        put("spec", transform.enrich)
                        put("applied", false)
                        put("skippedReason", if (blockedByDryRunSideEffect) "dry_run_side_effect" else "dry_run")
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
                            put("error", info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName))
                        }
                    skipStep = true
                } catch (e: Exception) {
                    enrichTrace =
                        JSONObject().apply {
                            put("spec", transform.enrich)
                            put("applied", false)
                            put("error", info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName))
                        }
                }
            }
        }

        // 5. filter 步骤
        if (!skipStep && transform?.filter != null) {
            val trackClipboard =
                !dryRun &&
                    (transform.filter!!.contains("clipboardUpdateBefore") ||
                        transform.filter!!.contains("clipboardNew"))
            val checkedTexts = if (trackClipboard) linkedSetOf<String>() else null
            val passed =
                if (checkedTexts != null) {
                    clipboardCheckedTexts.set(checkedTexts)
                    try {
                        expressionEngine.executeTwoPhaseFilter(
                            transform.filter!!,
                            currentJson,
                            currentData,
                            currentHeaders,
                        )
                    } finally {
                        clipboardCheckedTexts.remove()
                    }
                } else {
                    expressionEngine.executeTwoPhaseFilter(
                        transform.filter!!,
                        currentJson,
                        currentData,
                        currentHeaders,
                    )
                }
            filterTrace =
                JSONObject().apply {
                    put("spec", transform.filter)
                    put("passed", passed)
                }
            if (!passed) {
                skipStep = true
            } else if (checkedTexts != null) {
                if (checkedTexts.isNotEmpty()) {
                    checkedTexts.forEach { ClipboardHistoryDbHelper.updateLastPassedTime(it) }
                } else {
                    ClipboardHistoryDbHelper.updateLastPassedTime(String(currentData))
                }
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

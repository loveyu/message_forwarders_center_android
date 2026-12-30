package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.config.models.PipelineStep
import info.loveyu.mfca.config.models.RuleConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.pipeline.enrich.EnrichAbortException
import info.loveyu.mfca.pipeline.expression.evaluateDecodePipeline
import info.loveyu.mfca.pipeline.expression.executeTwoPhaseFilter
import info.loveyu.mfca.pipeline.expression.truncateForLog
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 规则管道单步执行逻辑（供 [RuleEngine] 的异步与同步入口复用）。
 */
internal suspend fun RuleEngine.executeRulePipeline(
    rule: RuleConfig,
    inputMessage: InputMessage,
    collector: RuleLiveTraceCollector? = null,
) {
    LogManager.logDebug("RULE", "Processing rule: ${rule.name} (${rule.pipeline.size} steps)")
    runPipelineLoop(
        rule = rule,
        inputMessage = inputMessage,
        collector = collector,
        executeCall = { calls, data, headers ->
            callHandler.executeCallSteps(
                calls,
                data,
                headers,
                buildRuleContext(rule.name, inputMessage.copy(headers = headers)),
                rule.name,
            )
        },
        executeEnrich = { spec, data, json ->
            applyEnrichWithJson(spec, data, json, enrichers)
        },
        executeFilter = { filterExpr, json, data, headers, checkedTexts ->
            withContext(Dispatchers.Default) {
                if (checkedTexts != null) {
                    clipboardCheckedTexts.set(checkedTexts)
                    try {
                        expressionEngine.executeTwoPhaseFilter(filterExpr, json, data, headers)
                    } finally {
                        clipboardCheckedTexts.remove()
                    }
                } else {
                    expressionEngine.executeTwoPhaseFilter(filterExpr, json, data, headers)
                }
            }
        },
    )
}

internal fun RuleEngine.executeRulePipelineSync(
    rule: RuleConfig,
    inputMessage: InputMessage,
    collector: RuleLiveTraceCollector? = null,
) {
    LogManager.logDebug("RULE", "Processing rule (sync): ${rule.name} (${rule.pipeline.size} steps)")
    runBlocking {
        runPipelineLoop(
            rule = rule,
            inputMessage = inputMessage,
            collector = collector,
            executeCall = { calls, data, headers ->
                callHandler.executeCallStepsSync(
                    calls,
                    data,
                    headers,
                    buildRuleContext(rule.name, inputMessage.copy(headers = headers)),
                    rule.name,
                )
            },
            executeEnrich = { spec, data, json ->
                applyEnrichWithJson(spec, data, json, enrichers)
            },
            executeFilter = { filterExpr, json, data, headers, checkedTexts ->
                if (checkedTexts != null) {
                    clipboardCheckedTexts.set(checkedTexts)
                    try {
                        expressionEngine.executeTwoPhaseFilter(filterExpr, json, data, headers)
                    } finally {
                        clipboardCheckedTexts.remove()
                    }
                } else {
                    expressionEngine.executeTwoPhaseFilter(filterExpr, json, data, headers)
                }
            },
        )
    }
}

private suspend inline fun RuleEngine.runPipelineLoop(
    rule: RuleConfig,
    inputMessage: InputMessage,
    collector: RuleLiveTraceCollector?,
    executeCall: suspend (List<Map<String, String>>, ByteArray, Map<String, String>) -> Pair<ByteArray, Map<String, String>>,
    executeEnrich: suspend (String, ByteArray, JSONObject?) -> Pair<ByteArray, JSONObject>?,
    executeFilter: suspend (String, JSONObject?, ByteArray, Map<String, String>, MutableSet<String>?) -> Boolean,
) {
    var currentData = inputMessage.data
    var currentHeaders = inputMessage.headers
    var currentJson: JSONObject? = parseJson(currentData)

    for ((stepIndex, step) in rule.pipeline.withIndex()) {
        collector?.beginStep(stepIndex)
        val transform = step.transform
        var skipStep = false

        if (!skipStep && transform?.call != null) {
            try {
                val (newData, newHeaders) = executeCall(transform.call, currentData, currentHeaders)
                val dataChanged = newData !== currentData
                val headersChanged = newHeaders != currentHeaders
                if (dataChanged) {
                    currentData = newData
                    currentJson = parseJson(currentData)
                }
                currentHeaders = newHeaders
                collector?.recordCallSuccess(transform.call.size, dataChanged, headersChanged, currentData)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeMsg = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)
                LogManager.logWarn("RULE", "Rule [${rule.name}] call steps failed: $safeMsg")
                collector?.recordCallError(transform.call.size, e)
            }
        }

        if (transform?.decode != null) {
            val decoded = expressionEngine.evaluateDecodePipeline(transform.decode!!, currentData)
            if (decoded != null) {
                currentData = decoded
                currentJson = parseJson(currentData)
                collector?.recordDecode(transform.decode!!, true, currentData)
            } else {
                LogManager.logDebug("RULE", "Rule [${rule.name}] decode [${transform.decode}] -> null, SKIPPED")
                collector?.recordDecode(transform.decode!!, false)
                skipStep = true
            }
        }

        if (!skipStep && transform?.detect != null) {
            val detected = detectMedia(currentData, transform.detect)
            collector?.recordDetect(transform.detect, detected)
            if (!detected) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] detect [${transform.detect}] -> SKIPPED")
                skipStep = true
            } else if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] detect [${transform.detect}] -> PASS, dataLen=${currentData.size}")
            }
        }

        if (!skipStep && transform?.enrich != null) {
            try {
                val enriched = executeEnrich(transform.enrich, currentData, currentJson)
                if (enriched != null) {
                    currentData = enriched.first
                    currentJson = enriched.second
                    collector?.recordEnrich(transform.enrich, true, currentData)
                    if (LogManager.isDebugEnabled()) {
                        LogManager.logDebug("RULE", "Rule [${rule.name}] enrich [${transform.enrich}] -> OK, dataLen=${currentData.size}, preview=${previewBytes(currentData)}")
                    }
                } else {
                    collector?.recordEnrich(transform.enrich, false)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: EnrichAbortException) {
                val safeMsg = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)
                LogManager.logWarn("RULE", "Rule [${rule.name}] enrich [${transform.enrich}] aborted step: $safeMsg")
                collector?.recordEnrich(transform.enrich, false, error = safeMsg, blocked = true)
                skipStep = true
            } catch (e: Exception) {
                val safeMsg = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)
                LogManager.logWarn("RULE", "Rule [${rule.name}] enrich [${transform.enrich}] failed: $safeMsg")
                collector?.recordEnrich(transform.enrich, false, error = safeMsg)
            }
        }

        if (!skipStep && transform?.filter != null) {
            val trackClipboard =
                transform.filter!!.contains("clipboardUpdateBefore") ||
                    transform.filter!!.contains("clipboardNew")
            val checkedTexts = if (trackClipboard) linkedSetOf<String>() else null
            val passed = executeFilter(transform.filter!!, currentJson, currentData, currentHeaders, checkedTexts)
            collector?.recordFilter(transform.filter!!, passed)
            if (!passed) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] filter [${transform.filter}] -> REJECTED")
                skipStep = true
            } else {
                if (LogManager.isDebugEnabled()) {
                    LogManager.logDebug("RULE", "Rule [${rule.name}] filter [${transform.filter}] -> PASS, dataLen=${currentData.size}, preview=${previewBytes(currentData)}")
                }
                if (checkedTexts != null) {
                    if (checkedTexts.isNotEmpty()) {
                        checkedTexts.forEach { ClipboardHistoryDbHelper.updateLastPassedTime(it) }
                    } else {
                        ClipboardHistoryDbHelper.updateLastPassedTime(String(currentData))
                    }
                }
            }
        }

        if (!skipStep && transform != null) {
            val hasTransformSpec =
                transform.extract != null || transform.format != null || transform.formatSteps != null
            val msgForTransform = inputMessage.copy(headers = currentHeaders)
            val transformedPair = applyTransform(transform, currentData, currentJson, msgForTransform, expressionEngine, rule.name)
            if (transformedPair == null) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] extract [${transform.extract}] -> null, SKIPPED")
                if (hasTransformSpec) collector?.recordTransform(transform.extract, transform.format, passed = false)
                skipStep = true
            } else {
                val (transformedData, transformedHeaders) = transformedPair
                val dataChanged = transformedData !== currentData
                currentHeaders = transformedHeaders
                if (dataChanged) {
                    currentData = transformedData
                    currentJson = parseJson(currentData)
                    if (hasTransformSpec) collector?.recordTransform(transform.extract, transform.format, passed = true, changed = true, currentData = currentData)
                    if (LogManager.isDebugEnabled()) {
                        LogManager.logDebug("RULE", "Rule [${rule.name}] transform extract=[${transform.extract}], format=[${transform.format}] -> OK, dataLen=${currentData.size}, preview=${previewBytes(currentData)}")
                    }
                } else {
                    if (hasTransformSpec) collector?.recordTransform(transform.extract, transform.format, passed = true, changed = false, currentData = currentData)
                    if (LogManager.isDebugEnabled()) {
                        LogManager.logDebug("RULE", "Rule [${rule.name}] transform extract=[${transform.extract}], format=[${transform.format}] -> unchanged")
                    }
                }
            }
        }

        if (skipStep) {
            val breakTriggered = transform?.breakOnReject == true
            collector?.finishStep(skipped = true, breakTriggered = breakTriggered)
            if (breakTriggered) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] breakOnReject: breaking pipeline")
                break
            }
            continue
        }

        dispatchStepOutputs(rule, step, inputMessage, currentData, currentHeaders, collector)
        collector?.finishStep(skipped = false, breakTriggered = false)
    }
}

private fun RuleEngine.dispatchStepOutputs(
    rule: RuleConfig,
    step: PipelineStep,
    inputMessage: InputMessage,
    currentData: ByteArray,
    currentHeaders: Map<String, String>,
    collector: RuleLiveTraceCollector?,
) {
    step.to.forEach { outputName ->
        val output = OutputManager.getOutput(outputName)
        if (output != null) {
            if (!ForwardService.isForwardingEnabled && output.type != OutputType.internal) {
                LogManager.logDebug("RULE", "转发已暂停, 跳过输出: $outputName")
                collector?.recordOutputSkipped(
                    output = output,
                    outputName = outputName,
                    status = "skipped_forwarding_paused",
                    reason = "全局转发已暂停",
                    available = output.isAvailable(),
                    data = currentData,
                    headers = currentHeaders,
                )
                return@forEach
            }
            if (!output.isAvailable() && !output.canQueueWhenUnavailable()) {
                val reason = output.unavailableReason() ?: "output unavailable"
                LogManager.logInfo("RULE", "Rule [${rule.name}] output -> $outputName: SKIPPED, $reason")
                collector?.recordOutputSkipped(
                    output = output,
                    outputName = outputName,
                    status = "skipped_unavailable",
                    reason = reason,
                    available = false,
                    data = currentData,
                    headers = currentHeaders,
                )
                return@forEach
            }
            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("RULE", "Rule [${rule.name}] output -> $outputName: sending, dataLen=${currentData.size}, headers=${truncateForLog(info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(currentHeaders).toString())}")
            }
            val effectiveMsg = inputMessage.copy(headers = currentHeaders)
            val ruleCtx = buildRuleContext(rule.name, effectiveMsg)
            val (outData, outHeaders) =
                applyOutputFormat(expressionEngine, output, currentData, currentHeaders, ruleCtx)
            val asyncCallback =
                collector?.let { it.buildAsyncCallback(it.nextOutputIndex(), outputName) }
            val outcome =
                outputDispatcher.dispatchToOutput(
                    output = output,
                    outputName = outputName,
                    outData = outData,
                    outHeaders = outHeaders,
                    ruleName = rule.name,
                    source = inputMessage.source,
                    onForwarded = onForwarded,
                    isDeadLetter = inputMessage.isDeadLetter,
                    onAsyncSendResult = asyncCallback,
                )
            collector?.recordOutputDispatched(output, outputName, outcome, outData, outHeaders)
        } else {
            LogManager.logWarn("RULE", "Rule [${rule.name}] output not found: $outputName")
            collector?.recordOutputNotFound(outputName)
        }
    }
}

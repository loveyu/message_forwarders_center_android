package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.debug.LiveMessageTraceSession
import info.loveyu.mfca.output.Output
import org.json.JSONObject

/**
 * 规则实时执行的轻量级步骤收集器。
 *
 * 仅在远程调试 API 开启且调用链采集启用时实例化；未开启时为 null，对主流程零开销。
 */
internal class RuleLiveTraceCollector(
    private val session: LiveMessageTraceSession,
    private val ruleIndex: Int,
    private val ruleName: String,
) {
    private val stepTraces = mutableListOf<StepTrace>()

    private var currentStepIndex: Int = 0
    private var callTrace: JSONObject? = null
    private var decodeTrace: JSONObject? = null
    private var detectTrace: JSONObject? = null
    private var enrichTrace: JSONObject? = null
    private var filterTrace: JSONObject? = null
    private var transformTrace: JSONObject? = null
    private var currentOutputs = mutableListOf<OutputTrace>()

    fun beginStep(stepIndex: Int) {
        currentStepIndex = stepIndex
        callTrace = null
        decodeTrace = null
        detectTrace = null
        enrichTrace = null
        filterTrace = null
        transformTrace = null
        currentOutputs = mutableListOf()
    }

    fun recordCallSuccess(stepCount: Int, dataChanged: Boolean, headersChanged: Boolean, currentData: ByteArray) {
        callTrace =
            JSONObject().apply {
                put("executed", true)
                put("stepCount", stepCount)
                put("dataChanged", dataChanged)
                put("headersChanged", headersChanged)
                if (dataChanged) put("outputPreview", previewBytes(currentData))
            }
        session.addEvent(
            stage = "call",
            status = "ok",
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            detail = "steps=$stepCount, dataChanged=$dataChanged, headersChanged=$headersChanged",
        )
    }

    fun recordCallError(stepCount: Int, error: Exception) {
        val msg = info.loveyu.mfca.util.SensitiveRedactor.redactText(error.message ?: error::class.java.simpleName)
        callTrace =
            JSONObject().apply {
                put("executed", true)
                put("stepCount", stepCount)
                put("error", msg)
            }
        session.addEvent(
            stage = "call",
            status = "error",
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            detail = msg,
        )
    }

    fun recordDecode(spec: String, passed: Boolean, currentData: ByteArray? = null) {
        decodeTrace =
            JSONObject().apply {
                put("spec", spec)
                put("passed", passed)
                if (passed && currentData != null) {
                    put("outputLength", currentData.size)
                    put("outputPreview", previewBytes(currentData))
                }
            }
        if (!passed) {
            session.addEvent(
                stage = "decode",
                status = "skipped",
                ruleName = ruleName,
                stepIndex = currentStepIndex,
                detail = "decode [$spec] -> null",
            )
        }
    }

    fun recordDetect(spec: String, passed: Boolean) {
        detectTrace =
            JSONObject().apply {
                put("spec", spec)
                put("passed", passed)
            }
        if (!passed) {
            session.addEvent(
                stage = "detect",
                status = "skipped",
                ruleName = ruleName,
                stepIndex = currentStepIndex,
                detail = "detect [$spec] -> false",
            )
        }
    }

    fun recordEnrich(
        spec: String,
        applied: Boolean,
        currentData: ByteArray? = null,
        error: String? = null,
        blocked: Boolean = false,
    ) {
        enrichTrace =
            JSONObject().apply {
                put("spec", spec)
                put("applied", applied)
                if (applied && currentData != null) put("outputPreview", previewBytes(currentData))
                if (blocked) put("blocked", true)
                if (error != null) put("error", error)
            }
        if (error != null) {
            session.addEvent(
                stage = "enrich",
                status = "error",
                ruleName = ruleName,
                stepIndex = currentStepIndex,
                detail = if (blocked) "enrich [$spec] blocked: $error" else "enrich [$spec] failed: $error",
            )
        }
    }

    fun recordFilter(spec: String, passed: Boolean) {
        filterTrace =
            JSONObject().apply {
                put("spec", spec)
                put("passed", passed)
            }
        session.addEvent(
            stage = "filter",
            status = if (passed) "pass" else "rejected",
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            detail = spec,
        )
    }

    fun recordTransform(
        extract: String?,
        format: String?,
        passed: Boolean,
        changed: Boolean = false,
        currentData: ByteArray? = null,
    ) {
        transformTrace =
            JSONObject().apply {
                if (extract != null) put("extract", extract)
                if (format != null) put("format", format)
                put("passed", passed)
                if (passed && currentData != null) {
                    put("changed", changed)
                    put("outputLength", currentData.size)
                    put("outputPreview", previewBytes(currentData))
                }
            }
        if (!passed) {
            session.addEvent(
                stage = "transform",
                status = "skipped",
                ruleName = ruleName,
                stepIndex = currentStepIndex,
                detail = "extract [$extract] -> null",
            )
        }
    }

    fun recordOutputNotFound(outputName: String) {
        currentOutputs.add(
            OutputTrace(
                name = outputName,
                found = false,
                status = "not_found",
                reason = "output 未定义",
            ),
        )
        session.addEvent(
            stage = "output",
            status = "not_found",
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            target = outputName,
            detail = "output 未找到",
        )
    }

    fun recordOutputSkipped(
        output: Output,
        outputName: String,
        status: String,
        reason: String,
        available: Boolean,
        data: ByteArray,
        headers: Map<String, String>,
    ) {
        currentOutputs.add(
            OutputTrace(
                name = outputName,
                found = true,
                type = output.type.name,
                available = available,
                queueName = output.queueRef?.name,
                status = status,
                reason = reason,
                dataLength = data.size,
                dataPreview = previewBytes(data),
                headers = headers,
            ),
        )
        session.addEvent(
            stage = "output",
            status = status,
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            target = outputName,
            detail = reason,
        )
    }

    fun nextOutputIndex(): Int = currentOutputs.size

    /** 记录已进入分发器的 Output，返回该 Output 在当前 step 中的索引（供异步发送回调更新）。 */
    fun recordOutputDispatched(
        output: Output,
        outputName: String,
        outcome: OutputDispatchOutcome,
        outData: ByteArray,
        outHeaders: Map<String, String>,
    ): Int {
        val outputIndex = currentOutputs.size
        currentOutputs.add(
            OutputTrace(
                name = outputName,
                found = true,
                type = output.type.name,
                available = true,
                queueName = outcome.queueName ?: output.queueRef?.name,
                status = outcome.status,
                reason = outcome.reason,
                dataLength = outData.size,
                dataPreview = previewBytes(outData),
                headers = info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(outHeaders),
            ),
        )
        session.addEvent(
            stage = "output",
            status = outcome.status,
            ruleName = ruleName,
            stepIndex = currentStepIndex,
            target = outputName,
            detail = outcome.reason ?: outcome.queueName?.let { "queue=$it" } ?: "size=${outData.size}B",
        )
        return outputIndex
    }

    fun buildAsyncCallback(outputIndex: Int, outputName: String): (Boolean, Long) -> Unit {
        val capturedStepIndex = currentStepIndex
        return { success, elapsedMs ->
            session.recordAsyncOutputResult(
                ruleIndex = ruleIndex,
                stepIndex = capturedStepIndex,
                outputIndex = outputIndex,
                ruleName = ruleName,
                outputName = outputName,
                success = success,
                sendElapsedMs = elapsedMs,
            )
        }
    }

    fun finishStep(skipped: Boolean, breakTriggered: Boolean) {
        stepTraces.add(
            StepTrace(
                stepIndex = currentStepIndex,
                call = callTrace,
                decode = decodeTrace,
                detect = detectTrace,
                enrich = enrichTrace,
                filter = filterTrace,
                transform = transformTrace,
                skipped = skipped,
                breakTriggered = breakTriggered,
                outputs = currentOutputs.toList(),
            ),
        )
    }

    fun finishRule(error: String? = null) {
        if (error != null) {
            session.addEvent(
                stage = "rule_error",
                status = "error",
                ruleName = ruleName,
                detail = error,
            )
        }
        session.completeRule(
            ruleIndex,
            RuleExecutionTrace(
                ruleName = ruleName,
                steps = stepTraces.toList(),
                error = error,
            ),
        )
    }
}

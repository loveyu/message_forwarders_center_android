package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.output.FanOut
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.output.plugin.OutputPluginDispatcher
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager

/** 输出分发即时结果（供实时调用链与演练追踪复用）。 */
internal data class OutputDispatchOutcome(
    val status: String,
    val reason: String? = null,
    val queueName: String? = null,
)

internal class RuleEngineOutputDispatcher(
    private val dispatcherLookup: ((String) -> OutputPluginDispatcher?)? = null,
) {
    fun dispatchToOutput(
        output: Output,
        outputName: String,
        outData: ByteArray,
        outHeaders: Map<String, String>,
        ruleName: String,
        source: String,
        onForwarded: (() -> Unit)?,
        isDeadLetter: Boolean = false,
        onAsyncSendResult: ((Boolean, Long) -> Unit)? = null,
    ): OutputDispatchOutcome {
        // ★ Output plugin intercept
        val pluginDispatcher = dispatcherLookup?.invoke(outputName)
        val (data, headers) = if (pluginDispatcher != null) {
            pluginDispatcher.intercept(
                outputName = outputName,
                outputTypeName = output.type.name,
                data = outData,
                headers = outHeaders,
                ruleName = ruleName,
                source = source,
            ) ?: run {
                LogManager.logDebug("RULE", "Rule [$ruleName] -> $outputName: dropped by output plugin")
                return OutputDispatchOutcome(
                    status = "dropped_by_plugin",
                    reason = "被输出插件拦截丢弃",
                )
            }
        } else outData to outHeaders

        val queueRef = if (isDeadLetter) null else output.queueRef

        if (output is FanOut && queueRef == null) {
            val subTargets = output.subTargets()
            if (subTargets.any { it.queueRef != null && !isDeadLetter }) {
                var enqueued = 0
                var failed = 0
                var directSent = 0
                var skipped = 0
                subTargets.forEach { subTarget ->
                    if (!subTarget.isAvailable() && !subTarget.canQueueWhenUnavailable()) {
                        skipped++
                        val reason = subTarget.unavailableReason() ?: "output unavailable"
                        LogManager.logDebug("RULE", "Rule [$ruleName] -> ${subTarget.name}: SKIPPED, $reason")
                        return@forEach
                    }
                    val subQueueRef = if (isDeadLetter) null else subTarget.queueRef
                    if (subQueueRef != null) {
                        val queue = QueueManager.getQueue(subQueueRef.name)
                        if (queue != null) {
                            val queueItem = QueueItem(
                                data = data,
                                metadata = mapOf("rule" to ruleName, "source" to source, "outputName" to subTarget.name),
                                headers = headers,
                                nextAttemptAt = System.currentTimeMillis() + subQueueRef.delay.millis,
                                isDeadLetter = isDeadLetter
                            )
                            if (queue.enqueue(queueItem)) {
                                enqueued++
                                LogManager.logDebug("RULE", "Rule [$ruleName] -> ${subTarget.name}: enqueued to ${subQueueRef.name}")
                                onForwarded?.invoke()
                            } else {
                                failed++
                                LogManager.logWarn("RULE", "Rule [$ruleName] -> ${subTarget.name}: failed to enqueue to ${subQueueRef.name}")
                            }
                        } else {
                            failed++
                            LogManager.logWarn("RULE", "Rule [$ruleName] -> ${subTarget.name}: queue not found: ${subQueueRef.name}")
                        }
                    } else {
                        directSent++
                        val item = QueueItem(
                            data = data,
                            metadata = mapOf("rule" to ruleName, "source" to source, "outputName" to subTarget.name),
                            headers = headers,
                            isDeadLetter = isDeadLetter
                        )
                        subTarget.send(item) { success ->
                            if (success) {
                                LogManager.logDebug("RULE", "Rule [$ruleName] -> ${subTarget.name}: OK")
                                onForwarded?.invoke()
                            } else {
                                LogManager.logWarn("RULE", "Rule [$ruleName] -> ${subTarget.name}: FAILED")
                            }
                        }
                    }
                }
                return when {
                    skipped > 0 && enqueued == 0 && directSent == 0 && failed == 0 ->
                        OutputDispatchOutcome("skipped_unavailable", "扇出目标全部不可用 ($skipped/${subTargets.size})")
                    failed > 0 && enqueued == 0 && directSent == 0 ->
                        OutputDispatchOutcome("enqueue_failed", "扇出队列入队失败 ($failed/${subTargets.size})")
                    enqueued > 0 ->
                        OutputDispatchOutcome("enqueued", "扇出分发: 入队 $enqueued, 直发 $directSent, 跳过 $skipped, 失败 $failed")
                    else ->
                        OutputDispatchOutcome("dispatched", "扇出直发 $directSent 项")
                }
            }
        }

        if (queueRef != null) {
            val queue = QueueManager.getQueue(queueRef.name)
            if (queue != null) {
                val queueItem = QueueItem(
                    data = data,
                    metadata = mapOf("rule" to ruleName, "source" to source, "outputName" to outputName),
                    headers = headers,
                    nextAttemptAt = System.currentTimeMillis() + queueRef.delay.millis,
                    isDeadLetter = isDeadLetter
                )
                return if (queue.enqueue(queueItem)) {
                    LogManager.logDebug("RULE", "Rule [$ruleName] -> $outputName: enqueued to ${queueRef.name}")
                    onForwarded?.invoke()
                    OutputDispatchOutcome(status = "enqueued", queueName = queueRef.name)
                } else {
                    LogManager.logWarn("RULE", "Rule [$ruleName] -> $outputName: failed to enqueue to ${queueRef.name}")
                    OutputDispatchOutcome(
                        status = "enqueue_failed",
                        reason = "队列入队失败: ${queueRef.name}",
                        queueName = queueRef.name,
                    )
                }
            } else {
                LogManager.logWarn("RULE", "Rule [$ruleName] -> $outputName: queue not found: ${queueRef.name}")
                return OutputDispatchOutcome(
                    status = "queue_not_found",
                    reason = "队列未找到: ${queueRef.name}",
                    queueName = queueRef.name,
                )
            }
        } else {
            val item = QueueItem(
                data = data,
                metadata = mapOf("rule" to ruleName, "source" to source, "outputName" to outputName),
                headers = headers,
                isDeadLetter = isDeadLetter
            )
            val sendStartNs = System.nanoTime()
            output.send(item) { success ->
                val sendElapsedMs = ((System.nanoTime() - sendStartNs) / 1_000_000L).coerceAtLeast(0L)
                if (success) {
                    LogManager.logDebug("RULE", "Rule [$ruleName] -> $outputName: OK")
                    onForwarded?.invoke()
                } else {
                    LogManager.logWarn("RULE", "Rule [$ruleName] -> $outputName: FAILED")
                }
                onAsyncSendResult?.invoke(success, sendElapsedMs)
            }
            return OutputDispatchOutcome(status = "dispatching")
        }
    }
}

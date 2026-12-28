package info.loveyu.mfca.output

import info.loveyu.mfca.config.models.QueueRefConfig
import info.loveyu.mfca.queue.QueueItem
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fan-out output that delivers the same message to multiple link outputs independently.
 * Created by OutputManager when a link output config specifies multiple linkIds.
 *
 * If sub-outputs have their own queueRef, RuleEngine will iterate sub-targets directly
 * (via the FanOut interface) so each upstream is queued independently.
 */
class MultiOutput(
    override val name: String,
    private val subOutputs: List<Output>,
    override val queueRef: QueueRefConfig? = null
) : Output, FanOut {

    override val type: OutputType
        get() = subOutputs.firstOrNull()?.type ?: OutputType.mqtt

    override val formatSteps
        get() = subOutputs.firstOrNull()?.formatSteps

    override fun subTargets(): List<Output> = subOutputs

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        if (subOutputs.isEmpty()) {
            callback?.invoke(false)
            return
        }
        val remaining = AtomicInteger(subOutputs.size)
        val anySuccess = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        fun completeSub(subDone: AtomicBoolean, ok: Boolean) {
            if (!subDone.compareAndSet(false, true)) return
            if (ok) anySuccess.set(true)
            if (remaining.decrementAndGet() == 0 && delivered.compareAndSet(false, true)) {
                callback?.invoke(anySuccess.get())
            }
        }
        subOutputs.forEach { sub ->
            val subDone = AtomicBoolean(false)
            try {
                sub.send(item) { ok -> completeSub(subDone, ok) }
            } catch (_: Throwable) {
                completeSub(subDone, false)
            }
        }
    }

    override fun isAvailable(): Boolean = subOutputs.any { it.isAvailable() }

    override fun canQueueWhenUnavailable(): Boolean = subOutputs.any { it.canQueueWhenUnavailable() }

    override fun unavailableReason(): String? {
        if (isAvailable()) return null
        val reasons = subOutputs.mapNotNull { sub -> sub.unavailableReason()?.let { "${sub.name}: $it" } }
        return if (reasons.isNotEmpty()) reasons.joinToString("; ") else "所有上游输出均不可用"
    }
}

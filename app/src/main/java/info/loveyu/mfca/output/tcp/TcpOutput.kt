package info.loveyu.mfca.output.tcp

import android.content.Context
import info.loveyu.mfca.config.models.LinkOutputConfig
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.output.SendResult
import info.loveyu.mfca.output.computeJitteredRetryDelayMs
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * TCP 生产者输出（通过协程 Mutex 串行排队，避免突发慢写阻塞全局 Dispatchers.IO 线程池）。
 */
class TcpOutput(
    private val context: Context,
    override val name: String,
    private val config: LinkOutputConfig,
) : Output {

    override val type: OutputType = OutputType.tcp
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val writeMutex = Mutex()

    override fun shutdown() {
        scope.coroutineContext[Job]?.cancel()
    }

    private val tcpLink: info.loveyu.mfca.link.TcpLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.TcpLink

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        sendWithResult(item) { result -> callback?.invoke(result is info.loveyu.mfca.output.OutputResult.Success) }
    }

    internal fun sendWithResult(
        item: QueueItem,
        callback: ((info.loveyu.mfca.output.OutputResult) -> Unit)?,
    ): Job {
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        fun deliverOnce(result: info.loveyu.mfca.output.OutputResult) {
            if (delivered.compareAndSet(false, true)) callback?.invoke(result)
        }
        val job =
            scope.launch {
                val fromQueue = item.metadata["_inQueue"] == "true"
                val maxAttempts = if (fromQueue) 1 else (config.retry?.maxAttempts ?: 1).coerceAtLeast(1)
                var attempt = 0

                while (attempt < maxAttempts) {
                    when (doSend(item)) {
                        SendResult.SUCCESS -> {
                            deliverOnce(info.loveyu.mfca.output.OutputResult.Success())
                            return@launch
                        }
                        SendResult.SKIP -> {
                            // 网络条件不满足属于有意跳过，不进入 onFailureQueue
                            deliverOnce(info.loveyu.mfca.output.OutputResult.Unavailable)
                            return@launch
                        }
                        SendResult.FAIL_FAST -> {
                            deliverOnce(
                                info.loveyu.mfca.output.OutputResult.Failure(
                                    error = "TCP output [$name] permanent configuration error",
                                    retryable = false,
                                ),
                            )
                            return@launch
                        }
                        SendResult.RETRY -> {}
                    }

                    attempt++
                    if (attempt < maxAttempts) {
                        val baseIntervalMs = config.retry?.interval?.millis ?: 1_000L
                        val retryDelayMs = computeJitteredRetryDelayMs(baseIntervalMs, attempt)
                        LogManager.logDebug("TCP", "[$name] Retry $attempt/$maxAttempts after ${retryDelayMs}ms")
                        delay(retryDelayMs)
                    }
                }

                if (fromQueue) {
                    LogManager.logDebug("TCP", "[$name] Queue attempt failed, delegating retry to queue")
                } else {
                    LogManager.logWarn("TCP", "[$name] Exhausted all $maxAttempts attempt(s)")
                }
                handleOnFailureQueue(item)
                deliverOnce(info.loveyu.mfca.output.OutputResult.Failure("TCP send failed after $maxAttempts attempt(s)"))
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                deliverOnce(info.loveyu.mfca.output.OutputResult.Failure("TCP output cancelled"))
            }
        }
        return job
    }

    private suspend fun doSend(item: QueueItem): SendResult {
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) {
            LogManager.logDebug("TCP", "[$name] Skipping: output network conditions not met")
            return SendResult.SKIP
        }

        val link = tcpLink
        if (link == null) {
            LogManager.logError("TCP", "[$name] Link not found: ${config.linkId}")
            return SendResult.FAIL_FAST
        }

        if (item.data.size > link.maxPacketLength) {
            LogManager.logWarn(
                "TCP",
                "[$name] Rejecting oversized payload: ${item.data.size}B > maxLength=${link.maxPacketLength}B",
            )
            return SendResult.FAIL_FAST
        }

        if (!LinkManager.shouldEnableLink(config.linkId)) {
            LogManager.logDebug("TCP", "[$name] Skipping: link network conditions not met")
            return SendResult.SKIP
        }

        if (!link.isConnected()) {
            if (link.isConnecting()) {
                LogManager.logDebug("TCP", "[$name] Skipping: link is connecting")
                return SendResult.RETRY
            }
            val connectedNow = link.connect() && link.isConnected()
            if (!connectedNow) {
                return SendResult.RETRY
            }
        }

        if (LogManager.isDebugEnabled()) {
            LogManager.logDebug("TCP", "[$name] Sending dataLen=${item.data.size}")
        }
        return writeMutex.withLock {
            if (link.send(item.data)) SendResult.SUCCESS else SendResult.RETRY
        }
    }

    private fun handleOnFailureQueue(item: QueueItem) {
        if (item.metadata["_inQueue"] == "true" || item.isDeadLetter) return
        val queueRef = config.onFailureQueue ?: return

        val failItem =
            item.copy(
                metadata =
                    item.metadata +
                        mapOf(
                            "outputName" to name,
                            "failedAt" to System.currentTimeMillis().toString(),
                        ),
                retryCount = 0,
                nextAttemptAt = System.currentTimeMillis() + queueRef.delay.millis,
            )

        val queue = QueueManager.getQueue(queueRef.name)
        val queued =
            queue?.enqueue(failItem)
                ?: run {
                    LogManager.logWarn("TCP", "[$name] onFailureQueue not found: ${queueRef.name}")
                    false
                }

        if (queued) {
            LogManager.logDebug("TCP", "[$name] Queued failed item to onFailureQueue=${queueRef.name}")
        } else {
            LogManager.logWarn("TCP", "[$name] Failed to enqueue item to onFailureQueue: ${queueRef.name}")
        }
    }

    override fun canQueueWhenUnavailable(): Boolean {
        if (queueRef == null && config.onFailureQueue == null) return false
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) return false
        return LinkManager.shouldEnableLink(config.linkId) && tcpLink != null
    }

    override fun isAvailable(): Boolean {
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) return false
        if (!LinkManager.shouldEnableLink(config.linkId)) return false
        val link = tcpLink ?: return false
        return link.isConnected()
    }

    override fun unavailableReason(): String? {
        val link = tcpLink
        return info.loveyu.mfca.output.resolveLinkOutputUnavailableReason(
            context = context,
            outputWhen = config.whenCondition,
            outputDeny = config.deny,
            linkId = config.linkId,
            hasLinkInstance = link != null,
            isLinkConnected = link?.isConnected() == true,
        )
    }
}

package info.loveyu.mfca.output.tcp

import android.content.Context
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.output.SendResult
import info.loveyu.mfca.config.models.LinkOutputConfig
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * TCP 生产者输出
 *
 * 重试逻辑:
 *   retry.maxAttempts — 最大尝试次数（默认 1，即不重试）
 *   retry.interval    — 每次重试前等待时长
 *
 * 最终失败处理 (onFailureQueue):
 *   将消息放入失败队列异步重试，队列消费者会路由回本输出
 */
class TcpOutput(
    private val context: Context,
    override val name: String,
    private val config: LinkOutputConfig
) : Output {

    override val type: OutputType = OutputType.tcp
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun shutdown() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private val tcpLink: info.loveyu.mfca.link.TcpLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.TcpLink

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        fun deliverOnce(ok: Boolean) {
            if (delivered.compareAndSet(false, true)) callback?.invoke(ok)
        }
        val job =
            scope.launch {
                val maxAttempts = (config.retry?.maxAttempts ?: 1).coerceAtLeast(1)
                var attempt = 0

                while (attempt < maxAttempts) {
                    when (doSend(item)) {
                        SendResult.SUCCESS -> {
                            deliverOnce(true)
                            return@launch
                        }
                        SendResult.SKIP -> {
                            handleOnFailureQueue(item)
                            deliverOnce(false)
                            return@launch
                        }
                        SendResult.RETRY -> {}
                    }

                    attempt++
                    if (attempt < maxAttempts) {
                        val intervalMs = config.retry?.interval?.millis ?: 1_000L
                        LogManager.logDebug("TCP", "[$name] Retry $attempt/$maxAttempts after ${intervalMs}ms")
                        delay(intervalMs)
                    }
                }

                LogManager.logWarn("TCP", "[$name] Exhausted all $maxAttempts attempt(s)")
                handleOnFailureQueue(item)
                deliverOnce(false)
            }
        job.invokeOnCompletion { cause -> if (cause != null) deliverOnce(false) }
    }

    private fun doSend(item: QueueItem): SendResult {
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) {
            LogManager.logDebug("TCP", "[$name] Skipping: output network conditions not met")
            return SendResult.SKIP
        }

        val link = tcpLink
        if (link == null) {
            LogManager.logError("TCP", "[$name] Link not found: ${config.linkId}")
            return SendResult.RETRY
        }

        if (!link.isConnected()) {
            if (!LinkManager.shouldEnableLink(config.linkId)) {
                LogManager.logDebug("TCP", "[$name] Skipping: link network conditions not met")
                return SendResult.SKIP
            }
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
        return if (link.send(item.data)) SendResult.SUCCESS else SendResult.RETRY
    }

    private fun handleOnFailureQueue(item: QueueItem) {
        // If item is being processed by the queue layer, skip — retry is handled by the queue
        if (item.metadata["_inQueue"] == "true" || item.isDeadLetter) return
        val queueRef = config.onFailureQueue ?: return

        val failItem = item.copy(
            metadata = item.metadata + mapOf(
                "outputName" to name,
                "failedAt" to System.currentTimeMillis().toString()
            ),
            retryCount = 0,
            nextAttemptAt = System.currentTimeMillis() + queueRef.delay.millis
        )

        val queue = QueueManager.getQueue(queueRef.name)
        val queued = queue?.enqueue(failItem) ?: run {
            LogManager.logWarn("TCP", "[$name] onFailureQueue not found: ${queueRef.name}")
            false
        }

        if (queued) {
            LogManager.logDebug("TCP", "[$name] Queued failed item to onFailureQueue=${queueRef.name}")
        } else {
            LogManager.logWarn("TCP", "[$name] Failed to enqueue item to onFailureQueue: ${queueRef.name}")
        }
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

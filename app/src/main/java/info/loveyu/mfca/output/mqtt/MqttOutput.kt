package info.loveyu.mfca.output.mqtt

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

/**
 * MQTT 生产者输出
 *
 * 重试逻辑:
 *   retry.maxAttempts — 最大尝试次数（默认 1，即不重试）；队列消费路径自动收敛为 1 次避免与队列退避双重放大
 *   retry.interval    — 退避基准间隔（附轻度指数退避与随机抖动，打散突发惊群）
 */
class MqttOutput(
    private val context: Context,
    override val name: String,
    private val config: LinkOutputConfig,
) : Output {

    override val type: OutputType = OutputType.mqtt
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun shutdown() {
        scope.coroutineContext[Job]?.cancel()
    }

    private val mqttLink: info.loveyu.mfca.link.MqttLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.MqttLink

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
                            // 网络条件不满足属于有意跳过，不进入 onFailureQueue（避免多链路扇出时无效链路污染队列）
                            deliverOnce(info.loveyu.mfca.output.OutputResult.Unavailable)
                            return@launch
                        }
                        SendResult.FAIL_FAST -> {
                            deliverOnce(
                                info.loveyu.mfca.output.OutputResult.Failure(
                                    error = "MQTT output [$name] non-retryable failure (config or maxPacketBytes limit)",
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
                        LogManager.logDebug(
                            "MQTT",
                            "[$name] Retry $attempt/$maxAttempts after ${retryDelayMs}ms",
                        )
                        delay(retryDelayMs)
                    }
                }

                if (fromQueue) {
                    LogManager.logDebug("MQTT", "[$name] Queue attempt failed, delegating retry to queue")
                } else {
                    LogManager.logWarn("MQTT", "[$name] Exhausted all $maxAttempts attempt(s)")
                }
                handleOnFailureQueue(item)
                deliverOnce(info.loveyu.mfca.output.OutputResult.Failure("MQTT publish failed after $maxAttempts attempt(s)"))
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                deliverOnce(info.loveyu.mfca.output.OutputResult.Failure("MQTT output cancelled"))
            }
        }
        return job
    }

    private suspend fun doSend(item: QueueItem): SendResult {
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) {
            LogManager.logDebug("MQTT", "[$name] Skipping: output network conditions not met")
            return SendResult.SKIP
        }

        val link = mqttLink
        if (link == null) {
            LogManager.logError("MQTT", "[$name] Link not found: ${config.linkId}")
            return SendResult.FAIL_FAST
        }

        val topic = config.topic
        if (topic == null) {
            LogManager.logWarn("MQTT", "[$name] No topic specified")
            return SendResult.FAIL_FAST
        }

        // 单包上限保护：超限包直接 FAIL_FAST，防止撞击 Broker max_packet_size 引发共享链路断连重连风暴
        val estimatedPacketBytes = topic.toByteArray(Charsets.UTF_8).size.toLong() + item.data.size.toLong() + 16L
        val maxPacketBytes = link.maxPacketBytes.toLong()
        if (estimatedPacketBytes > maxPacketBytes) {
            LogManager.logWarn(
                "MQTT",
                "[$name] Rejecting oversized payload on $topic: estimated=${estimatedPacketBytes}B > maxPacketBytes=${maxPacketBytes}B (data=${item.data.size}B)",
            )
            return SendResult.FAIL_FAST
        }

        // 无论 link 是否仍处于半开已连态，发送前先校验链路网络条件，防止切网窗口向失效连接发包并污染失败队列
        if (!LinkManager.shouldEnableLink(config.linkId)) {
            LogManager.logDebug("MQTT", "[$name] Skipping: link network conditions not met")
            return SendResult.SKIP
        }

        if (!link.isConnected()) {
            if (link.isConnecting()) {
                LogManager.logDebug("MQTT", "[$name] Skipping: link is connecting")
                return SendResult.RETRY
            }
            val connectedNow = link.connect() && link.isConnected()
            if (!connectedNow) {
                return SendResult.RETRY
            }
        }

        val qos = config.qos ?: 1
        val retain = config.retain
        // 按每 256KB 线性放宽 ACK 预算，封顶 50s（严格低于队列 90s 消费超时，且 950KB 大包不再退化为 10s）
        val extraTimeoutMs = ((item.data.size.toLong() + 262_143L) / 262_144L) * 4_000L
        val publishTimeoutMs = (10_000L + extraTimeoutMs).coerceAtMost(50_000L)
        if (LogManager.isDebugEnabled()) {
            LogManager.logDebug(
                "MQTT",
                "[$name] Publishing to $topic qos=$qos retain=$retain dataLen=${item.data.size} timeoutMs=$publishTimeoutMs",
            )
        }
        return if (link.sendToTopicAwait(topic, item.data, qos, retain, publishTimeoutMs)) SendResult.SUCCESS else SendResult.RETRY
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
                    LogManager.logWarn("MQTT", "[$name] onFailureQueue not found: ${queueRef.name}")
                    false
                }

        if (queued) {
            LogManager.logDebug("MQTT", "[$name] Queued failed item to onFailureQueue=${queueRef.name}")
        } else {
            LogManager.logWarn("MQTT", "[$name] Failed to enqueue item to onFailureQueue: ${queueRef.name}")
        }
    }

    override fun canQueueWhenUnavailable(): Boolean {
        if (queueRef == null && config.onFailureQueue == null) return false
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) return false
        return LinkManager.shouldEnableLink(config.linkId) && mqttLink != null
    }

    override fun isAvailable(): Boolean {
        if (!NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)) return false
        if (!LinkManager.shouldEnableLink(config.linkId)) return false
        val link = mqttLink ?: return false
        return link.isConnected()
    }

    override fun unavailableReason(): String? {
        val link = mqttLink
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

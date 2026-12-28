package info.loveyu.mfca.link

import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage

/** [MqttLink.sendToTopicAwait] 核心发布实现，拆分以控制 [MqttLink] 文件规模。 */
internal suspend fun MqttLink.sendToTopicAwaitInternal(
    topic: String,
    data: ByteArray,
    qos: Int,
    retain: Boolean,
    timeoutMs: Long,
): Boolean {
    val snapshot = activeConnection
    if (!connected || snapshot == null) {
        LogManager.logWarn("MQTT", "Cannot send to topic for $id: not connected")
        return false
    }
    val sem = snapshot.publishSemaphore
    val acquired = withTimeoutOrNull(timeoutMs) { sem.acquire(); true } ?: false
    if (!acquired) {
        LogManager.logWarn("MQTT", "Publish backpressure wait timed out for $id on $topic (${timeoutMs}ms)")
        return false
    }
    val released = AtomicBoolean(false)
    val releaseSlot: () -> Unit = {
        if (released.compareAndSet(false, true)) {
            sem.release()
        }
    }

    // 拿到背压槽位后二次核对仍为同一连接快照，防止重连期间旧信号量等待者越界写入新连接
    if (!connected || activeConnection !== snapshot || connectEpoch.get() != snapshot.epoch) {
        releaseSlot()
        LogManager.logWarn("MQTT", "Cannot send to topic for $id: connection changed while waiting")
        return false
    }
    val currentClient = snapshot.client
    val publishEpoch = snapshot.epoch
    return try {
        val message =
            MqttMessage(data).apply {
                this.qos = qos
                isRetained = retain
            }
        lastOutboundActivity = System.currentTimeMillis()
        val (ok, err) =
            publishMqttMessageAwait(
                client = currentClient,
                topic = topic,
                message = message,
                timeoutMs = timeoutMs,
                onSlotReleased = releaseSlot,
            )
        if (!ok) {
            LogManager.logWarn("MQTT", "Publish ACK failed for $id on $topic: ${err?.message}")
            // 仅在仍属同一连接代次时统计超时与探活，防止旧连接滞后超时污染新连接或吞掉新连接重连
            if (err is TimeoutException && connectEpoch.get() == publishEpoch) {
                val now = MonotonicClock.elapsedRealtimeMs()
                val prevTimeoutAt = lastAckTimeoutAtMs.get()
                val windowMs = timeoutMs.coerceAtLeast(1_000L)
                val shouldCount = prevTimeoutAt == 0L || (now - prevTimeoutAt >= windowMs)
                if (shouldCount && lastAckTimeoutAtMs.compareAndSet(prevTimeoutAt, now)) {
                    val timeouts = consecutiveAckTimeouts.incrementAndGet()
                    triggerImmediateKeepAliveProbe("publish_ack_timeout")
                    if (timeouts >= MqttLink.MAX_CONSECUTIVE_ACK_TIMEOUTS &&
                        connectEpoch.get() == publishEpoch &&
                        reconnectTriggeredEpoch.getAndSet(publishEpoch) != publishEpoch
                    ) {
                        consecutiveAckTimeouts.set(0)
                        LogManager.logWarn("MQTT", "Publish ACK timed out $timeouts windows for $id, forcing reconnect")
                        runMqttAsync {
                            if (connectEpoch.get() == publishEpoch) {
                                disconnect()
                                ForwardService.triggerTick()
                            }
                        }
                    }
                }
            }
            if (err is Exception) errorListener?.invoke(err)
        } else {
            if (connectEpoch.get() == publishEpoch) {
                consecutiveAckTimeouts.set(0)
                lastAckTimeoutAtMs.set(0L)
            }
            LogManager.logDebug("MQTT", "Published to $topic for $id: ${data.size} bytes (qos=$qos)")
        }
        ok
    } catch (e: kotlinx.coroutines.CancellationException) {
        // 消息已提交 Paho 时不提前 releaseSlot()，避免与 Paho 内部 actualInFlight 漂移（同步入队失败由 publishMqttMessageAwait 内部释放）
        throw e
    } catch (e: MqttException) {
        releaseSlot()
        if (e.reasonCode.toShort() == MqttException.REASON_CODE_MAX_INFLIGHT) {
            LogManager.logWarn("MQTT", "Publish in-flight window saturated for $id (maxInflight=$effectiveMaxInflight): ${e.message}")
        } else {
            LogManager.logError("MQTT", "Publish error for $id: ${formatMqttExceptionDetail(e)}")
        }
        errorListener?.invoke(e)
        false
    } catch (e: Exception) {
        releaseSlot()
        LogManager.logError("MQTT", "Publish error for $id: ${e.message}")
        errorListener?.invoke(e)
        false
    }
}

internal fun MqttLink.sendToTopicInternal(
    topic: String,
    data: ByteArray,
    qos: Int,
    retain: Boolean,
): Boolean {
    if (!connected || client == null) {
        LogManager.logWarn("MQTT", "Cannot send to topic for $id: not connected")
        return false
    }
    return try {
        val message = MqttMessage(data)
        message.qos = qos
        message.isRetained = retain
        lastOutboundActivity = System.currentTimeMillis()
        val token = client?.publish(topic, message)
        // Fire-and-forget: 不再 waitForCompletion，避免阻塞 RuleEngine worker 线程
        // 发布失败通过 connectionLost 回调感知
        LogManager.logDebug("MQTT", "Published to $topic for $id: ${data.size} bytes")
        token != null
    } catch (e: Exception) {
        LogManager.logError("MQTT", "Publish error for $id: ${e.message}")
        errorListener?.invoke(e)
        false
    }
}

internal fun MqttLink.subscribeInternal(topic: String, qos: Int): Boolean {
    topics[topic] = qos
    val currentClient = synchronized(clientLock) { if (connected) client else null }
    if (currentClient == null) {
        LogManager.logDebug("MQTT", "Deferred subscribe to $topic for $id (not connected)")
        return false
    }
    return try {
        currentClient.subscribe(topic, qos)
        lastOutboundActivity = System.currentTimeMillis()
        LogManager.logDebug("MQTT", "Subscribed to $topic for $id (QoS $qos)")
        true
    } catch (e: Exception) {
        LogManager.logError("MQTT", "Subscribe error for $id: ${e.message}")
        errorListener?.invoke(e)
        false
    }
}

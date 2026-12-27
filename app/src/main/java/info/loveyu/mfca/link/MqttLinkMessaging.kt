package info.loveyu.mfca.link

import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.TimeoutException
import org.eclipse.paho.client.mqttv3.MqttMessage

/** [MqttLink.sendToTopicAwait] 核心发布实现，拆分以控制 [MqttLink] 文件规模。 */
internal suspend fun MqttLink.sendToTopicAwaitInternal(
    topic: String,
    data: ByteArray,
    qos: Int,
    retain: Boolean,
    timeoutMs: Long,
): Boolean {
    val currentClient = client
    if (!connected || currentClient == null) {
        LogManager.logWarn("MQTT", "Cannot send to topic for $id: not connected")
        return false
    }
    return try {
        val message =
            MqttMessage(data).apply {
                this.qos = qos
                isRetained = retain
            }
        lastOutboundActivity = System.currentTimeMillis()
        val publishEpoch = connectEpoch.get()
        val (ok, err) = publishMqttMessageAwait(currentClient, topic, message, timeoutMs)
        if (!ok) {
            LogManager.logWarn("MQTT", "Publish ACK failed for $id on $topic: ${err?.message}")
            if (err is TimeoutException) {
                val timeouts = consecutiveAckTimeouts.incrementAndGet()
                triggerImmediateKeepAliveProbe("publish_ack_timeout")
                if (timeouts >= MqttLink.MAX_CONSECUTIVE_ACK_TIMEOUTS) {
                    consecutiveAckTimeouts.set(0)
                    LogManager.logWarn("MQTT", "Publish ACK timed out $timeouts times for $id, forcing reconnect")
                    runMqttAsync {
                        if (connectEpoch.get() == publishEpoch) {
                            disconnect()
                            ForwardService.triggerTick()
                        }
                    }
                }
            }
            if (err is Exception) errorListener?.invoke(err)
        } else {
            consecutiveAckTimeouts.set(0)
            LogManager.logDebug("MQTT", "Published to $topic for $id: ${data.size} bytes (qos=$qos)")
        }
        ok
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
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

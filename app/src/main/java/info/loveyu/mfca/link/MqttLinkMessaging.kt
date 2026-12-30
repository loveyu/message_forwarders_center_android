package info.loveyu.mfca.link

import android.content.Context
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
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
    val estimatedBytes = topic.toByteArray(Charsets.UTF_8).size.toLong() + data.size.toLong() + 16L
    if (estimatedBytes > maxPacketBytes.toLong()) {
        LogManager.logWarn(
            "MQTT",
            "Cannot send to topic for $id: estimated=${estimatedBytes}B > maxPacketBytes=${maxPacketBytes}B",
        )
        return false
    }
    val totalBudgetMs = timeoutMs.coerceAtLeast(1_000L)
    val deadlineMs = MonotonicClock.elapsedRealtimeMs() + totalBudgetMs
    val sem = snapshot.publishSemaphore
    val acquired = withTimeoutOrNull(totalBudgetMs) { sem.acquire(); true } ?: false
    if (!acquired) {
        LogManager.logWarn("MQTT", "Publish backpressure wait timed out for $id on $topic (${totalBudgetMs}ms)")
        return false
    }
    val released = AtomicBoolean(false)
    val releaseSlot: () -> Unit = {
        if (released.compareAndSet(false, true)) {
            sem.release()
        }
    }

    val remainingMs = deadlineMs - MonotonicClock.elapsedRealtimeMs()
    if (remainingMs <= 0L) {
        releaseSlot()
        LogManager.logWarn("MQTT", "Publish deadline exhausted after backpressure wait for $id on $topic (${totalBudgetMs}ms)")
        return false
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
                timeoutMs = remainingMs,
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
    val estimatedBytes = topic.toByteArray(Charsets.UTF_8).size.toLong() + data.size.toLong() + 16L
    if (estimatedBytes > maxPacketBytes.toLong()) {
        LogManager.logWarn("MQTT", "Cannot send to topic for $id: estimated=${estimatedBytes}B > maxPacketBytes=${maxPacketBytes}B")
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

internal fun MqttLink.handleConnectionLostInternal(lostEpoch: Long, cause: Throwable?) {
    val uptime = if (connectedAt > 0) (System.currentTimeMillis() - connectedAt) / 1000 else -1
    connected = false
    LinkManager.notifyLinkStateChanged(id, connected = false)
    LogManager.logWarn(
        "MQTT",
        "Connection lost for $id after ${uptime}s (keepAlive=${effectiveKeepAliveSeconds}s): " +
            formatMqttExceptionDetail(cause),
    )
    if (cause != null) {
        val trace = cause.stackTraceToString().lines().take(5).joinToString(" | ")
        LogManager.logDebug("MQTT", "Connection lost trace for $id: $trace")
    }
    cause?.let { errorListener?.invoke(it as? Exception ?: Exception(it.message)) }
    // 异步释放已失联的 Paho 客户端线程，避免离开 when 网络后滞留空转线程且不阻塞 Paho 回调线程
    runMqttAsync { cleanupClient(expectedEpoch = lostEpoch) }
    // 失效网络快照缓存再触发重连 tick，避免切网瞬间抢跑使用过期 WiFi 缓存重连内网 Broker
    NetworkChecker.invalidateCache()
    ForwardService.triggerTick()
}

internal fun MqttLink.isConditionMismatchAfterFailureInternal(context: Context): Boolean {
    if (config.whenCondition == null && config.deny == null) return false
    return runCatching {
        NetworkChecker.invalidateCache()
        !NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)
    }.getOrDefault(false)
}

internal fun MqttLink.recordConnectFailureInternal(
    myEpoch: Long,
    prefix: String,
    detail: String?,
    isError: Boolean = false,
) {
    consecutiveFailures++
    if (consecutiveFailures == MqttLink.MAX_CONSECUTIVE_FAILURES) hadMaxFailure = true
    val msg = "$prefix ($consecutiveFailures/${MqttLink.MAX_CONSECUTIVE_FAILURES}): $detail"
    if (isError) LogManager.logError("MQTT", msg) else LogManager.logWarn("MQTT", msg)
    if (consecutiveFailures == MqttLink.MAX_CONSECUTIVE_FAILURES) {
        maxFailureCallback?.invoke()
    }
    cleanupClient(expectedEpoch = myEpoch)
}

internal fun MqttLink.disconnectInternal() {
    val toClose =
        synchronized(clientLock) {
            connectEpoch.incrementAndGet()
            consecutiveFailures = 0
            consecutiveAckTimeouts.set(0)
            lastAckTimeoutAtMs.set(0L)
            activeConnection = null
            val current = client
            client = null
            connected = false
            current
        }
    if (toClose != null) {
        closeMqttClientQuietly(id, toClose)
    }
    LinkManager.notifyLinkStateChanged(id, connected = false)
    LogManager.logDebug("MQTT", "Disconnected: $id")
}

internal fun MqttLink.cleanupClientInternal(expectedEpoch: Long?) {
    var wasConnected = false
    val toClose =
        synchronized(clientLock) {
            if (expectedEpoch != null && connectEpoch.get() != expectedEpoch) {
                return
            }
            val current = client
            wasConnected = connected
            client = null
            activeConnection = null
            connected = false
            current
        }
    if (wasConnected) {
        LinkManager.notifyLinkStateChanged(id, connected = false)
    }
    if (toClose != null) {
        closeMqttClientQuietly(id, toClose)
    }
}

internal fun MqttLink.collectHeartbeatStatusInternal(): String? {
    if (!connected) return null
    val now = System.currentTimeMillis()
    val uptimeSec = (now - connectedAt) / 1000
    val idleSec = (now - lastOutboundActivity) / 1000
    return "Heartbeat[$id]: uptime=${uptimeSec}s, idle=${idleSec}s, keepAlive=${effectiveKeepAliveSeconds}s, pingExpected=${idleSec >= effectiveKeepAliveSeconds}"
}

internal fun MqttLink.onTickInternal(): Boolean {
    if (!connected) return false
    val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
    return try {
        mqttClient.onTick()
    } catch (e: Exception) {
        LogManager.logWarn("MQTT", "KeepAlive tick failed for $id: ${e.message}")
        false
    }
}

internal fun MqttLink.coalesceKeepAliveIfWithinWindowInternal(): Boolean {
    if (!connected) return false
    val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
    return try {
        mqttClient.sendCoalescedPingIfWithinWindow().also { sent ->
            if (sent) {
                LogManager.logDebug("MQTT", "Coalesced keepAlive ping for $id (keepAlive=${effectiveKeepAliveSeconds}s)")
            }
        }
    } catch (e: Exception) {
        LogManager.logWarn("MQTT", "Coalesced keepAlive ping failed for $id: ${e.message}")
        false
    }
}

internal fun MqttLink.triggerImmediateKeepAliveProbeInternal(reason: String): Boolean {
    if (!connected) return false
    val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
    return try {
        val sent = mqttClient.triggerImmediateProbe()
        if (sent) {
            LogManager.logInfo("MQTT", "Triggered immediate keepAlive probe for $id: $reason")
            ForwardService.refreshLinkWakeup()
        } else {
            LogManager.logDebug(
                "MQTT",
                "Skipped immediate keepAlive probe for $id ($reason): ping already in flight or client not ready",
            )
        }
        sent
    } catch (e: Exception) {
        LogManager.logWarn("MQTT", "Immediate keepAlive probe failed for $id: ${e.message}")
        false
    }
}

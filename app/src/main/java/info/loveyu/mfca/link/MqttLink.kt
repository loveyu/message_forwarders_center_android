package info.loveyu.mfca.link

import android.content.Context
import androidx.annotation.WorkerThread
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class MqttConnectionSnapshot(
    val epoch: Long,
    val client: MqttAsyncClient,
    val publishSemaphore: kotlinx.coroutines.sync.Semaphore,
)

/**
 * MQTT 连接实现
 */
class MqttLink(override val config: LinkConfig, private val context: Context) : Link {

    override val id: String = config.id

    internal val clientLock = Any()
    private val connectingEpoch = AtomicLong(0L)
    internal val connectEpoch = AtomicLong(0L)

    @Volatile internal var client: MqttAsyncClient? = null
    @Volatile internal var connected = false
    private val mqttMessageListeners = ConcurrentHashMap<String, (String, MqttMessage) -> Unit>()
    @Volatile internal var errorListener: ((Exception) -> Unit)? = null

    internal val topics = ConcurrentHashMap<String, Int>() // topic -> qos

    @Volatile private var consecutiveFailures = 0
    @Volatile private var hadMaxFailure = false
    @Volatile internal var lastConnectAttempt = 0L
    internal val consecutiveAckTimeouts = AtomicInteger(0)
    internal val lastAckTimeoutAtMs = AtomicLong(0L)
    internal val reconnectTriggeredEpoch = AtomicLong(0L)
    @Volatile internal var effectiveMaxInflight = DEFAULT_MQTT_MAX_INFLIGHT
    @Volatile internal var activeConnection: MqttConnectionSnapshot? = null
    private var retryIntervalMs = DEFAULT_RETRY_INTERVAL_MS
    private var autoReconnect = true
    private var maxReconnectDelay = 60L  // seconds
    override var maxFailureCallback: (() -> Unit)? = null
    override var recoveredCallback: (() -> Unit)? = null
    @Volatile private var peerCertificates: List<X509Certificate>? = null
    @Volatile private var resolvedIp: String? = null

    // Heartbeat monitoring
    private var effectiveKeepAliveSeconds = DEFAULT_KEEP_ALIVE_SECONDS
    @Volatile private var connectedAt = 0L
    @Volatile internal var lastOutboundActivity = 0L

    init {
        // Validate DSN protocol is mqtt or mqtts
        val type = LinkType.fromDsn(config.dsn)
        if (type != LinkType.mqtt) {
            throw IllegalArgumentException("MqttLink requires mqtt:// or mqtts:// DSN")
        }
        config.dsn?.let { broker ->
            val settings = resolveMqttRuntimeSettings(broker, config, DEFAULT_RETRY_INTERVAL_MS)
            autoReconnect = settings.autoReconnect
            retryIntervalMs = settings.retryIntervalMs
            maxReconnectDelay = settings.maxReconnectDelay
            effectiveKeepAliveSeconds = settings.keepAliveSeconds
            effectiveMaxInflight = settings.maxInflight
        }
    }

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 5
        internal const val MAX_CONSECUTIVE_ACK_TIMEOUTS = 2
        private const val DEFAULT_RETRY_INTERVAL_MS = 10_000L // 10 seconds
        private const val DEFAULT_KEEP_ALIVE_SECONDS = 90
        private const val MIN_KEEP_ALIVE_SECONDS = 10
        private const val MAX_KEEP_ALIVE_SECONDS = 600
        private const val DEFAULT_LISTENER_KEY = "__default__"

        /** 解析 DSN 中的 keepAliveInterval 参数（秒），限制在合理区间内并兼容默认值。 */
        internal fun resolveKeepAliveSeconds(rawValue: String?): Int {
            return rawValue?.toIntOrNull()?.coerceIn(MIN_KEEP_ALIVE_SECONDS, MAX_KEEP_ALIVE_SECONDS)
                ?: DEFAULT_KEEP_ALIVE_SECONDS
        }
    }

    @WorkerThread
    override fun connect(): Boolean {
        if (connected) return true
        val myEpoch: Long
        synchronized(clientLock) {
            if (connected) return true
            if (connectingEpoch.get() != 0L) return false
            // Backoff: too many consecutive failures
            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                LogManager.logWarn("MQTT", "Skipping connect for $id: too many failures ($consecutiveFailures), waiting for next health check")
                return false
            }

            // Backoff: exponential backoff based on consecutive failures (单调时钟免疫校时回拨)
            val now = MonotonicClock.elapsedRealtimeMs()
            val currentInterval = minOf(
                retryIntervalMs * (1L shl minOf(consecutiveFailures, 10)),
                maxReconnectDelay * 1000
            )
            val elapsedSinceLast = now - lastConnectAttempt
            if (lastConnectAttempt > 0L && elapsedSinceLast in 0 until currentInterval) {
                return false
            }
            lastConnectAttempt = now
            myEpoch = connectEpoch.incrementAndGet()
            connectingEpoch.set(myEpoch)
        }

        var createdClient: MqttAsyncClient? = null
        try {
            val broker = config.dsn ?: return false

            // 重连前显式关闭旧 Paho 客户端，防止每次重连泄漏 ScheduledExecutorService 线程池
            cleanupClient(expectedEpoch = myEpoch)

            val settings = resolveMqttRuntimeSettings(broker, config, DEFAULT_RETRY_INTERVAL_MS)
            effectiveKeepAliveSeconds = settings.keepAliveSeconds
            effectiveMaxInflight = settings.maxInflight
            retryIntervalMs = settings.retryIntervalMs
            autoReconnect = settings.autoReconnect
            maxReconnectDelay = settings.maxReconnectDelay

            LogManager.logDebug("MQTT", "Connecting to ${settings.parsedBroker} as ${settings.clientId} for $id")

            val timer = ElapsedRealtimeHighResolutionTimer()
            val tickPingSender =
                TickDrivenMqttPingSender(
                    clockMs = timer::currentTimeMillis,
                    onPingIdle = { LinkManager.onMqttPingIdle() },
                )
            val localClient =
                TickDrivenMqttAsyncClient(
                    settings.parsedBroker,
                    settings.clientId,
                    MemoryPersistence(),
                    tickPingSender,
                    timer,
                )
            createdClient = localClient

            val options =
                buildMqttConnectOptions(
                    context = context,
                    rawBroker = settings.rawBroker,
                    params = settings.params,
                    tlsConfig = config.tls,
                    keepAliveSeconds = effectiveKeepAliveSeconds,
                    maxInflight = effectiveMaxInflight,
                    onPeerCertificates = { certs -> peerCertificates = certs },
                )

            localClient.setCallback(
                createMqttCallback(
                    id = id,
                    isCurrentEpoch = { connectEpoch.get() == myEpoch },
                    onConnectionLost = { cause -> handleConnectionLost(cause) },
                    onMessageArrived = { topic, msg -> dispatchMqttMessage(topic, msg) },
                ),
            )

            // 仅在发布 client 引用时短时持锁；若期间已被 disconnect() 取消则直接丢弃
            val installed = synchronized(clientLock) {
                if (connectEpoch.get() != myEpoch) {
                    false
                } else {
                    client = localClient
                    true
                }
            }
            if (!installed) {
                closeMqttClientQuietly(id, localClient)
                return false
            }

            val result = localClient.connect(options)
            val connectTimeoutMs = options.connectionTimeout.coerceAtLeast(1) * 1000L
            result?.waitForCompletion(connectTimeoutMs)

            // 握手等待期间可能已被 disconnect() 抢占，此时绝不能把状态置回 connected
            if (connectEpoch.get() != myEpoch) {
                closeMqttClientQuietly(id, localClient)
                return false
            }

            // 在锁内二次核对代次与客户端归属，防止 disconnect() 抢占后出现 connected=true 且 client=null 的假在线态
            val committed = synchronized(clientLock) {
                if (connectEpoch.get() == myEpoch && client === localClient && localClient.isConnected) {
                    // 原子绑定 (epoch, client, publishSemaphore) 连接快照，防止重连后旧信号量等待者越界写入新连接
                    activeConnection =
                        MqttConnectionSnapshot(
                            epoch = myEpoch,
                            client = localClient,
                            publishSemaphore =
                                kotlinx.coroutines.sync.Semaphore((effectiveMaxInflight - 2).coerceAtLeast(1)),
                        )
                    lastAckTimeoutAtMs.set(0L)
                    connected = true
                    true
                } else {
                    false
                }
            }

            if (committed) {
                if (connectEpoch.get() == myEpoch) {
                    LinkManager.notifyLinkStateChanged(id, connected = true)
                }
                val shouldNotify = hadMaxFailure
                consecutiveFailures = 0
                hadMaxFailure = false
                consecutiveAckTimeouts.set(0)
                // 异步解析并缓存对端 IP，避免无超时 DNS 查询阻塞连接线程
                resolveHostIpAsync(settings.parsedBroker) { ip ->
                    if (connectEpoch.get() == myEpoch) resolvedIp = ip
                }
                localClient.applyKeepAliveSeconds(effectiveKeepAliveSeconds)
                LogManager.logInfo("MQTT", "Connected successfully for $id (keepAlive=${effectiveKeepAliveSeconds}s)")
                connectedAt = System.currentTimeMillis()
                lastOutboundActivity = connectedAt
                ForwardService.refreshLinkWakeup()
                ForwardService.triggerTick()
                if (shouldNotify) recoveredCallback?.invoke()
                if (topics.isNotEmpty()) {
                    LogManager.logDebug("MQTT", "Re-subscribing to ${topics.size} topics for $id")
                    topics.forEach { (topic, qos) ->
                        if (connectEpoch.get() != myEpoch || !connected) return@forEach
                        runCatching { localClient.subscribe(topic, qos) }
                            .onFailure { err ->
                                LogManager.logWarn("MQTT", "Re-subscribe failed for $id on $topic: ${err.message}")
                            }
                    }
                }
                return true
            } else {
                if (connectEpoch.get() != myEpoch) {
                    closeMqttClientQuietly(id, localClient)
                    return false
                }
                recordConnectFailure(myEpoch, "Connection failed for $id", result?.exception?.message)
                return false
            }
        } catch (e: Exception) {
            // 若已被并发 disconnect()/新 connect() 抢占，绝不累加失败计数或误杀新客户端
            if (connectEpoch.get() != myEpoch) {
                createdClient?.let { closeMqttClientQuietly(id, it) }
                return false
            }
            recordConnectFailure(myEpoch, "Connection error for $id", formatMqttExceptionDetail(e), isError = true)
            errorListener?.invoke(e)
            return false
        } finally {
            connectingEpoch.compareAndSet(myEpoch, 0L)
        }
    }

    private fun handleConnectionLost(cause: Throwable?) {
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
        // 触发立即重连，避免等待下一个周期 tick（最多 30s）
        ForwardService.triggerTick()
    }

    private fun recordConnectFailure(myEpoch: Long, prefix: String, detail: String?, isError: Boolean = false) {
        consecutiveFailures++
        if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) hadMaxFailure = true
        val msg = "$prefix ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): $detail"
        if (isError) LogManager.logError("MQTT", msg) else LogManager.logWarn("MQTT", msg)
        if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
            maxFailureCallback?.invoke()
        }
        cleanupClient(expectedEpoch = myEpoch)
    }

    @WorkerThread
    override fun disconnect() {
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

    private fun cleanupClient(expectedEpoch: Long?) {
        var wasConnected = false
        val toClose = synchronized(clientLock) {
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

    /**
     * 采集心跳状态数据（非阻塞，仅读取 volatile 字段）。
     * 由 LinkManager 在 tick 中调用，将结果缓冲到下次 tick 再写入日志。
     */
    fun collectHeartbeatStatus(): String? {
        if (!connected) return null
        val now = System.currentTimeMillis()
        val uptimeSec = (now - connectedAt) / 1000
        val idleSec = (now - lastOutboundActivity) / 1000
        return "Heartbeat[$id]: uptime=${uptimeSec}s, idle=${idleSec}s, keepAlive=${effectiveKeepAliveSeconds}s, pingExpected=${idleSec >= effectiveKeepAliveSeconds}"
    }

    fun onTick(): Boolean {
        if (!connected) return false
        val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
        return try {
            mqttClient.onTick()
        } catch (e: Exception) {
            LogManager.logWarn("MQTT", "KeepAlive tick failed for $id: ${e.message}")
            false
        }
    }

    internal fun coalesceKeepAliveIfWithinWindow(): Boolean {
        if (!connected) return false
        val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
        return try {
            mqttClient.sendCoalescedPingIfWithinWindow().also { sent ->
                if (sent) LogManager.logDebug("MQTT", "Coalesced keepAlive ping for $id (keepAlive=${effectiveKeepAliveSeconds}s)")
            }
        } catch (e: Exception) {
            LogManager.logWarn("MQTT", "Coalesced keepAlive ping failed for $id: ${e.message}")
            false
        }
    }

    fun getDelayUntilNextKeepAliveCheck(): Long? =
        if (!connected) null else (client as? TickDrivenMqttAsyncClient)?.getDelayUntilNextCheck()

    fun hasPendingPing(): Boolean =
        connected && (client as? TickDrivenMqttAsyncClient)?.hasPendingPing() == true

    fun triggerImmediateKeepAliveProbe(reason: String): Boolean {
        if (!connected) return false
        val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
        return try {
            val sent = mqttClient.triggerImmediateProbe()
            if (sent) {
                LogManager.logInfo("MQTT", "Triggered immediate keepAlive probe for $id: $reason")
                ForwardService.refreshLinkWakeup()
            } else {
                LogManager.logDebug("MQTT", "Skipped immediate keepAlive probe for $id ($reason): ping already in flight or client not ready")
            }
            sent
        } catch (e: Exception) {
            LogManager.logWarn("MQTT", "Immediate keepAlive probe failed for $id: ${e.message}")
            false
        }
    }

    override fun isConnected(): Boolean = connected
    override fun isConnecting(): Boolean = connectingEpoch.get() != 0L && !connected

    /**
     * Reset failure count and backoff timer so the next health check cycle can retry immediately.
     */
    override fun resetFailureCount() {
        synchronized(clientLock) {
            consecutiveFailures = 0
            lastConnectAttempt = 0L
        }
    }

    override fun shouldAutoReconnect(): Boolean = autoReconnect

    override fun send(data: ByteArray): Boolean {
        if (!connected) {
            LogManager.logWarn("MQTT", "Cannot send for $id: not connected")
            return false
        }
        return false // Need topic to send - use sendToTopic
    }

    /**
     * 挂起发送并等待 QoS>=1 的 broker ACK，失败或超时返回 false 以便上层重试/入失败队列。
     */
    suspend fun sendToTopicAwait(
        topic: String,
        data: ByteArray,
        qos: Int = 1,
        retain: Boolean = false,
        timeoutMs: Long = 10_000L,
    ): Boolean = sendToTopicAwaitInternal(topic, data, qos, retain, timeoutMs)

    fun sendToTopic(topic: String, data: ByteArray, qos: Int = 1, retain: Boolean = false): Boolean =
        sendToTopicInternal(topic, data, qos, retain)

    fun subscribe(topic: String, qos: Int = 1): Boolean = subscribeInternal(topic, qos)

    override fun send(text: String): Boolean = send(text.toByteArray())

    override fun setOnMessageListener(listener: (ByteArray) -> Unit) {
        mqttMessageListeners[DEFAULT_LISTENER_KEY] = { _, msg -> listener(msg.payload) }
    }

    override fun addOnMessageListener(key: String, listener: (ByteArray) -> Unit) {
        mqttMessageListeners[key] = { _, msg -> listener(msg.payload) }
    }

    override fun removeOnMessageListener(key: String) {
        mqttMessageListeners.remove(key)
    }

    fun setOnMqttMessageListener(listener: (String, MqttMessage) -> Unit) {
        mqttMessageListeners[DEFAULT_LISTENER_KEY] = listener
    }

    fun addOnMqttMessageListener(key: String, listener: (String, MqttMessage) -> Unit) {
        mqttMessageListeners[key] = listener
    }

    fun removeOnMqttMessageListener(key: String) {
        mqttMessageListeners.remove(key)
    }

    internal fun dispatchMqttMessage(topic: String, message: MqttMessage) {
        mqttMessageListeners.forEach { (key, listener) ->
            try {
                listener(topic, message)
            } catch (e: Exception) {
                LogManager.logWarn("MQTT", "Message listener [$key] failed for $id on $topic: ${e.message}")
            }
        }
    }

    override fun setOnErrorListener(listener: (Exception) -> Unit) {
        errorListener = listener
    }

    override fun getConnectionDetails(): Map<String, String> =
        buildMqttConnectionDetails(config.dsn, resolvedIp)

    override fun getTlsInfo(): TlsConnectionInfo? = buildMqttTlsInfo(peerCertificates)
}


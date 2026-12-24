package info.loveyu.mfca.link

import android.content.Context
import androidx.annotation.WorkerThread
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.InetAddress
import java.net.URI
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * MQTT 连接实现
 */
class MqttLink(override val config: LinkConfig, private val context: Context) : Link {

    override val id: String = config.id

    private val clientLock = Any()
    private val connectingEpoch = AtomicLong(0L)
    private val connectEpoch = AtomicLong(0L)

    @Volatile private var client: MqttAsyncClient? = null
    @Volatile private var connected = false
    @Volatile private var messageListener: ((String, MqttMessage) -> Unit)? = null
    @Volatile private var errorListener: ((Exception) -> Unit)? = null

    private val topics = java.util.concurrent.ConcurrentHashMap<String, Int>() // topic -> qos

    @Volatile private var consecutiveFailures = 0
    @Volatile private var hadMaxFailure = false
    private var lastConnectAttempt = 0L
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
    @Volatile private var lastOutboundActivity = 0L

    init {
        // Validate DSN protocol is mqtt or mqtts
        val type = LinkType.fromDsn(config.dsn)
        if (type != LinkType.mqtt) {
            throw IllegalArgumentException("MqttLink requires mqtt:// or mqtts:// DSN")
        }
    }

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 5
        private const val DEFAULT_RETRY_INTERVAL_MS = 10_000L // 10 seconds
        private const val DEFAULT_KEEP_ALIVE_SECONDS = 60
        private const val MIN_KEEP_ALIVE_SECONDS = 10
        private const val MAX_KEEP_ALIVE_SECONDS = 600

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

            // Backoff: exponential backoff based on consecutive failures
            val now = System.currentTimeMillis()
            val currentInterval = minOf(
                retryIntervalMs * (1L shl minOf(consecutiveFailures, 10)),
                maxReconnectDelay * 1000
            )
            if (now - lastConnectAttempt < currentInterval) {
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

            // Parse DSN first to extract params
            val (rawBroker, params) = parseMqttBrokerUrl(broker)

            effectiveKeepAliveSeconds = resolveKeepAliveSeconds(params["keepAliveInterval"])

            // Resolve retry interval: DSN param > config.reconnect > default
            retryIntervalMs = params["reconnectInterval"]?.toLongOrNull()?.let { it * 1000 }
                ?: (config.reconnect?.interval?.millis ?: DEFAULT_RETRY_INTERVAL_MS)

            // Resolve auto-reconnect: DSN param > config.reconnect.enabled > default true
            autoReconnect = params["automaticReconnect"]?.toBoolean()
                ?: (config.reconnect?.enabled ?: true)

            // Resolve max reconnect delay: DSN param > config.reconnect.maxInterval > default 60s
            maxReconnectDelay = params["reconnectMaxInterval"]?.toLongOrNull()
                ?: (config.reconnect?.maxInterval?.millis?.let { it / 1000 } ?: 60L)

            // Resolve clientId: query param > config.clientId > device ID
            val resolvedClientId = params["clientId"]
                ?: config.clientId
                ?: buildMqttDeviceId()

            // Paho MQTT requires tcp:// (non-TLS) or ssl:// (TLS), not mqtt:// / mqtts://
            val parsedBroker = toPahoBrokerUri(rawBroker)

            LogManager.logDebug("MQTT", "Connecting to $parsedBroker as $resolvedClientId for $id")

            val persistence = MemoryPersistence()
            val timer = ElapsedRealtimeHighResolutionTimer()
            val tickPingSender = TickDrivenMqttPingSender(timer::currentTimeMillis)
            val localClient =
                TickDrivenMqttAsyncClient(
                    parsedBroker,
                    resolvedClientId,
                    persistence,
                    tickPingSender,
                    timer,
                )
            createdClient = localClient

            val options =
                buildMqttConnectOptions(
                    context = context,
                    rawBroker = rawBroker,
                    params = params,
                    tlsConfig = config.tls,
                    keepAliveSeconds = effectiveKeepAliveSeconds,
                    onPeerCertificates = { certs -> peerCertificates = certs },
                )

            localClient.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) {
                    if (connectEpoch.get() != myEpoch) return
                    val uptime = if (connectedAt > 0) (System.currentTimeMillis() - connectedAt) / 1000 else -1
                    connected = false
                    LinkManager.notifyLinkStateChanged(id, connected = false)
                    LogManager.logWarn("MQTT", "Connection lost for $id after ${uptime}s (keepAlive=${effectiveKeepAliveSeconds}s): ${cause?.javaClass?.simpleName}: ${cause?.message}")
                    if (cause != null) {
                        val trace = cause.stackTraceToString().lines().take(5).joinToString(" | ")
                        LogManager.logDebug("MQTT", "Connection lost trace for $id: $trace")
                    }
                    cause?.let { errorListener?.invoke(it as? Exception ?: Exception(it.message)) }
                    // 触发立即重连，避免等待下一个周期 tick（最多 30s）
                    ForwardService.triggerTick()
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    if (connectEpoch.get() != myEpoch) return
                    topic?.let { t ->
                        message?.let { msg ->
                            messageListener?.invoke(t, msg)
                            LogManager.logDebug("MQTT", "Message received on $t for $id: ${msg.payload.size} bytes")
                        }
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {
                    LogManager.logDebug("MQTT", "Delivery complete for $id")
                }
            })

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
                closeClientQuietly(localClient)
                return false
            }

            val result = localClient.connect(options)
            val connectTimeoutMs = options.connectionTimeout.coerceAtLeast(1) * 1000L
            result?.waitForCompletion(connectTimeoutMs)

            // 握手等待期间可能已被 disconnect() 抢占，此时绝不能把状态置回 connected
            if (connectEpoch.get() != myEpoch) {
                closeClientQuietly(localClient)
                return false
            }

            // 在锁内二次核对代次与客户端归属，防止 disconnect() 抢占后出现 connected=true 且 client=null 的假在线态
            val committed = synchronized(clientLock) {
                if (connectEpoch.get() == myEpoch && client === localClient && localClient.isConnected) {
                    connected = true
                    true
                } else {
                    false
                }
            }

            if (committed) {
                LinkManager.notifyLinkStateChanged(id, connected = true)
                val shouldNotify = hadMaxFailure && consecutiveFailures > 0
                consecutiveFailures = 0
                hadMaxFailure = false
                // Cache resolved IP
                try {
                    val uri = URI(parsedBroker)
                    uri.host?.let { h ->
                        resolvedIp = InetAddress.getByName(h).hostAddress
                    }
                } catch (_: Exception) {}
                localClient.applyKeepAliveSeconds(effectiveKeepAliveSeconds)
                LogManager.logInfo("MQTT", "Connected successfully for $id (keepAlive=${effectiveKeepAliveSeconds}s)")
                connectedAt = System.currentTimeMillis()
                lastOutboundActivity = connectedAt
                ForwardService.triggerTick()

                if (shouldNotify) {
                    recoveredCallback?.invoke()
                }

                // Re-subscribe to topics
                if (topics.isNotEmpty()) {
                    LogManager.logDebug("MQTT", "Re-subscribing to ${topics.size} topics for $id")
                    topics.forEach { (topic, qos) ->
                        localClient.subscribe(topic, qos)
                    }
                }
                return true
            } else {
                if (connectEpoch.get() != myEpoch) {
                    closeClientQuietly(localClient)
                    return false
                }
                consecutiveFailures++
                if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) hadMaxFailure = true
                LogManager.logWarn("MQTT", "Connection failed for $id ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): ${result?.exception?.message}")
                if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
                    maxFailureCallback?.invoke()
                }
                cleanupClient(expectedEpoch = myEpoch)
                return false
            }
        } catch (e: Exception) {
            // 若已被并发 disconnect()/新 connect() 抢占，绝不累加失败计数或误杀新客户端
            if (connectEpoch.get() != myEpoch) {
                createdClient?.let { closeClientQuietly(it) }
                return false
            }
            consecutiveFailures++
            if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) hadMaxFailure = true
            val detail = formatMqttExceptionDetail(e)
            LogManager.logError("MQTT", "Connection error for $id ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): $detail")
            if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
                maxFailureCallback?.invoke()
            }
            errorListener?.invoke(e)
            cleanupClient(expectedEpoch = myEpoch)
            return false
        } finally {
            connectingEpoch.compareAndSet(myEpoch, 0L)
        }
    }

    @WorkerThread
    override fun disconnect() {
        connectEpoch.incrementAndGet()
        consecutiveFailures = 0
        cleanupClient(expectedEpoch = null)
        LinkManager.notifyLinkStateChanged(id, connected = false)
        LogManager.logDebug("MQTT", "Disconnected: $id")
    }

    private fun cleanupClient(expectedEpoch: Long?) {
        val toClose = synchronized(clientLock) {
            if (expectedEpoch != null && connectEpoch.get() != expectedEpoch) {
                return
            }
            val current = client
            client = null
            connected = false
            current
        }
        if (toClose != null) {
            closeClientQuietly(toClose)
        }
    }

    private fun closeClientQuietly(target: MqttAsyncClient) {
        try {
            target.disconnectForcibly(0, 1000)
        } catch (e: Exception) {
            LogManager.logDebug("MQTT", "Error during disconnect cleanup for $id: ${e.message}")
        }
        try {
            target.close(true)
        } catch (e: Exception) {
            LogManager.logDebug("MQTT", "Error closing client for $id: ${e.message}")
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

    fun onTick(): Long? {
        if (!connected) return null
        val mqttClient = client as? TickDrivenMqttAsyncClient ?: return null
        return try {
            mqttClient.onTick()
            mqttClient.getDelayUntilNextCheck()
        } catch (e: Exception) {
            LogManager.logWarn("MQTT", "KeepAlive tick failed for $id: ${e.message}")
            null
        }
    }

    fun triggerImmediateKeepAliveProbe(reason: String): Boolean {
        if (!connected) return false
        val mqttClient = client as? TickDrivenMqttAsyncClient ?: return false
        return try {
            mqttClient.triggerImmediateProbe()
            LogManager.logInfo("MQTT", "Triggered immediate keepAlive probe for $id: $reason")
            true
        } catch (e: Exception) {
            LogManager.logWarn("MQTT", "Immediate keepAlive probe failed for $id: ${e.message}")
            false
        }
    }

    override fun isConnected(): Boolean = connected
    override fun isConnecting(): Boolean = connectingEpoch.get() != 0L && !connected

    /**
     * Reset failure count so the next health check cycle can retry.
     */
    override fun resetFailureCount() {
        consecutiveFailures = 0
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
    ): Boolean {
        val currentClient = client
        if (!connected || currentClient == null) {
            LogManager.logWarn("MQTT", "Cannot send to topic for $id: not connected")
            return false
        }
        return try {
            val message = MqttMessage(data).apply {
                this.qos = qos
                isRetained = retain
            }
            lastOutboundActivity = System.currentTimeMillis()
            val (ok, err) = publishMqttMessageAwait(currentClient, topic, message, timeoutMs)
            if (!ok) {
                LogManager.logWarn("MQTT", "Publish ACK failed for $id on $topic: ${err?.message}")
                if (err is Exception) errorListener?.invoke(err)
            } else {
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

    fun sendToTopic(topic: String, data: ByteArray, qos: Int = 1, retain: Boolean = false): Boolean {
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

    fun subscribe(topic: String, qos: Int = 1): Boolean {
        if (!connected || client == null) {
            topics[topic] = qos
            LogManager.logDebug("MQTT", "Deferred subscribe to $topic for $id (not connected)")
            return false
        }

        return try {
            client?.subscribe(topic, qos)
            topics[topic] = qos
            lastOutboundActivity = System.currentTimeMillis()
            LogManager.logDebug("MQTT", "Subscribed to $topic for $id (QoS $qos)")
            true
        } catch (e: Exception) {
            LogManager.logError("MQTT", "Subscribe error for $id: ${e.message}")
            errorListener?.invoke(e)
            false
        }
    }

    override fun send(text: String): Boolean = send(text.toByteArray())

    override fun setOnMessageListener(listener: (ByteArray) -> Unit) {
        messageListener = { _, msg -> listener(msg.payload) }
    }

    fun setOnMqttMessageListener(listener: (String, MqttMessage) -> Unit) {
        messageListener = listener
    }

    override fun setOnErrorListener(listener: (Exception) -> Unit) {
        errorListener = listener
    }

    override fun getConnectionDetails(): Map<String, String> =
        buildMqttConnectionDetails(config.dsn, resolvedIp)

    override fun getTlsInfo(): TlsConnectionInfo? = buildMqttTlsInfo(peerCertificates)
}


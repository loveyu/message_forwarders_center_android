package info.loveyu.mfca.link

import android.content.Context
import android.os.Build
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.TlsConfig
import info.loveyu.mfca.util.CertResolver
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 将 `mqtt://` / `mqtts://` DSN 协议头转换为 Paho 要求的 `tcp://` / `ssl://`。
 */
internal fun toPahoBrokerUri(rawBroker: String): String {
    return when {
        rawBroker.startsWith("mqtts://") -> rawBroker.replaceFirst("mqtts://", "ssl://")
        rawBroker.startsWith("mqtt://") -> rawBroker.replaceFirst("mqtt://", "tcp://")
        else -> rawBroker
    }
}

/**
 * 解析 Broker DSN，提取基础地址、查询参数与 userinfo 凭据。
 *
 * 示例：`mqtt://admin:123456@10.4.125.53:1883?connectTimeout=3`
 */
internal fun parseMqttBrokerUrl(broker: String): Pair<String, Map<String, String>> {
    val params = mutableMapOf<String, String>()

    val queryStart = broker.indexOf('?')
    val urlWithoutQuery = if (queryStart == -1) broker else broker.substring(0, queryStart)

    if (queryStart != -1) {
        val queryString = broker.substring(queryStart + 1)
        queryString.split('&').forEach { param ->
            val kv = param.split('=', limit = 2)
            if (kv.size == 2) {
                val key = URLDecoder.decode(kv[0].replace("+", "%2B"), "UTF-8")
                val value = URLDecoder.decode(kv[1].replace("+", "%2B"), "UTF-8")
                params[key] = value
            }
        }
    }

    val schemeEnd = urlWithoutQuery.indexOf("://")
    if (schemeEnd != -1) {
        val scheme = urlWithoutQuery.substring(0, schemeEnd + 3)
        val rest = urlWithoutQuery.substring(schemeEnd + 3)

        val atIndex = rest.lastIndexOf('@')
        if (atIndex != -1) {
            val userInfo = rest.substring(0, atIndex)
            val hostPort = rest.substring(atIndex + 1)

            val colonIndex = userInfo.indexOf(':')
            if (colonIndex != -1) {
                if (!params.containsKey("username")) {
                    params["username"] = URLDecoder.decode(userInfo.substring(0, colonIndex).replace("+", "%2B"), "UTF-8")
                }
                if (!params.containsKey("password")) {
                    params["password"] = URLDecoder.decode(userInfo.substring(colonIndex + 1).replace("+", "%2B"), "UTF-8")
                }
            }

            return Pair(scheme + hostPort, params)
        }
    }

    return Pair(urlWithoutQuery, params)
}

/** 从 MQTT DSN 与解析后的 IP 组装展示用连接信息。 */
internal fun buildMqttConnectionDetails(dsn: String?, resolvedIp: String?): Map<String, String> {
    val details = mutableMapOf<String, String>()
    val broker = dsn ?: return details
    details["protocol"] = if (broker.startsWith("mqtts://")) "MQTTS" else "MQTT"
    try {
        val (cleanBroker, _) = parseMqttBrokerUrl(broker)
        val uri = URI(toPahoBrokerUri(cleanBroker))
        uri.host?.let { h ->
            details["host"] = h
            if (uri.port != -1) details["port"] = uri.port.toString()
            resolvedIp?.let { if (it != h) details["resolved_ip"] = it }
        }
    } catch (_: Exception) {}
    return details
}

/** 将对端 X509 证书链转换为 [TlsConnectionInfo]。 */
internal fun buildMqttTlsInfo(peerCertificates: List<X509Certificate>?): TlsConnectionInfo? {
    val certs = peerCertificates ?: return null
    val certInfos =
        certs.map { cert ->
            CertInfo(
                subject = cert.subjectX500Principal.name,
                issuer = cert.issuerX500Principal.name,
                validFrom = cert.notBefore.toString(),
                validTo = cert.notAfter.toString(),
                serialNumber = cert.serialNumber.toString(16),
                fingerprintSha256 =
                    cert.encoded?.let {
                        val md = MessageDigest.getInstance("SHA-256")
                        md.digest(it).joinToString(":") { "%02x".format(it) }
                    },
            )
        }
    return TlsConnectionInfo(
        protocol = "TLS",
        peerCertificates = certInfos,
    )
}

/** 基于设备 Build 属性生成默认 MQTT ClientId。 */
internal fun buildMqttDeviceId(): String {
    return "mfca_${Build.BOARD}_${Build.BRAND}_${Build.DEVICE}_${Build.MODEL}_${Build.PRODUCT}"
        .hashCode()
        .toString(16)
}

internal const val DEFAULT_MQTT_MAX_INFLIGHT = 64
internal const val MIN_MQTT_MAX_INFLIGHT = 16
internal const val MAX_MQTT_MAX_INFLIGHT = 1024
internal const val DEFAULT_MQTT_MAX_PACKET_BYTES = 1024 * 1024
internal const val MIN_MQTT_MAX_PACKET_BYTES = 4 * 1024
internal const val MAX_MQTT_MAX_PACKET_BYTES = 64 * 1024 * 1024

internal fun resolveMqttMaxInflight(rawValue: String?): Int =
    rawValue?.toIntOrNull()?.coerceIn(MIN_MQTT_MAX_INFLIGHT, MAX_MQTT_MAX_INFLIGHT)
        ?: DEFAULT_MQTT_MAX_INFLIGHT

internal fun resolveMqttMaxPacketBytes(rawValue: String?): Int =
    rawValue?.toIntOrNull()?.coerceIn(MIN_MQTT_MAX_PACKET_BYTES, MAX_MQTT_MAX_PACKET_BYTES)
        ?: DEFAULT_MQTT_MAX_PACKET_BYTES

/** 构建 Paho [MqttConnectOptions]（含凭据、keepAlive、maxInflight、超时与 TLS 配置）。 */
internal fun buildMqttConnectOptions(
    context: Context,
    rawBroker: String,
    params: Map<String, String>,
    tlsConfig: TlsConfig?,
    keepAliveSeconds: Int,
    maxInflight: Int = DEFAULT_MQTT_MAX_INFLIGHT,
    onPeerCertificates: (List<X509Certificate>) -> Unit,
): MqttConnectOptions =
    MqttConnectOptions().apply {
        isCleanSession = params["cleanSession"]?.toBoolean() ?: true
        isAutomaticReconnect = false
        connectionTimeout = params["connectTimeout"]?.toIntOrNull() ?: 10
        keepAliveInterval = keepAliveSeconds
        this.maxInflight = maxInflight.coerceIn(MIN_MQTT_MAX_INFLIGHT, MAX_MQTT_MAX_INFLIGHT)
        params["username"]?.let { userName = it }
        params["password"]?.let { password = it.toCharArray() }
        val isMqtts = rawBroker.startsWith("mqtts://")
        if (isMqtts || tlsConfig != null) {
            val isInsecure = params["insecure"]?.toBoolean() ?: (tlsConfig?.insecure ?: false)
            CertResolver.createSslConfig(tlsConfig, context, "MQTT", isInsecure, onPeerCertificates)?.let {
                socketFactory = it.socketFactory
            }
        }
    }

/** 格式化连接异常详情（区分 Paho [MqttException] 与普通异常）。 */
internal fun formatMqttExceptionDetail(e: Throwable?): String =
    when (e) {
        null -> "unknown"
        is org.eclipse.paho.client.mqttv3.MqttException -> {
            val causeInfo = e.cause?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "none"
            "reasonCode=${e.reasonCode}, message=${e.message}, cause=$causeInfo"
        }
        else -> "${e::class.java.simpleName}: ${e.message}"
    }

/**
 * 以挂起方式发布 MQTT 消息并等待 QoS>=1 的 broker ACK（QoS 0 发出即返回成功）。
 *
 * [onSlotReleased] 严格绑定 Paho 实际完成回调（`onSuccess`/`onFailure`）或同步入队异常，
 * 避免 `withTimeoutOrNull` 超时返回时过早释放并发背压槽位导致与 Paho 内部 `actualInFlight` 漂移。
 */
internal suspend fun publishMqttMessageAwait(
    client: MqttAsyncClient,
    topic: String,
    message: MqttMessage,
    timeoutMs: Long,
    onSlotReleased: () -> Unit = {},
): Pair<Boolean, Throwable?> {
    if (message.qos <= 0) {
        try {
            client.publish(
                topic,
                message,
                null,
                object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) = onSlotReleased()

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) = onSlotReleased()
                },
            )
            return true to null
        } catch (t: Throwable) {
            onSlotReleased()
            throw t
        }
    }
    val deferred = CompletableDeferred<Pair<Boolean, Throwable?>>()
    try {
        client.publish(
            topic,
            message,
            null,
            object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    onSlotReleased()
                    deferred.complete(true to null)
                }

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    onSlotReleased()
                    deferred.complete(false to exception)
                }
            },
        )
    } catch (t: Throwable) {
        onSlotReleased()
        throw t
    }
    return withTimeoutOrNull(timeoutMs) { deferred.await() }
        ?: (false to java.util.concurrent.TimeoutException("MQTT publish ACK timeout after ${timeoutMs}ms"))
}

private val mqttAsyncThreadIdx = AtomicInteger(0)
private val mqttAsyncExecutor =
    ThreadPoolExecutor(
        2,
        2,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { runnable ->
        Thread(runnable, "mqtt-async-${mqttAsyncThreadIdx.incrementAndGet()}").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

/** 在受限后台线程执行 MQTT 非阻塞收尾任务（如 DNS 解析与连续 ACK 超时后的强制断连）。 */
internal fun runMqttAsync(task: () -> Unit) {
    try {
        mqttAsyncExecutor.execute {
            try {
                task()
            } catch (_: Exception) {}
        }
    } catch (_: Exception) {}
}

/** 异步解析 broker 主机 IP，避免建连成功后在调度/连接线程触发无超时 DNS 阻塞。 */
internal fun resolveHostIpAsync(brokerUri: String, onResolved: (String) -> Unit) {
    val host =
        try {
            URI(brokerUri).host
        } catch (_: Exception) {
            null
        } ?: return
    runMqttAsync {
        val ip = InetAddress.getByName(host).hostAddress
        if (!ip.isNullOrBlank()) {
            onResolved(ip)
        }
    }
}

/**
 * 标准 MQTT 3.1.1 主题过滤器匹配（支持单层 `+`、多层 `#` 及 `$` 系统主题隔离）。
 */
internal fun mqttTopicMatches(filter: String, topic: String): Boolean {
    if (filter.isEmpty() || topic.isEmpty()) return false
    val filterLevels = filter.split('/')
    val topicLevels = topic.split('/')
    if (topic.startsWith("$") && (filterLevels[0] == "#" || filterLevels[0] == "+")) {
        return false
    }
    for (i in filterLevels.indices) {
        val fl = filterLevels[i]
        if (fl == "#") {
            return i == filterLevels.lastIndex
        }
        if (i >= topicLevels.size) return false
        if (fl != "+" && fl != topicLevels[i]) return false
    }
    return topicLevels.size == filterLevels.size
}

/** 解析后的 MQTT 运行参数快照（DSN 参数优先于 config 默认值）。 */
internal data class MqttResolvedSettings(
    val rawBroker: String,
    val parsedBroker: String,
    val params: Map<String, String>,
    val clientId: String,
    val keepAliveSeconds: Int,
    val maxInflight: Int,
    val maxPacketBytes: Int,
    val retryIntervalMs: Long,
    val autoReconnect: Boolean,
    val maxReconnectDelay: Long,
)

internal fun resolveMqttRuntimeSettings(
    broker: String,
    config: LinkConfig,
    defaultRetryIntervalMs: Long,
): MqttResolvedSettings {
    val (rawBroker, params) = parseMqttBrokerUrl(broker)
    return MqttResolvedSettings(
        rawBroker = rawBroker,
        parsedBroker = toPahoBrokerUri(rawBroker),
        params = params,
        clientId = params["clientId"] ?: config.clientId ?: buildMqttDeviceId(),
        keepAliveSeconds = MqttLink.resolveKeepAliveSeconds(params["keepAliveInterval"]),
        maxInflight = resolveMqttMaxInflight(params["maxInflight"]),
        maxPacketBytes = resolveMqttMaxPacketBytes(params["maxPacketBytes"]),
        retryIntervalMs =
            params["reconnectInterval"]?.toLongOrNull()?.let { it * 1000 }
                ?: (config.reconnect?.interval?.millis ?: defaultRetryIntervalMs),
        autoReconnect =
            params["automaticReconnect"]?.toBoolean()
                ?: (config.reconnect?.enabled ?: true),
        maxReconnectDelay =
            params["reconnectMaxInterval"]?.toLongOrNull()
                ?: (config.reconnect?.maxInterval?.millis?.let { it / 1000 } ?: 60L),
    )
}

internal fun closeMqttClientQuietly(id: String, target: MqttAsyncClient) {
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

internal fun createMqttCallback(
    id: String,
    isCurrentEpoch: () -> Boolean,
    onConnectionLost: (Throwable?) -> Unit,
    onMessageArrived: (String, MqttMessage) -> Unit,
): MqttCallback =
    object : MqttCallback {
        override fun connectionLost(cause: Throwable?) {
            if (!isCurrentEpoch()) return
            onConnectionLost(cause)
        }

        override fun messageArrived(topic: String?, message: MqttMessage?) {
            if (!isCurrentEpoch()) return
            if (topic != null && message != null) {
                onMessageArrived(topic, message)
                LogManager.logDebug("MQTT", "Message received on $topic for $id: ${message.payload.size} bytes")
            }
        }

        override fun deliveryComplete(token: IMqttDeliveryToken?) {
            LogManager.logDebug("MQTT", "Delivery complete for $id")
        }
    }

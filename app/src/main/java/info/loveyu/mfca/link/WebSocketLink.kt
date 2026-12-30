package info.loveyu.mfca.link

import android.content.Context
import androidx.annotation.WorkerThread
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import java.net.URLEncoder
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.utf8Size

/**
 * WebSocket 连接实现（由 LinkManager 驱动重连，支持 Gotify `/stream` 协议）。
 *
 * 注：OkHttp `RealWebSocket` 内置 `pingInterval` 基于 `System.nanoTime()` 且不暴露手动 `sendPing()` API，
 * 因此不向 AlarmManager 登记 30s 周期精确闹钟，避免 Doze 期间无效空唤醒耗电。
 */
class WebSocketLink(override val config: LinkConfig) : Link {

    private var context: Context? = null

    override val id: String = config.id

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var connecting = false
    private val messageListeners = ConcurrentHashMap<String, (ByteArray) -> Unit>()
    @Volatile private var errorListener: ((Exception) -> Unit)? = null
    override var maxFailureCallback: (() -> Unit)? = null
    override var recoveredCallback: (() -> Unit)? = null
    @Volatile private var lastHandshake: Handshake? = null
    @Volatile private var resolvedIp: String? = null
    private val connectionLock = Any()
    private val sendLock = Any()
    private val connectEpoch = AtomicLong(0L)

    private val cleanUrl: String
    private val params: Map<String, String>
    private val isGotifyProtocol: Boolean
    private val autoReconnect: Boolean
    private val retryIntervalMs: Long
    private val maxReconnectDelay: Long

    // Reconnection state (MQTT-consistent model)
    @Volatile private var consecutiveFailures = 0
    @Volatile private var hadMaxFailure = false
    @Volatile internal var lastConnectAttempt = 0L
    @Volatile private var peerCertificates: List<X509Certificate>? = null

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 5
        private const val DEFAULT_RETRY_INTERVAL_MS = 10_000L // 10 seconds
        private const val DEFAULT_LISTENER_KEY = "__default__"
        // 低于 OkHttp RealWebSocket 16 MiB 硬上限，超限前主动返回 false 防止触发 close(1001) 踢断共享连接
        internal const val MAX_SAFE_QUEUE_BYTES = 8L * 1024 * 1024
        internal const val MAX_INBOUND_MESSAGE_BYTES = 8 * 1024 * 1024

        // 共享 OkHttpClient，复用连接池和线程池
        private val sharedClient by lazy {
            OkHttpClient.Builder()
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
                .build()
        }
    }

    init {
        val type = LinkType.fromDsn(config.dsn)
        if (type != LinkType.websocket) {
            throw IllegalArgumentException("WebSocketLink requires ws:// or wss:// DSN")
        }
        val (parsedCleanUrl, parsedParams) =
            config.dsn?.let { parseWebSocketUrlParams(it) } ?: ("" to emptyMap())
        cleanUrl = parsedCleanUrl
        params = parsedParams
        isGotifyProtocol = parsedParams["protocol"] == "gotify"
        autoReconnect = parsedParams["automaticReconnect"]?.toBoolean()
            ?: (config.reconnect?.enabled ?: true)
        retryIntervalMs = parsedParams["reconnectInterval"]?.toLongOrNull()?.let { it * 1000 }
            ?: (config.reconnect?.interval?.millis ?: DEFAULT_RETRY_INTERVAL_MS)
        maxReconnectDelay = parsedParams["reconnectMaxInterval"]?.toLongOrNull()
            ?: (config.reconnect?.maxInterval?.millis?.let { it / 1000 } ?: 60L)
    }

    fun setContext(ctx: Context) {
        context = ctx.applicationContext
    }

    override fun connect(): Boolean {
        if (connected) return true
        if (connecting) return false

        val myEpoch: Long
        val prevWebSocket: WebSocket?
        synchronized(connectionLock) {
            if (connected || connecting) return connected

            // Backoff: too many consecutive failures
            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                LogManager.logWarn("WS", "Skipping connect for $id: too many failures ($consecutiveFailures), waiting for next health check")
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
            if (cleanUrl.isBlank()) return false
            lastConnectAttempt = now
            prevWebSocket = webSocket
            webSocket = null
            myEpoch = connectEpoch.incrementAndGet()
            connecting = true
        }

        // 在锁外清理旧连接并构建 OkHttpClient（避免远程 TLS 证书下载阻塞 disconnect()）
        runCatching { prevWebSocket?.close(1000, null) }

        try {
            LogManager.logDebug("WS", "Connecting to ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(cleanUrl)} for $id (gotify=$isGotifyProtocol)")

            val client = buildOkHttpClient()
            if (connectEpoch.get() != myEpoch) {
                return false
            }

            // Build URL - for Gotify, add /stream path if not present
            val baseUrl = if (isGotifyProtocol && !cleanUrl.contains("/stream")) {
                cleanUrl.trimEnd('/') + "/stream"
            } else {
                cleanUrl
            }

            // For Gotify, only forward non-credential query params plus token (exclude username/password)
            val finalUrl = if (isGotifyProtocol && params["token"] != null) {
                val queryParams = params.filterKeys { it != "protocol" && it != "username" && it != "password" }
                    .map { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
                    .joinToString("&")
                "$baseUrl?$queryParams"
            } else {
                baseUrl
            }

            val requestBuilder = Request.Builder().url(finalUrl)
            params["username"]?.let { user ->
                params["password"]?.let { pass ->
                    requestBuilder.addHeader("Authorization", okhttp3.Credentials.basic(user, pass))
                }
            }

            LogManager.logDebug("WS", "Final URL for $id: ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(finalUrl)}")

            val request = requestBuilder.build()
            val ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val shouldNotifyRecovered: Boolean
                    synchronized(connectionLock) {
                        if (connectEpoch.get() != myEpoch) {
                            runCatching { webSocket.close(1000, null) }
                            return
                        }
                        this@WebSocketLink.webSocket = webSocket
                        connected = true
                        connecting = false
                        shouldNotifyRecovered = hadMaxFailure
                        consecutiveFailures = 0
                        hadMaxFailure = false
                    }
                    lastHandshake = response.handshake
                    if (shouldNotifyRecovered) {
                        recoveredCallback?.invoke()
                    }
                    if (connectEpoch.get() == myEpoch) {
                        LinkManager.notifyLinkStateChanged(id, connected = true)
                    }
                    ForwardService.triggerTick()
                    LogManager.logInfo("WS", "Connected: $id")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (connectEpoch.get() != myEpoch) return
                    val utf8Bytes = text.utf8Size()
                    if (utf8Bytes > MAX_INBOUND_MESSAGE_BYTES) {
                        LogManager.logWarn("WS", "Dropped oversized inbound text frame for $id: ${utf8Bytes}B > ${MAX_INBOUND_MESSAGE_BYTES}B")
                        return
                    }
                    dispatchMessage(text.toByteArray())
                    LogManager.logDebug("WS", "Message received for $id: ${text.take(100)}")
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (connectEpoch.get() != myEpoch) return
                    if (bytes.size > MAX_INBOUND_MESSAGE_BYTES) {
                        LogManager.logWarn("WS", "Dropped oversized inbound binary frame for $id: ${bytes.size}B > ${MAX_INBOUND_MESSAGE_BYTES}B")
                        return
                    }
                    dispatchMessage(bytes.toByteArray())
                    LogManager.logDebug("WS", "Message received for $id: ${bytes.size} bytes")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    LogManager.logDebug("WS", "Closing for $id: $code $reason")
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(connectionLock) {
                        if (connectEpoch.get() != myEpoch) return
                        connected = false
                        connecting = false
                        if (this@WebSocketLink.webSocket === webSocket) this@WebSocketLink.webSocket = null
                    }
                    LinkManager.notifyLinkStateChanged(id, connected = false)
                    NetworkChecker.invalidateCache()
                    ForwardService.triggerTick()
                    LogManager.logDebug("WS", "Closed for $id: $code $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val conditionMismatch = isConditionMismatchAfterFailure()
                    val shouldNotify: Boolean
                    synchronized(connectionLock) {
                        if (connectEpoch.get() != myEpoch) return
                        connected = false
                        connecting = false
                        if (this@WebSocketLink.webSocket === webSocket) this@WebSocketLink.webSocket = null
                        if (!conditionMismatch) {
                            consecutiveFailures++
                            shouldNotify = consecutiveFailures == MAX_CONSECUTIVE_FAILURES
                            if (shouldNotify) hadMaxFailure = true
                        } else {
                            shouldNotify = false
                        }
                    }
                    val httpInfo = response?.let { " http=${it.code}" } ?: ""
                    val causeInfo = t.cause?.let { " (cause=${it::class.java.simpleName}: ${it.message})" } ?: ""
                    if (conditionMismatch) {
                        LogManager.logInfo(
                            "WS",
                            "Connection aborted for $id due to network change$httpInfo: ${t::class.java.simpleName}: ${t.message}$causeInfo",
                        )
                    } else {
                        LogManager.logError(
                            "WS",
                            "Error for $id ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES)$httpInfo: ${t::class.java.simpleName}: ${t.message}$causeInfo",
                        )
                    }
                    if (shouldNotify) {
                        maxFailureCallback?.invoke()
                    }
                    LinkManager.notifyLinkStateChanged(id, connected = false)
                    NetworkChecker.invalidateCache()
                    ForwardService.triggerTick()
                    if (!conditionMismatch) {
                        errorListener?.invoke(t as? Exception ?: Exception(t.message))
                    }
                }
            })

            synchronized(connectionLock) {
                if (connectEpoch.get() != myEpoch) {
                    runCatching { ws.cancel() }
                    return false
                }
                // 仅当同步回调尚未结束连接尝试时才挂载 ws，避免同步 onFailure 后覆盖回死引用
                if (connecting || connected) {
                    webSocket = ws
                }
            }
            return true
        } catch (e: Exception) {
            if (connectEpoch.get() != myEpoch) return false
            val conditionMismatch = isConditionMismatchAfterFailure()
            val shouldNotify: Boolean
            synchronized(connectionLock) {
                if (connectEpoch.get() != myEpoch) return false
                connecting = false
                if (!conditionMismatch) {
                    consecutiveFailures++
                    shouldNotify = consecutiveFailures == MAX_CONSECUTIVE_FAILURES
                    if (shouldNotify) hadMaxFailure = true
                } else {
                    shouldNotify = false
                }
            }
            if (conditionMismatch) {
                LogManager.logInfo(
                    "WS",
                    "WebSocket connect aborted for $id due to network change: ${e::class.java.simpleName}: ${e.message}",
                )
            } else {
                LogManager.logError(
                    "WS",
                    "Failed to initiate WebSocket for $id ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): ${e::class.java.simpleName}: ${e.message}",
                )
            }
            if (shouldNotify) maxFailureCallback?.invoke()
            if (!conditionMismatch) errorListener?.invoke(e)
            return false
        }
    }

    private fun isConditionMismatchAfterFailure(): Boolean {
        val ctx = context ?: return false
        if (config.whenCondition == null && config.deny == null) return false
        return runCatching {
            NetworkChecker.invalidateCache()
            !NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)
        }.getOrDefault(false)
    }

    private fun buildOkHttpClient(): OkHttpClient =
        buildWebSocketOkHttpClient(
            id = id,
            sharedClient = sharedClient,
            config = config,
            params = params,
            context = context,
            onPeerCertificates = { certs -> peerCertificates = certs },
        )

    override fun disconnect() {
        val toClose: WebSocket?
        val wasConnected: Boolean
        synchronized(connectionLock) {
            connectEpoch.incrementAndGet()
            wasConnected = connected
            connecting = false
            consecutiveFailures = 0
            toClose = webSocket
            webSocket = null
            connected = false
        }
        try {
            if (wasConnected) {
                toClose?.close(1000, "Disconnect requested")
            } else {
                toClose?.cancel()
            }
        } catch (_: Exception) {}
        LinkManager.notifyLinkStateChanged(id, connected = false)
        LogManager.logDebug("WS", "Disconnected: $id")
    }

    override fun isConnected(): Boolean = connected
    override fun isConnecting(): Boolean = connecting

    override fun shouldAutoReconnect(): Boolean = autoReconnect

    override fun resetFailureCount() {
        synchronized(connectionLock) {
            consecutiveFailures = 0
            lastConnectAttempt = 0L
        }
    }

    override fun send(data: ByteArray): Boolean {
        synchronized(sendLock) {
            val ws = webSocket
            if (!connected || ws == null) {
                LogManager.logWarn("WS", "Cannot send for $id: not connected")
                return false
            }
            val queued = ws.queueSize()
            if (queued + data.size > MAX_SAFE_QUEUE_BYTES) {
                LogManager.logWarn("WS", "Send backpressure triggered for $id: queueSize=${queued}B + ${data.size}B > ${MAX_SAFE_QUEUE_BYTES}B")
                return false
            }

            val result = ws.send(data.toByteString())
            if (!result) {
                LogManager.logWarn("WS", "Binary send failed for $id")
            }
            return result
        }
    }

    override fun send(text: String): Boolean {
        synchronized(sendLock) {
            val ws = webSocket
            if (!connected || ws == null) {
                LogManager.logWarn("WS", "Cannot send for $id: not connected")
                return false
            }
            val payloadBytes = text.utf8Size()
            val queued = ws.queueSize()
            if (queued + payloadBytes > MAX_SAFE_QUEUE_BYTES) {
                LogManager.logWarn("WS", "Send backpressure triggered for $id: queueSize=${queued}B + ${payloadBytes}B > ${MAX_SAFE_QUEUE_BYTES}B")
                return false
            }

            val result = ws.send(text)
            if (!result) {
                LogManager.logWarn("WS", "Text send failed for $id")
            }
            return result
        }
    }

    override fun setOnMessageListener(listener: (ByteArray) -> Unit) {
        messageListeners[DEFAULT_LISTENER_KEY] = listener
    }

    override fun addOnMessageListener(key: String, listener: (ByteArray) -> Unit) {
        messageListeners[key] = listener
    }

    override fun removeOnMessageListener(key: String) {
        messageListeners.remove(key)
    }

    private fun dispatchMessage(data: ByteArray) {
        messageListeners.forEach { (key, listener) ->
            try {
                listener(data.copyOf())
            } catch (e: Exception) {
                LogManager.logWarn("WS", "Message listener [$key] failed for $id: ${e.message}")
            }
        }
    }

    override fun setOnErrorListener(listener: (Exception) -> Unit) {
        errorListener = listener
    }

    @WorkerThread
    override fun getConnectionDetails(): Map<String, String> =
        buildWebSocketConnectionDetails(config.dsn, resolvedIp) { resolvedIp = it }

    override fun getTlsInfo(): TlsConnectionInfo? =
        buildWebSocketTlsInfo(peerCertificates, lastHandshake)
}

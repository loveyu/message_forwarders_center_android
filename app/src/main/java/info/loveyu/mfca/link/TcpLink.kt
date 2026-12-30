package info.loveyu.mfca.link

import android.content.Context
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.link.tcp.TcpFrameProtocol
import info.loveyu.mfca.link.tcp.TcpProtocolFactory
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.CertResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.EOFException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * TCP 连接实现 — 帧协议委托给 [TcpFrameProtocol]。
 *
 * DSN 格式 (必填): tcp://host:port[?param1=value1&...]
 * URL 参数支持：
 *   connectTimeout (秒, 默认10) — 连接超时
 *   readTimeout    (秒, 默认30) — 单次读取超时, 超时断开
 *   writeTimeout   (秒, 默认10) — 单次写入超时, 超时断开
 *   keepAlive (true/false), noDelay (true/false)
 *   automaticReconnect (bool, 默认true)
 *   reconnectInterval (秒, 默认10)
 *   reconnectMaxInterval (秒, 默认60, 预留)
 *   protocol (lb/tlv/split, 默认 lb)
 *   maxLength (字节, 默认1048576即1MB, 单条消息最大长度)
 *   split (仅 split 协议, 分隔符, 支持 \n \r \t \0 \\ 转义)
 *
 * 帧协议:
 *   lb   : | length(4, 大端序) | body(N) |              (默认)
 *   tlv  : | type(2) | length(4, 大端序) | body(N) |
 *   split: 分隔符协议
 *
 * 重连模型：与 MQTT/WebSocket 一致
 *   - 无内部 scheduleReconnect，由 LinkManager 健康检查驱动重连
 *   - 连续失败计数器 (MAX=5)，超过后等待健康检查 resetFailureCount
 *   - 最小重试间隔防止高频重连
 */
class TcpLink(override val config: LinkConfig, private val context: Context) : Link {

    override val id: String = config.id

    private val isSsl = config.dsn?.startsWith("ssl://") == true
    private val connectionLock = Any()
    private val sendLock = Any()
    private val connectEpoch = AtomicLong(0L)
    private val connectingEpoch = AtomicLong(0L)
    @Volatile private var socket: Socket? = null
    @Volatile private var inFlightSocket: Socket? = null
    private var connected = AtomicBoolean(false)
    private val messageListeners = ConcurrentHashMap<String, (ByteArray) -> Unit>()
    @Volatile private var errorListener: ((Exception) -> Unit)? = null
    override var maxFailureCallback: (() -> Unit)? = null
    override var recoveredCallback: (() -> Unit)? = null
    @Volatile private var resolvedIp: String? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var readerJob: Job? = null

    private var params: Map<String, String> = emptyMap()
    private var autoReconnect = true
    private var retryIntervalMs = DEFAULT_RETRY_INTERVAL_MS
    private var maxReconnectDelay = 60L

    // Reconnection state (MQTT-consistent model)
    @Volatile private var consecutiveFailures = 0
    @Volatile private var hadMaxFailure = false
    @Volatile internal var lastConnectAttempt = 0L

    private var maxLength: Int = 1048576
    internal val maxPacketLength: Int get() = maxLength
    // 长连接默认不设读超时（0 = 无限等待），避免空闲 30s 无下行数据被 soTimeout 强拆
    private var readTimeoutMs: Long = 0L
    private var writeTimeoutMs: Long = 10_000L  // coroutine timeout
    private val frameProtocol: TcpFrameProtocol
    private val splitDelimiterHex: String?

    private val host: String
    private val port: Int

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 5
        private const val DEFAULT_RETRY_INTERVAL_MS = 10_000L // 10 seconds
        private const val DEFAULT_LISTENER_KEY = "__default__"

        // 独立轻量写超时调度器，避免与可能被阻塞写占满的 Dispatchers.IO 共享导致写超时器自身饿死
        private val writeTimeoutScheduler =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "tcp-write-timeout").apply { isDaemon = true }
            }
    }

    init {
        val type = LinkType.fromDsn(config.dsn)
        if (type != LinkType.tcp) {
            throw IllegalArgumentException("TcpLink requires tcp:// or ssl:// DSN")
        }

        val dsn = config.dsn
            ?: throw IllegalArgumentException("TcpLink requires DSN (tcp://host:port)")

        val (cleanDsn, parsedParams) = parseTcpUrlParams(dsn)
        params = parsedParams
        val uri = URI(cleanDsn)
        host = uri.host ?: "127.0.0.1"
        port = if (uri.port > 0) uri.port else 6000

        // Timeouts（readTimeout 默认 0 不超时，防负值导致 Socket.setSoTimeout 抛 IllegalArgumentException）
        readTimeoutMs = (params["readTimeout"]?.toLongOrNull() ?: 0L).coerceAtLeast(0L) * 1000L
        writeTimeoutMs = (params["writeTimeout"]?.toLongOrNull() ?: 10L).coerceAtLeast(0L) * 1000L

        // Protocol（限制单帧上限在 4KB..16MB，防止误配导致超大数据分配 OOM）
        maxLength = (params["maxLength"]?.toIntOrNull() ?: 1048576).coerceIn(4 * 1024, 16 * 1024 * 1024)
        val protocolStr = params["protocol"]
        val splitStr = params["split"]
        frameProtocol = TcpProtocolFactory.create(protocolStr, splitStr)
        splitDelimiterHex = if (protocolStr == "split") {
            TcpProtocolFactory.parseDelimiter(splitStr ?: "\n").joinToString("") { "%02x".format(it) }
        } else null

        // Reconnect settings: DSN param > config.reconnect > default
        autoReconnect = params["automaticReconnect"]?.toBoolean()
            ?: (config.reconnect?.enabled ?: true)
        retryIntervalMs = params["reconnectInterval"]?.toLongOrNull()?.let { it * 1000 }
            ?: (config.reconnect?.interval?.millis ?: DEFAULT_RETRY_INTERVAL_MS)
        maxReconnectDelay = params["reconnectMaxInterval"]?.toLongOrNull()
            ?: (config.reconnect?.maxInterval?.millis?.let { it / 1000 } ?: 60L)
    }

    // ---- Connection lifecycle ----

    override fun connect(): Boolean {
        if (connected.get()) return true

        var myEpoch = 0L
        var rawSocket: Socket? = null
        var activeInFlight: Socket? = null
        try {
            synchronized(connectionLock) {
                if (connected.get()) return true
                if (connectingEpoch.get() != 0L && connectingEpoch.get() == connectEpoch.get()) return false
                // Backoff: too many consecutive failures
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    LogManager.logWarn("TCP", "Skipping connect for $id: too many failures ($consecutiveFailures), waiting for next health check")
                    return false
                }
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
                closeTcpSocketQuietly(socket)
                socket = null
                readerJob?.cancel()
                readerJob = null
            }

            val connectTimeout = params["connectTimeout"]?.toIntOrNull() ?: 10
            val keepAlive = params["keepAlive"]?.toBoolean() ?: true
            val noDelay = params["noDelay"]?.toBoolean() ?: true

            LogManager.logDebug("TCP", "Connecting to $host:$port for $id (protocol=${frameProtocol.name}, ssl=$isSsl)")

            // 在锁外执行 TCP 建连与 TLS 握手，并通过 inFlightSocket 允许 disconnect() 立即打断阻塞
            rawSocket = Socket()
            activeInFlight = rawSocket
            inFlightSocket = rawSocket
            if (connectEpoch.get() != myEpoch) {
                closeTcpSocketQuietly(rawSocket)
                return false
            }
            rawSocket.apply {
                connect(java.net.InetSocketAddress(host, port), connectTimeout * 1000)
                this.soTimeout = readTimeoutMs.toInt()
                this.keepAlive = keepAlive
                this.tcpNoDelay = noDelay
            }

            val activeSocket = if (isSsl) {
                val isInsecure = params["insecure"]?.toBoolean() ?: (config.tls?.insecure ?: false)
                val sslConfig = CertResolver.createSslConfig(config.tls, context, "TCP", isInsecure)
                val factory = sslConfig?.socketFactory
                    ?: (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                val sslSocket = factory.createSocket(rawSocket, host, port, true) as javax.net.ssl.SSLSocket
                activeInFlight = sslSocket
                inFlightSocket = sslSocket
                if (connectEpoch.get() != myEpoch) {
                    closeTcpSocketQuietly(sslSocket)
                    return false
                }
                if (!isInsecure) {
                    val sslParams = sslSocket.sslParameters
                    sslParams.endpointIdentificationAlgorithm = "HTTPS"
                    sslSocket.sslParameters = sslParams
                }
                sslSocket.startHandshake()
                sslSocket
            } else {
                rawSocket
            }

            val shouldNotify: Boolean
            synchronized(connectionLock) {
                if (connectEpoch.get() != myEpoch) {
                    closeTcpSocketQuietly(activeSocket)
                    return false
                }
                socket = activeSocket
                connected.set(true)
                shouldNotify = hadMaxFailure
                consecutiveFailures = 0
                hadMaxFailure = false
                resolvedIp = (activeSocket.remoteSocketAddress as? java.net.InetSocketAddress)?.address?.hostAddress
                startReading(activeSocket)
            }

            if (connectEpoch.get() == myEpoch) {
                LinkManager.notifyLinkStateChanged(id, connected = true)
            }
            ForwardService.triggerTick()
            LogManager.logInfo("TCP", "Connected: $id (${frameProtocol.name})")
            if (shouldNotify) {
                recoveredCallback?.invoke()
            }
            return true
        } catch (e: Exception) {
            closeTcpSocketQuietly(activeInFlight)
            if (activeInFlight !== rawSocket) {
                closeTcpSocketQuietly(rawSocket)
            }
            if (myEpoch != 0L && connectEpoch.get() != myEpoch) {
                return false
            }
            val causeDetail = e.cause?.let { " (cause=${it::class.java.simpleName}: ${it.message})" } ?: ""
            if (isTcpConditionMismatchAfterFailure(context, config)) {
                LogManager.logInfo("TCP", "Connection aborted for $id due to network change: ${e::class.java.simpleName}: ${e.message}$causeDetail")
                return false
            }
            var invokeMaxFailure = false
            synchronized(connectionLock) {
                if (connected.get()) return false
                consecutiveFailures++
                if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
                    hadMaxFailure = true
                    invokeMaxFailure = true
                }
            }
            if (invokeMaxFailure) {
                maxFailureCallback?.invoke()
            }
            LogManager.logError("TCP", "Connection error for $id ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): ${e::class.java.simpleName}: ${e.message}$causeDetail")
            errorListener?.invoke(e)
            return false
        } finally {
            if (inFlightSocket === activeInFlight || inFlightSocket === rawSocket) {
                inFlightSocket = null
            }
            if (myEpoch != 0L) {
                connectingEpoch.compareAndSet(myEpoch, 0L)
            }
        }
    }

    override fun disconnect() {
        val pending: Socket?
        val current: Socket?
        synchronized(connectionLock) {
            connectEpoch.incrementAndGet()
            pending = inFlightSocket
            inFlightSocket = null
            consecutiveFailures = 0
            readerJob?.cancel()
            readerJob = null
            connected.set(false)
            current = socket
            socket = null
        }
        // 在锁外关闭在途握手与已建连 socket，立即解除 connect()/startHandshake() 阻塞且避免持锁 I/O
        closeTcpSocketQuietly(pending)
        if (current !== pending) {
            closeTcpSocketQuietly(current)
        }
        LogManager.logDebug("TCP", "Disconnected: $id")
        LinkManager.notifyLinkStateChanged(id, connected = false)
    }

    override fun isConnected(): Boolean = connected.get()

    override fun isConnecting(): Boolean {
        val currentConnecting = connectingEpoch.get()
        return currentConnecting != 0L && currentConnecting == connectEpoch.get() && !connected.get()
    }

    override fun shouldAutoReconnect(): Boolean = autoReconnect

    override fun resetFailureCount() {
        synchronized(connectionLock) {
            consecutiveFailures = 0
            lastConnectAttempt = 0L
        }
    }

    // ---- Send ----

    override fun send(data: ByteArray): Boolean {
        if (data.size > maxLength) {
            LogManager.logWarn("TCP", "Rejecting oversized frame for $id: ${data.size}B > maxLength=${maxLength}B")
            return false
        }
        var stateChanged = false
        val effectiveWriteTimeoutMs =
            if (writeTimeoutMs > 0L) {
                (writeTimeoutMs + (data.size.toLong() / 262_144L) * 4_000L).coerceAtMost(50_000L)
            } else {
                0L
            }
        val sent =
            synchronized(sendLock) {
                val currentSocket = socket
                if (!connected.get() || currentSocket == null) {
                    LogManager.logDebug("TCP", "Cannot send for $id: not connected")
                    return@synchronized false
                }
                val writeCompleted = AtomicBoolean(false)
                val timeoutFuture =
                    if (effectiveWriteTimeoutMs > 0L) {
                        writeTimeoutScheduler.schedule(
                            {
                                if (writeCompleted.compareAndSet(false, true)) {
                                    LogManager.logWarn("TCP", "Write timeout for $id (${effectiveWriteTimeoutMs}ms), closing socket")
                                    closeTcpSocketQuietly(currentSocket)
                                }
                            },
                            effectiveWriteTimeoutMs,
                            TimeUnit.MILLISECONDS,
                        )
                    } else {
                        null
                    }
                var writeFailed = false
                try {
                    val framed = frameProtocol.frame(data)
                    val os = currentSocket.outputStream
                    os.write(framed)
                    os.flush()
                    if (!writeCompleted.compareAndSet(false, true)) {
                        writeFailed = true
                        return@synchronized false
                    }
                    LogManager.logDebug("TCP", "Sent frame for $id: ${frameProtocol.name}, size=${framed.size}")
                    true
                } catch (e: Exception) {
                    writeCompleted.set(true)
                    writeFailed = true
                    LogManager.logError("TCP", "Send error for $id: ${e::class.java.simpleName}: ${e.message}")
                    errorListener?.invoke(e)
                    false
                } finally {
                    timeoutFuture?.cancel(false)
                    if (writeFailed) {
                        // 写异常或超时可能已写出半截帧，立即关闭并下线该 socket 防止破坏后续 LB/TLV 帧边界
                        closeTcpSocketQuietly(currentSocket)
                        synchronized(connectionLock) {
                            if (socket === currentSocket) {
                                socket = null
                                stateChanged = connected.getAndSet(false)
                            }
                        }
                    }
                }
            }
        if (stateChanged) {
            LinkManager.notifyLinkStateChanged(id, connected = false)
            NetworkChecker.invalidateCache()
            ForwardService.triggerTick()
        }
        return sent
    }

    override fun send(text: String): Boolean = send(text.toByteArray())

    // ---- Read ----

    private fun startReading(activeSocket: Socket) {
        readerJob = scope.launch {
            try {
                val input = activeSocket.inputStream
                frameProtocol.readLoop(
                    input = input,
                    maxLength = maxLength,
                    onMessage = { data ->
                        dispatchMessage(data)
                        LogManager.logDebug("TCP", "Received frame for $id: ${frameProtocol.name}, length=${data.size}")
                    },
                    onInvalid = { reason ->
                        LogManager.logWarn("TCP", "$reason for $id, disconnecting")
                        disconnect()
                    }
                )
                if (connected.get()) {
                    LogManager.logDebug("TCP", "Server closed connection for $id")
                }
            } catch (e: SocketTimeoutException) {
                LogManager.logWarn("TCP", "Read timeout for $id (${readTimeoutMs}ms), disconnecting")
            } catch (e: EOFException) {
                LogManager.logDebug("TCP", "Server closed connection for $id")
            } catch (e: SocketException) {
                if (connected.get()) {
                    LogManager.logError("TCP", "Read error for $id: ${e::class.java.simpleName}: ${e.message}")
                    errorListener?.invoke(e)
                }
            } catch (e: Exception) {
                if (connected.get()) {
                    val causeDetail = e.cause?.let { " (cause=${it::class.java.simpleName}: ${it.message})" } ?: ""
                    LogManager.logError("TCP", "Read error for $id: ${e::class.java.simpleName}: ${e.message}$causeDetail")
                    errorListener?.invoke(e)
                }
            } finally {
                closeTcpSocketQuietly(activeSocket)
                var stateChanged = false
                synchronized(connectionLock) {
                    if (socket === activeSocket) {
                        socket = null
                        stateChanged = connected.getAndSet(false)
                    }
                }
                if (stateChanged) {
                    LinkManager.notifyLinkStateChanged(id, connected = false)
                    NetworkChecker.invalidateCache()
                    ForwardService.triggerTick()
                }
            }
        }
    }

    // ---- Listeners ----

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
                LogManager.logWarn("TCP", "Message listener [$key] failed for $id: ${e.message}")
            }
        }
    }

    override fun setOnErrorListener(listener: (Exception) -> Unit) {
        errorListener = listener
    }

    override fun getConnectionDetails(): Map<String, String> =
        buildTcpConnectionDetails(
            dsn = config.dsn,
            host = host,
            port = port,
            frameProtocolName = frameProtocol.name,
            maxLength = maxLength,
            readTimeoutMs = readTimeoutMs,
            writeTimeoutMs = writeTimeoutMs,
            splitDelimiterHex = splitDelimiterHex,
            resolvedIp = resolvedIp,
        )
}

package info.loveyu.mfca.tools

import info.loveyu.mfca.m2m.core.M2mManager
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.Credentials
import okhttp3.OkHttpClient

/** 网络调试工具统一的代理模式。 */
internal enum class NetProxyMode(val label: String) {
    DIRECT("直连"),
    M2M("M2M 代理"),
    CUSTOM("自定义代理"),
}

/** 网络调试工具统一代理配置。 */
internal data class NetProxyConfig(
    val mode: NetProxyMode = NetProxyMode.DIRECT,
    val customUrl: String = "",
)

/** 已解析的代理端点信息。 */
internal data class ResolvedProxy(
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    val isSocks: Boolean
        get() = scheme.startsWith("socks")

    fun toJavaProxy(): Proxy {
        val type = if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress(host, port))
    }

    fun summary(): String = "$scheme://$host:$port"
}

/** 代理 URL 解析与 OkHttp/Socket 适配工具。 */
internal object NetProxyResolver {

    /**
     * 解析当前生效的代理配置。
     *
     * @return 成功时返回代理端点（直连模式为 null）；失败时返回可读错误。
     */
    fun resolve(config: NetProxyConfig): Result<ResolvedProxy?> {
        return when (config.mode) {
            NetProxyMode.DIRECT -> Result.success(null)
            NetProxyMode.M2M -> {
                val port = M2mManager.getLocalProxyPort()
                if (port <= 0) {
                    Result.failure(IllegalStateException("M2M 代理未运行，请先在首页启动 M2M 或改用自定义代理"))
                } else {
                    Result.success(ResolvedProxy(scheme = "http", host = "127.0.0.1", port = port))
                }
            }
            NetProxyMode.CUSTOM -> parseCustomProxyUrl(config.customUrl)
        }
    }

    fun parseCustomProxyUrl(raw: String): Result<ResolvedProxy> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "请输入代理地址，例如 http://127.0.0.1:7890 或 socks5://127.0.0.1:1080" }
        val normalized = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = URI(normalized)
        val scheme = uri.scheme?.lowercase() ?: error("代理协议无效")
        require(scheme in setOf("http", "https", "socks5", "socks5h", "socks4", "socks")) {
            "不支持的代理协议：$scheme（仅支持 http / https / socks5）"
        }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: error("代理主机不能为空")
        val defaultPort = if (scheme.startsWith("socks")) 1080 else 8080
        val port = if (uri.port > 0) uri.port else defaultPort
        require(port in 1..65535) { "代理端口无效（1-65535）：$port" }
        var username: String? = null
        var password: String? = null
        val userInfo = uri.userInfo
        if (!userInfo.isNullOrEmpty()) {
            val idx = userInfo.indexOf(':')
            if (idx >= 0) {
                username = userInfo.substring(0, idx)
                password = userInfo.substring(idx + 1)
            } else {
                username = userInfo
                password = ""
            }
        }
        ResolvedProxy(scheme = scheme, host = host, port = port, username = username, password = password)
    }

    /** 只读基础 OkHttpClient，按次通过 newBuilder() 派生以复用连接池与线程池。 */
    private val baseOkHttpClient: OkHttpClient by lazy { OkHttpClient() }

    /** 按字节上限读取输入流，返回 (bytes, truncated)。 */
    fun readCappedBytes(input: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        val limit = maxBytes + 1
        while (total < limit) {
            val toRead = minOf(buf.size, limit - total)
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        val bytes = out.toByteArray()
        return if (bytes.size > maxBytes) {
            bytes.copyOf(maxBytes) to true
        } else {
            bytes to false
        }
    }

    /** 将解析后的代理（含 HTTP/SOCKS5 实例级认证）安全应用到 OkHttpClient.Builder，不覆写全局 Authenticator。 */
    internal fun applyProxyToBuilder(
        builder: OkHttpClient.Builder,
        proxy: ResolvedProxy,
        timeoutMs: Long = 15_000L,
    ) {
        val safeTimeout = timeoutMs.coerceIn(1_000L, 120_000L)
        val user = proxy.username
        val pass = proxy.password ?: ""
        if (proxy.isSocks && !user.isNullOrEmpty()) {
            builder.proxy(Proxy.NO_PROXY)
            builder.socketFactory(Socks5AuthSocketFactory(proxy, safeTimeout.toInt()))
        } else {
            builder.proxy(proxy.toJavaProxy())
            if (!user.isNullOrEmpty()) {
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request
                            .newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(user, pass))
                            .build()
                    }
                }
            }
        }
    }

    /** 基于代理配置从基础实例派生 OkHttpClient（不修改任何 JVM 全局状态）。 */
    fun buildOkHttpClient(
        proxy: ResolvedProxy?,
        timeoutMs: Long = 15_000L,
        followRedirects: Boolean = true,
        insecureSsl: Boolean = false,
    ): OkHttpClient {
        val safeTimeout = timeoutMs.coerceIn(1_000L, 120_000L)
        val builder =
            baseOkHttpClient
                .newBuilder()
                .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
                .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
                .writeTimeout(safeTimeout, TimeUnit.MILLISECONDS)
                .callTimeout(safeTimeout + 5_000L, TimeUnit.MILLISECONDS)
                .followRedirects(followRedirects)
                .followSslRedirects(followRedirects)

        if (proxy != null) {
            applyProxyToBuilder(builder, proxy, safeTimeout)
        } else {
            // 直连模式显式禁用系统代理，避免被 Wi-Fi 系统代理劫持
            builder.proxy(Proxy.NO_PROXY)
        }

        if (insecureSsl) {
            val trustAll =
                arrayOf<TrustManager>(
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    },
                )
            val sslContext = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            builder.sslSocketFactory(sslContext.socketFactory, trustAll[0] as X509TrustManager)
            builder.hostnameVerifier { _, _ -> true }
        }

        return builder.build()
    }

    /**
     * 通过直连或代理（HTTP CONNECT / SOCKS5）建立到目标 host:port 的 TCP 连接。
     * 用于 TCPing 测量通过代理到达目标的真实延迟。
     */
    fun connectTcp(
        host: String,
        port: Int,
        proxy: ResolvedProxy?,
        timeoutMs: Int,
        onSocketCreated: ((Socket) -> Unit)? = null,
    ): Socket {
        if (proxy == null) {
            return Socket().also { socket ->
                onSocketCreated?.invoke(socket)
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    socket.soTimeout = timeoutMs
                } catch (e: Exception) {
                    runCatching { socket.close() }
                    throw e
                }
            }
        }
        return if (proxy.isSocks) {
            connectViaSocks5(host, port, proxy, timeoutMs, onSocketCreated)
        } else {
            connectViaHttpConnect(host, port, proxy, timeoutMs, onSocketCreated)
        }
    }

    private fun connectViaHttpConnect(
        host: String,
        port: Int,
        proxy: ResolvedProxy,
        timeoutMs: Int,
        onSocketCreated: ((Socket) -> Unit)? = null,
    ): Socket {
        val socket = Socket()
        onSocketCreated?.invoke(socket)
        try {
            socket.connect(InetSocketAddress(proxy.host, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
            val req = buildString {
                append("CONNECT $target HTTP/1.1\r\n")
                append("Host: $target\r\n")
                if (!proxy.username.isNullOrEmpty()) {
                    val token =
                        Base64.getEncoder()
                            .encodeToString("${proxy.username}:${proxy.password ?: ""}".toByteArray(Charsets.UTF_8))
                    append("Proxy-Authorization: Basic $token\r\n")
                }
                append("\r\n")
            }
            socket.getOutputStream().apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            val statusLine = reader.readLine() ?: throw IOException("HTTP 代理无响应")
            if (!statusLine.contains(" 200")) {
                throw IOException("HTTP CONNECT 失败: $statusLine")
            }
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun connectViaSocks5(
        host: String,
        port: Int,
        proxy: ResolvedProxy,
        timeoutMs: Int,
        onSocketCreated: ((Socket) -> Unit)? = null,
    ): Socket {
        val u = (proxy.username ?: "").toByteArray(Charsets.UTF_8)
        val p = (proxy.password ?: "").toByteArray(Charsets.UTF_8)
        if (u.size > 255 || p.size > 255) {
            throw IOException("SOCKS5 认证用户名或密码超过 255 字节上限")
        }
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        if (hostBytes.size > 255) {
            throw IOException("SOCKS5 目标主机名超过 255 字节上限")
        }
        val socket = Socket()
        onSocketCreated?.invoke(socket)
        try {
            socket.connect(InetSocketAddress(proxy.host, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream()
            val inp = socket.getInputStream()
            val hasAuth = !proxy.username.isNullOrEmpty()
            if (hasAuth) {
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                out.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            out.flush()
            val ver = inp.read()
            val method = inp.read()
            if (ver < 0 || method < 0) throw EOFException("SOCKS5 握手响应提前结束")
            if (ver != 0x05 || method == 0xFF) throw IOException("SOCKS5 握手失败")
            if (method == 0x02) {
                val authFrame = ByteArray(3 + u.size + p.size)
                authFrame[0] = 0x01
                authFrame[1] = u.size.toByte()
                u.copyInto(authFrame, 2)
                authFrame[2 + u.size] = p.size.toByte()
                p.copyInto(authFrame, 3 + u.size)
                out.write(authFrame)
                out.flush()
                val authVer = inp.read()
                val authStatus = inp.read()
                if (authVer < 0 || authStatus < 0) throw EOFException("SOCKS5 认证响应提前结束")
                if (authVer != 0x01 || authStatus != 0x00) throw IOException("SOCKS5 认证失败")
            }
            val connectFrame = ByteArray(7 + hostBytes.size)
            connectFrame[0] = 0x05
            connectFrame[1] = 0x01
            connectFrame[2] = 0x00
            connectFrame[3] = 0x03
            connectFrame[4] = hostBytes.size.toByte()
            hostBytes.copyInto(connectFrame, 5)
            connectFrame[5 + hostBytes.size] = ((port shr 8) and 0xFF).toByte()
            connectFrame[6 + hostBytes.size] = (port and 0xFF).toByte()
            out.write(connectFrame)
            out.flush()
            val rVer = inp.read()
            val rRep = inp.read()
            val rRsv = inp.read() // RSV
            val atyp = inp.read()
            if (rVer < 0 || rRep < 0 || rRsv < 0 || atyp < 0) throw EOFException("SOCKS5 连接响应提前结束")
            if (rVer != 0x05 || rRep != 0x00) throw IOException("SOCKS5 连接目标失败 (code=$rRep)")
            val skipLen =
                when (atyp) {
                    0x01 -> 4
                    0x04 -> 16
                    0x03 -> {
                        val domainLen = inp.read()
                        if (domainLen < 0) throw EOFException("SOCKS5 域名长度读取提前结束")
                        domainLen
                    }
                    else -> throw IOException("SOCKS5 未知地址类型: $atyp")
                }
            repeat(skipLen + 2) {
                if (inp.read() < 0) throw EOFException("SOCKS5 绑定地址读取提前结束")
            }
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** 仅服务单次 OkHttpClient 实例的 SOCKS5 认证 SocketFactory。 */
    private class Socks5AuthSocketFactory(
        private val proxy: ResolvedProxy,
        private val defaultTimeoutMs: Int,
    ) : SocketFactory() {
        override fun createSocket(): Socket = Socks5AuthSocket(proxy, defaultTimeoutMs)

        override fun createSocket(host: String, port: Int): Socket =
            connectViaSocks5(host, port, proxy, defaultTimeoutMs)

        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            connectViaSocks5(host, port, proxy, defaultTimeoutMs)

        override fun createSocket(host: InetAddress, port: Int): Socket =
            connectViaSocks5(host.hostAddress ?: host.hostName, port, proxy, defaultTimeoutMs)

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = connectViaSocks5(address.hostAddress ?: address.hostName, port, proxy, defaultTimeoutMs)
    }

    /** 延迟建立 SOCKS5 认证连接并把 Socket 操作委托给真实连接。 */
    private class Socks5AuthSocket(
        private val proxy: ResolvedProxy,
        private val defaultTimeoutMs: Int,
    ) : Socket() {
        @Volatile
        private var delegate: Socket? = null

        @Volatile
        private var inFlightSocket: Socket? = null

        @Volatile
        private var closed: Boolean = false

        @Volatile
        private var pendingSoTimeout: Int = defaultTimeoutMs

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (closed) throw IOException("Socket 已关闭")
            val addr = endpoint as? InetSocketAddress ?: throw IOException("不支持的地址类型: $endpoint")
            val host = addr.hostString ?: addr.hostName
            val effectiveTimeout = if (timeout > 0) timeout else defaultTimeoutMs
            val real =
                try {
                    connectViaSocks5(host, addr.port, proxy, effectiveTimeout) { created ->
                        inFlightSocket = created
                        if (closed) {
                            runCatching { created.close() }
                        }
                    }
                } finally {
                    inFlightSocket = null
                }
            if (closed) {
                runCatching { real.close() }
                throw IOException("Socket 已关闭")
            }
            if (pendingSoTimeout > 0) real.soTimeout = pendingSoTimeout
            delegate = real
            // 赋值后二次检查，防止 close() 在 connectViaSocks5 返回与赋值之间并发执行导致泄漏
            if (closed) {
                runCatching { real.close() }
                throw IOException("Socket 已关闭")
            }
        }

        override fun connect(endpoint: SocketAddress) = connect(endpoint, defaultTimeoutMs)

        override fun getInputStream(): InputStream = (delegate ?: throw IOException("Socket 未连接")).getInputStream()

        override fun getOutputStream(): OutputStream = (delegate ?: throw IOException("Socket 未连接")).getOutputStream()

        override fun close() {
            closed = true
            runCatching { inFlightSocket?.close() }
            val current = delegate
            if (current != null) {
                current.close()
            } else {
                super.close()
            }
        }

        override fun isConnected(): Boolean = delegate?.isConnected ?: false

        override fun isClosed(): Boolean = closed || delegate?.isClosed == true || super.isClosed()

        override fun isBound(): Boolean = delegate?.isBound ?: super.isBound()

        override fun setSoTimeout(timeout: Int) {
            pendingSoTimeout = timeout
            delegate?.soTimeout = timeout
        }

        override fun getSoTimeout(): Int = delegate?.soTimeout ?: pendingSoTimeout

        override fun setTcpNoDelay(on: Boolean) {
            delegate?.tcpNoDelay = on
        }

        override fun getTcpNoDelay(): Boolean = delegate?.tcpNoDelay ?: false

        override fun getInetAddress(): InetAddress? = delegate?.inetAddress

        override fun getPort(): Int = delegate?.port ?: 0

        override fun getLocalAddress(): InetAddress = delegate?.localAddress ?: super.getLocalAddress()

        override fun getLocalPort(): Int = delegate?.localPort ?: super.getLocalPort()

        override fun getRemoteSocketAddress(): SocketAddress? = delegate?.remoteSocketAddress

        override fun getLocalSocketAddress(): SocketAddress? = delegate?.localSocketAddress

        override fun shutdownInput() {
            delegate?.shutdownInput()
        }

        override fun shutdownOutput() {
            delegate?.shutdownOutput()
        }
    }
}

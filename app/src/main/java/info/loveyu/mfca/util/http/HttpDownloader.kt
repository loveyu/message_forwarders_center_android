package info.loveyu.mfca.util.http

import info.loveyu.mfca.tools.NetProxyResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertPathValidatorException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 统一 HTTP 下载工具类
 *
 * 基于 OkHttp，整合项目中所有 HTTP GET 下载逻辑。
 * 支持：可配置超时、代理、SSL 重试、取消、进度回调、重定向跟随、响应体体积上限与原子落盘。
 *
 * SSL 信任：使用 AndroidCAStore（含系统 + 用户安装的 CA 证书）初始化 TrustManager，
 * 与 network_security_config.xml 中 `<certificates src="user" />` 行为一致。
 * 跳过证书校验仅通过单次请求的 [Config.insecure] 显式开启，不再提供全局开关以防污染插件与证书下载。
 */
object HttpDownloader {

    private const val DEFAULT_STRING_MAX_BYTES = 10L * 1024L * 1024L // 10MB
    private const val DEFAULT_BYTES_MAX_BYTES = 10L * 1024L * 1024L // 10MB

    data class Config(
        val connectTimeoutMs: Long = 15_000L,
        val readTimeoutMs: Long = 15_000L,
        val writeTimeoutMs: Long = 15_000L,
        val callTimeoutMs: Long = 0L,
        val proxy: Proxy? = null,
        val proxyAddress: String? = null,
        val sslRetryCount: Int = 0,
        val sslRetryDelayMs: Long = 1_000L,
        val followRedirects: Boolean = true,
        val tag: String = "HTTP",
        val userAgent: String? = null,
        val insecure: Boolean = false,
        val progressIntervalMs: Long = 20_000L,
        val maxSizeBytes: Long = -1L,
        val headers: Map<String, String> = emptyMap(),
    )

    fun interface ProgressCallback {
        fun onProgress(downloadedBytes: Long, totalBytes: Long)
    }

    private val platformTrustManager: X509TrustManager by lazy {
        val keyStore = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore)
        factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private val permissiveTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
        ) {}

        override fun checkServerTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
        ) {}

        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
    }

    private val permissiveSslSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(permissiveTrustManager), null)
        }.socketFactory
    }

    private val sharedClient by lazy {
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(platformTrustManager), null)
        }
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .sslSocketFactory(sslContext.socketFactory, platformTrustManager)
            .build()
    }

    private val activeCalls = ConcurrentHashMap<String, CopyOnWriteArraySet<Call>>()

    // ── Public API: download to String ─────────────────────────────

    fun downloadString(url: String, config: Config = Config()): String {
        val maxSize = if (config.maxSizeBytes > 0L) config.maxSizeBytes else DEFAULT_STRING_MAX_BYTES
        return executeWithRetry(config) { client ->
            executeDownloadStringOnce(client, url, config, maxSize)
        }
    }

    suspend fun downloadStringSuspend(url: String, config: Config = Config()): String =
        withContext(Dispatchers.IO) {
            val maxSize = if (config.maxSizeBytes > 0L) config.maxSizeBytes else DEFAULT_STRING_MAX_BYTES
            val job = kotlin.coroutines.coroutineContext[Job]
            executeWithRetrySuspend(config) { client ->
                executeDownloadStringOnce(client, url, config, maxSize, cancellationJob = job)
            }
        }

    // ── Public API: download to ByteArray ──────────────────────────

    fun downloadBytes(url: String, config: Config = Config(), maxSize: Long = -1L): ByteArray {
        val effectiveMax =
            when {
                maxSize > 0L -> maxSize
                config.maxSizeBytes > 0L -> config.maxSizeBytes
                else -> DEFAULT_BYTES_MAX_BYTES
            }
        return executeWithRetry(config) { client ->
            executeDownloadBytesOnce(client, url, config, effectiveMax)
        }
    }

    // ── Public API: download to File ───────────────────────────────

    fun downloadToFile(
        url: String,
        destFile: File,
        config: Config = Config(),
        progressCallback: ProgressCallback? = null,
    ): File {
        return executeWithRetry(config) { client ->
            executeDownloadToFileOnce(client, url, destFile, config, progressCallback)
        }
    }

    suspend fun downloadToFileSuspend(
        url: String,
        destFile: File,
        config: Config = Config(),
        progressCallback: ProgressCallback? = null,
    ): File = withContext(Dispatchers.IO) {
        val job = kotlin.coroutines.coroutineContext[Job]
        executeWithRetrySuspend(config) { client ->
            executeDownloadToFileOnce(client, url, destFile, config, progressCallback, cancellationJob = job)
        }
    }

    // ── Public API: open raw Response ───────────────────────────────

    /**
     * 打开原始 OkHttp Response，调用方负责关闭。
     * 不再将 Call 永久注册进 [activeCalls]，避免调用结束后发生内存泄漏。
     */
    fun openResponse(url: String, config: Config = Config()): okhttp3.Response {
        val client = buildClient(config)
        val request = buildRequest(url, config)
        return client.newCall(request).execute()
    }

    // ── Utility: proxy parsing ──────────────────────────────────────

    fun parseProxy(address: String?): Proxy? {
        if (address.isNullOrBlank()) return null
        val trimmed = address.trim()
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri =
            try {
                URI(withScheme)
            } catch (e: Exception) {
                throw IllegalArgumentException(
                    "Invalid proxy address: ${SensitiveRedactor.redactUrl(e.message ?: "malformed URI")}",
                    e,
                )
            }
        val scheme = (uri.scheme ?: "http").lowercase()
        val type =
            when (scheme) {
                "socks5", "socks5h", "socks4", "socks4a", "socks" -> Proxy.Type.SOCKS
                "http", "https" -> Proxy.Type.HTTP
                else -> throw IllegalArgumentException("Unsupported proxy scheme: $scheme")
            }
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing proxy host")
        val defaultPort = if (type == Proxy.Type.SOCKS) 1080 else 8080
        val port = if (uri.port > 0) uri.port else defaultPort
        return Proxy(type, InetSocketAddress.createUnresolved(host, port))
    }

    // ── Utility: SSL error detection ────────────────────────────────

    fun isSslError(e: Throwable): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is SSLException) return true
            if (cause is CertPathValidatorException) return true
            cause = cause.cause
        }
        return false
    }

    // ── Cancellation ────────────────────────────────────────────────

    fun cancel(id: String): Boolean {
        val calls = activeCalls.remove(id) ?: return false
        var cancelled = false
        calls.forEach { call ->
            call.cancel()
            cancelled = true
        }
        return cancelled
    }

    // ── Internal ───────────────────────────────────────────────────

    private fun registerCall(tag: String, call: Call) {
        activeCalls.compute(tag) { _, existing ->
            (existing ?: CopyOnWriteArraySet()).apply { add(call) }
        }
    }

    private fun unregisterCall(tag: String, call: Call) {
        activeCalls.compute(tag) { _, existing ->
            if (existing == null) return@compute null
            existing.remove(call)
            if (existing.isEmpty()) null else existing
        }
    }

    private fun executeDownloadStringOnce(
        client: OkHttpClient,
        url: String,
        config: Config,
        maxSize: Long,
        cancellationJob: Job? = null,
    ): String {
        val request = buildRequest(url, config)
        val call = client.newCall(request)
        registerCall(config.tag, call)
        val cancelHandle = cancellationJob?.invokeOnCompletion { cause -> if (cause != null) runCatching { call.cancel() } }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val body = readBoundedString(response.body, 500L)
                    throw IOException("HTTP ${response.code}${if (body.isBlank()) "" else " - $body"}")
                }
                val body = response.body ?: throw IOException("Empty response body")
                val bytes = readBoundedBytes(body, maxSize)
                return bytes.toString(Charsets.UTF_8)
            }
        } finally {
            cancelHandle?.dispose()
            unregisterCall(config.tag, call)
        }
    }

    private fun executeDownloadBytesOnce(
        client: OkHttpClient,
        url: String,
        config: Config,
        maxSize: Long,
    ): ByteArray {
        val request = buildRequest(url, config)
        val call = client.newCall(request)
        registerCall(config.tag, call)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty response body")
                return readBoundedBytes(body, maxSize)
            }
        } finally {
            unregisterCall(config.tag, call)
        }
    }

    private fun executeDownloadToFileOnce(
        client: OkHttpClient,
        url: String,
        destFile: File,
        config: Config,
        progressCallback: ProgressCallback?,
        cancellationJob: Job? = null,
    ): File {
        val request = buildRequest(url, config)
        val call = client.newCall(request)
        registerCall(config.tag, call)
        val cancelHandle = cancellationJob?.invokeOnCompletion { cause -> if (cause != null) runCatching { call.cancel() } }
        val parent = destFile.parentFile
        parent?.mkdirs()
        val tmpFile = File(parent ?: destFile.absoluteFile.parentFile, ".${destFile.name}.${System.nanoTime()}.tmp")
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val body = readBoundedString(response.body, 500L)
                    throw IOException("HTTP ${response.code}${if (body.isBlank()) "" else " - $body"}")
                }
                val body = response.body ?: throw IOException("Empty response body")
                val totalSize = body.contentLength()
                if (config.maxSizeBytes > 0L && totalSize > config.maxSizeBytes) {
                    throw IOException("Content too large: $totalSize bytes (max ${config.maxSizeBytes})")
                }
                body.byteStream().use { input ->
                    tmpFile.outputStream().buffered().use { output ->
                        val buf = ByteArray(8192)
                        var downloaded = 0L
                        var lastLogTime = System.currentTimeMillis()
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            downloaded += n
                            if (config.maxSizeBytes > 0L && downloaded > config.maxSizeBytes) {
                                throw IOException("Content too large: exceeded ${config.maxSizeBytes} bytes")
                            }
                            output.write(buf, 0, n)
                            if (progressCallback != null) {
                                val now = System.currentTimeMillis()
                                if (now - lastLogTime >= config.progressIntervalMs) {
                                    progressCallback.onProgress(downloaded, totalSize)
                                    lastLogTime = now
                                }
                            }
                        }
                        output.flush()
                        if (progressCallback != null) {
                            progressCallback.onProgress(downloaded, totalSize)
                        }
                    }
                }
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            return destFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            cancelHandle?.dispose()
            unregisterCall(config.tag, call)
        }
    }

    private fun readBoundedBytes(body: okhttp3.ResponseBody, maxSize: Long): ByteArray {
        val contentLength = body.contentLength()
        if (maxSize > 0L && contentLength > maxSize) {
            throw IOException("Content too large: $contentLength bytes (max $maxSize)")
        }
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var totalRead = 0L
        body.byteStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                totalRead += n
                if (maxSize > 0L && totalRead > maxSize) {
                    throw IOException("Content too large: exceeded $maxSize bytes")
                }
                baos.write(buf, 0, n)
            }
        }
        return baos.toByteArray()
    }

    private fun readBoundedString(body: okhttp3.ResponseBody?, maxBytes: Long): String {
        if (body == null) return ""
        return runCatching {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(512)
            var total = 0L
            body.byteStream().use { input ->
                while (total < maxBytes) {
                    val toRead = minOf(buf.size.toLong(), maxBytes - total).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n == -1) break
                    baos.write(buf, 0, n)
                    total += n
                }
            }
            baos.toString(Charsets.UTF_8.name())
        }.getOrDefault("")
    }

    private fun buildClient(config: Config): OkHttpClient {
        // 统一从 sharedClient 派生，共享 ConnectionPool 与 Dispatcher，避免 insecure 模式下泄漏连接池/线程池
        val builder = sharedClient.newBuilder()
        if (config.insecure) {
            LogManager.logWarn(config.tag, "SSL 证书校验已禁用 (insecure 模式)")
            builder
                .sslSocketFactory(permissiveSslSocketFactory, permissiveTrustManager)
                .hostnameVerifier { _, _ -> true }
        }
        return builder.apply {
            connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
            writeTimeout(config.writeTimeoutMs, TimeUnit.MILLISECONDS)
            if (config.callTimeoutMs > 0L) {
                callTimeout(config.callTimeoutMs, TimeUnit.MILLISECONDS)
            }
            followRedirects(config.followRedirects)
            followSslRedirects(config.followRedirects)
            val rawProxyAddr = config.proxyAddress?.trim()?.takeIf { it.isNotEmpty() }
            if (rawProxyAddr != null) {
                val resolved =
                    NetProxyResolver.parseCustomProxyUrl(rawProxyAddr).getOrElse { e ->
                        throw IllegalArgumentException(
                            "Invalid proxy address: ${SensitiveRedactor.redactUrl(e.message ?: "malformed URI")}",
                            e,
                        )
                    }
                NetProxyResolver.applyProxyToBuilder(this, resolved, config.connectTimeoutMs)
            } else {
                config.proxy?.let { proxy(it) }
            }
        }.build()
    }

    internal fun buildRequest(url: String, config: Config): Request {
        return Request.Builder().url(url).apply {
            config.userAgent?.let { header("User-Agent", it) }
            config.headers.forEach { (key, value) ->
                if (key.isNotBlank()) header(key, value)
            }
        }.build()
    }

    private inline fun <T> executeWithRetry(config: Config, block: (OkHttpClient) -> T): T {
        var lastException: Exception? = null
        val client = buildClient(config)
        val attempts = config.sslRetryCount.coerceAtLeast(0) + 1
        repeat(attempts) { attempt ->
            try {
                return block(client)
            } catch (e: Exception) {
                if (e is java.net.SocketException && e.message?.contains("Socket closed") == true) {
                    throw e
                }
                if (!isSslError(e) || attempt >= attempts - 1) throw e
                lastException = e
                LogManager.logWarn(
                    config.tag,
                    "SSL 错误 (第${attempt + 1}次)，重试中: ${e.message}",
                )
                Thread.sleep(config.sslRetryDelayMs * (attempt + 1))
            }
        }
        throw lastException!!
    }

    private suspend inline fun <T> executeWithRetrySuspend(config: Config, block: (OkHttpClient) -> T): T {
        var lastException: Exception? = null
        val client = buildClient(config)
        val attempts = config.sslRetryCount.coerceAtLeast(0) + 1
        repeat(attempts) { attempt ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            try {
                return block(client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (e is java.net.SocketException && e.message?.contains("Socket closed") == true) {
                    throw e
                }
                if (!isSslError(e) || attempt >= attempts - 1) throw e
                lastException = e
                LogManager.logWarn(
                    config.tag,
                    "SSL 错误 (第${attempt + 1}次)，重试中: ${e.message}",
                )
                delay(config.sslRetryDelayMs * (attempt + 1))
            }
        }
        throw lastException!!
    }
}

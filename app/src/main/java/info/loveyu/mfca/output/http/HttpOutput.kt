package info.loveyu.mfca.output.http

import android.content.Context
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.output.OutputResult
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.config.models.HttpOutputConfig
import info.loveyu.mfca.pipeline.expression.ExpressionEngine
import info.loveyu.mfca.pipeline.expression.evaluateFormatTemplate
import info.loveyu.mfca.pipeline.expression.executeTwoPhaseFilter
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.MalformedURLException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP 输出（OkHttp 连接池复用）
 */
class HttpOutput(
    private val context: Context? = null,
    override val name: String,
    private val config: HttpOutputConfig
) : Output {

    override val type: OutputType = OutputType.http
    override val formatSteps get() = config.effectiveFormatSteps
    override val queueRef get() = config.queue

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val expressionEngine by lazy { ExpressionEngine() }

    // 从共享基础客户端派生，全局复用 ConnectionPool 与 Dispatcher，避免多实例/热重载泄漏线程池
    private val client by lazy {
        val timeoutMs = config.timeout.millis
        val callTimeoutMs = maxOf(timeoutMs * 3L, timeoutMs + 5_000L)
        sharedBaseClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .addNetworkInterceptor(OkHttpLoggingInterceptor(name))
            .build()
    }

    companion object {
        private const val ERROR_BODY_PREVIEW_LIMIT = 200
        private const val MAX_LOG_PEEK_BYTES = 4096L
        private const val MAX_RETRY_BACKOFF_MS = 30_000L

        @Volatile private var baseClientInitialized = false

        private val sharedBaseClient: OkHttpClient by lazy {
            baseClientInitialized = true
            OkHttpClient.Builder().build()
        }

        /** 供 Enricher 与工具类复用全局共享 ConnectionPool / Dispatcher（切网时统一驱逐）。 */
        internal fun newSharedClientBuilder(): OkHttpClient.Builder = sharedBaseClient.newBuilder()

        /** 切网/断网时驱逐共享连接池中的陈旧空闲 TCP 连接，避免复网后首包复用失效连接卡死超时。 */
        fun evictIdleConnections() {
            if (!baseClientInitialized) return
            runCatching { sharedBaseClient.connectionPool.evictAll() }
        }

        /**
         * 判断非 2xx HTTP 状态码是否值得重试。
         * 仅 408(超时)、429(限流) 与 5xx 属于可恢复错误；其余 4xx（如 400/401/403/404）不重试。
         */
        internal fun isRetryableHttpStatus(code: Int): Boolean {
            return code == 408 || code == 429 || code >= 500
        }

        /** 区分确定性不可重试异常（非法 URL/参数、TLS 证书主机名校验失败）与瞬时网络异常。 */
        internal fun isRetryableException(e: Throwable): Boolean =
            when (e) {
                is IllegalArgumentException,
                is MalformedURLException,
                is SSLPeerUnverifiedException,
                -> false
                else -> true
            }

        /** 计算轻度指数退避间隔（最多放大 8 倍，上限 30s）。 */
        internal fun computeRetryDelayMs(baseIntervalMs: Long, attempt: Int): Long {
            val safeBase = baseIntervalMs.coerceAtLeast(100L)
            val shift = (attempt - 1).coerceIn(0, 3)
            val mult = 1L shl shift
            val delay = if (safeBase > MAX_RETRY_BACKOFF_MS / mult) MAX_RETRY_BACKOFF_MS else safeBase * mult
            return minOf(delay, MAX_RETRY_BACKOFF_MS)
        }

        private val WHITESPACE_COLLAPSE_REGEX = Regex("\\s+")

        internal fun formatHttpError(code: Int, rawBody: String?): String {
            val preview =
                rawBody
                    ?.trim()
                    ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")
                    ?.take(ERROR_BODY_PREVIEW_LIMIT)
                    .orEmpty()
            return if (preview.isNotEmpty()) "HTTP $code: $preview" else "HTTP $code"
        }
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        sendWithResult(item) { result -> callback?.invoke(result is OutputResult.Success) }
    }

    internal fun sendWithResult(item: QueueItem, callback: ((OutputResult) -> Unit)?): Job {
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        fun deliverOnce(result: OutputResult) {
            if (delivered.compareAndSet(false, true)) {
                callback?.invoke(result)
            }
        }
        val job =
            scope.launch {
                var attempt = 0
                val fromQueue = item.metadata["_inQueue"] == "true"
                val maxAttempts = if (fromQueue) 1 else (config.retry?.maxAttempts ?: 1).coerceAtLeast(1)
                var lastFailure = OutputResult.Failure("Unknown error")

                if (LogManager.isDebugEnabled()) {
                    LogManager.logDebug("HTTP", "send() - name=$name, ${config.method} ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(config.url)}, dataLen=${item.data.size}, maxAttempts=$maxAttempts")
                }

                while (attempt < maxAttempts) {
                    try {
                        when (val result = doSend(item)) {
                            is OutputResult.Success -> {
                                LogManager.logDebug("HTTP", "HTTP output $name succeeded (${result.responseCode})")
                                deliverOnce(result)
                                return@launch
                            }
                            is OutputResult.Unavailable -> {
                                LogManager.logDebug("HTTP", "HTTP output $name skipped: network conditions not met")
                                deliverOnce(result)
                                return@launch
                            }
                            is OutputResult.Failure -> {
                                lastFailure = result
                                if (!result.retryable) {
                                    LogManager.logError("HTTP", "HTTP output $name non-retryable failure: ${result.error}")
                                    deliverOnce(result)
                                    return@launch
                                }
                                LogManager.logWarn("HTTP", "HTTP output $name failed: ${result.error}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastFailure = OutputResult.Failure(e.message ?: "Unknown error", e, retryable = isRetryableException(e))
                        LogManager.logError("HTTP", "HTTP output $name error: ${e.message}")
                        if (!lastFailure.retryable) {
                            deliverOnce(lastFailure)
                            return@launch
                        }
                    }

                    attempt++
                    if (attempt < maxAttempts) {
                        val baseInterval = config.retry?.interval?.millis ?: 1000L
                        val retryDelayMs =
                            info.loveyu.mfca.output.applyRetryJitterMs(
                                computeRetryDelayMs(baseInterval, attempt),
                            )
                        if (LogManager.isDebugEnabled()) {
                            LogManager.logDebug("HTTP", "[$name] Retry $attempt/$maxAttempts after ${retryDelayMs}ms")
                        }
                        delay(retryDelayMs)
                    }
                }

                if (fromQueue) {
                    LogManager.logDebug("HTTP", "HTTP output $name queue attempt failed, delegating retry to queue")
                } else {
                    LogManager.logError("HTTP", "HTTP output $name exhausted all $maxAttempts attempts")
                }
                handleOnFailureQueue(item)
                deliverOnce(lastFailure)
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                deliverOnce(
                    OutputResult.Failure(
                        "Output cancelled: ${cause.message ?: cause::class.java.simpleName}",
                        cause as? Exception,
                    ),
                )
            }
        }
        return job
    }

    private fun handleOnFailureQueue(item: QueueItem) {
        // If item is being processed by the queue layer, skip — retry is handled by the queue
        if (item.metadata["_inQueue"] == "true" || item.isDeadLetter) return
        val queueRef = config.onFailureQueue ?: return

        val failItem = item.copy(
            metadata = item.metadata + mapOf(
                "outputName" to name,
                "failedAt" to System.currentTimeMillis().toString()
            ),
            retryCount = 0,
            nextAttemptAt = System.currentTimeMillis() + queueRef.delay.millis
        )

        val queue = QueueManager.getQueue(queueRef.name)
        val queued = queue?.enqueue(failItem) ?: run {
            LogManager.logWarn("HTTP", "[$name] onFailureQueue not found: ${queueRef.name}")
            false
        }

        if (queued) {
            LogManager.logDebug("HTTP", "[$name] Queued failed item to onFailureQueue=${queueRef.name}")
        } else {
            LogManager.logWarn("HTTP", "[$name] Failed to enqueue item to onFailureQueue: ${queueRef.name}")
        }
    }


    private suspend fun awaitCall(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { _, value, _ -> runCatching { value.close() } }
                        } else {
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    private suspend fun doSend(item: QueueItem): OutputResult {
        if (!isAvailable()) {
            LogManager.logDebug("HTTP", "[$name] Skipping: network conditions not met")
            return OutputResult.Unavailable
        }
        return try {
            val prepared = prepareRequest(item)
            val body =
                if (allowsRequestBody(prepared.method)) {
                    prepared.body.toRequestBody(prepared.contentType.toMediaType())
                } else {
                    null
                }
            val request = Request.Builder()
                .url(prepared.url)
                .apply {
                    prepared.headers.forEach { (key, value) ->
                        header(key, value)
                    }
                }
                .method(prepared.method, body)
                .build()

            // 使用 OkHttp 异步 enqueue 享受 Dispatcher.maxRequestsPerHost 控流，避免同步 execute 占满 Dispatchers.IO
            val call = client.newCall(request)
            awaitCall(call).use { response ->
                val responseCode = response.code
                if (responseCode !in 200..299) {
                    val errBody =
                        runCatching {
                            response.body?.byteStream()?.use { stream ->
                                info.loveyu.mfca.tools.NetProxyResolver.readCappedBytes(stream, 8 * 1024)
                                    .first
                                    .toString(Charsets.UTF_8)
                            }
                        }.getOrNull()
                    return OutputResult.Failure(
                        error = formatHttpError(responseCode, errBody),
                        retryable = isRetryableHttpStatus(responseCode),
                    )
                }
                val successExpr = config.successExpr?.takeIf { it.isNotBlank() }
                if (successExpr != null) {
                    val (respBytes, truncated) =
                        response.body?.byteStream()?.use { stream ->
                            info.loveyu.mfca.tools.NetProxyResolver.readCappedBytes(stream, 4 * 1024 * 1024)
                        } ?: (ByteArray(0) to false)
                    if (truncated) {
                        return OutputResult.Failure("HTTP $responseCode response body exceeded 4MB limit")
                    }
                    val respHeaders =
                        response.headers.names().associateWith { h -> response.headers[h] ?: "" }
                    if (!verifyResponseSuccess(successExpr, respBytes, respHeaders)) {
                        val preview = String(respBytes, Charsets.UTF_8).take(200)
                        return OutputResult.Failure("HTTP $responseCode response check failed: $preview")
                    }
                }
                OutputResult.Success(responseCode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (coroutineContext[Job]?.isCancelled == true) {
                throw CancellationException("HTTP output cancelled", e)
            }
            OutputResult.Failure(e.message ?: "Unknown error", e, retryable = isRetryableException(e))
        }
    }

    internal fun prepareRequest(item: QueueItem): PreparedRequest {
        val method = config.method.uppercase()

        // Collect header keys explicitly set by this output's format steps
        val configuredHeaderKeys = buildSet<String> {
            config.effectiveFormatSteps?.forEach { step ->
                val target = step.target ?: return@forEach
                if (target.startsWith("\$header.", ignoreCase = true)) {
                    add(target.removePrefix("\$header.").lowercase())
                }
            }
        }

        // Only forward content-type from the incoming message, plus headers explicitly
        // defined in the output config. All other input headers (remote-addr, host,
        // X-Matched-Path, etc.) are internal routing metadata and must not be forwarded.
        val filteredHeaders = linkedMapOf<String, String>()
        item.headers.forEach { (k, v) ->
            val lower = k.lowercase()
            if (lower == "content-type" || lower in configuredHeaderKeys) {
                filteredHeaders[k] = v
            }
        }

        val contentType =
            removeHeaderIgnoreCase(filteredHeaders, "content-type") ?: "application/octet-stream"
        removeHeaderIgnoreCase(filteredHeaders, "content-length")
        val resolvedUrl = resolveUrl(item)
        return PreparedRequest(
            url = resolvedUrl,
            method = method,
            body = item.data,
            contentType = contentType,
            headers = filteredHeaders
        )
    }

    internal fun resolveUrl(item: QueueItem): String {
        val rawUrl = config.url
        if (!rawUrl.contains('{')) return rawUrl
        val json =
            try {
                val str = String(item.data, Charsets.UTF_8).trim()
                if (str.startsWith("{")) JSONObject(str) else null
            } catch (_: Exception) {
                null
            }
        val rendered =
            expressionEngine.evaluateFormatTemplate(
                template = rawUrl,
                data = item.data,
                preParsedJson = json,
                headers = item.headers,
                context = item.metadata,
            )
        return String(rendered, Charsets.UTF_8)
    }

    internal fun verifyResponseSuccess(
        successExpr: String,
        responseBytes: ByteArray,
        responseHeaders: Map<String, String> = emptyMap(),
    ): Boolean {
        val json =
            try {
                val str = String(responseBytes, Charsets.UTF_8).trim()
                if (str.startsWith("{")) JSONObject(str) else null
            } catch (_: Exception) {
                null
            }
        return expressionEngine.executeTwoPhaseFilter(
            expression = successExpr,
            preParsedJson = json,
            data = responseBytes,
            headers = responseHeaders,
        )
    }

    private fun allowsRequestBody(method: String): Boolean = method != "GET" && method != "HEAD"

    private fun removeHeaderIgnoreCase(headers: MutableMap<String, String>, name: String): String? {
        val matchedKey = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return null
        return headers.remove(matchedKey)
    }

    override fun isAvailable(): Boolean {
        val ctx = context ?: return true
        return NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)
    }

    override fun unavailableReason(): String? {
        val ctx = context ?: return null
        val eval = NetworkChecker.getEnableReason(ctx, config.whenCondition, config.deny)
        return if (eval.enabled) null else "output 网络条件不满足: ${eval.reason ?: "disabled"}"
    }

    override fun shutdown() {
        scope.cancel()
    }
}

internal data class PreparedRequest(
    val url: String,
    val method: String,
    val body: ByteArray,
    val contentType: String,
    val headers: Map<String, String>
)

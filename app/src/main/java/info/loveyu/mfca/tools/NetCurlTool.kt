package info.loveyu.mfca.tools

import okhttp3.Call
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal data class CurlRequest(
    val url: String,
    val method: String = "GET",
    val headersText: String = "",
    val bodyText: String = "",
    val followRedirects: Boolean = true,
    val insecureSsl: Boolean = false,
    val timeoutMs: Long = 15_000L,
    val proxyConfig: NetProxyConfig = NetProxyConfig(),
)

internal data class CurlResponse(
    val url: String,
    val protocol: String,
    val code: Int,
    val message: String,
    val elapsedMs: Long,
    val proxySummary: String?,
    val headers: List<Pair<String, String>>,
    val body: String,
    val truncated: Boolean,
    val bodyBytes: Long,
)

/** curl 风格 HTTP/HTTPS 调试请求工具（基于 OkHttp，支持 HTTP/SOCKS5 代理）。 */
internal object NetCurlTool {
    val METHODS = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
    private const val MAX_BODY_BYTES = 128 * 1024

    fun execute(req: CurlRequest, onCallCreated: ((Call) -> Unit)? = null): Result<CurlResponse> = runCatching {
        val rawUrl = req.url.trim()
        require(rawUrl.isNotEmpty()) { "请输入请求 URL" }
        val normalizedUrl =
            if (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                rawUrl
            } else {
                "https://$rawUrl"
            }
        val method = req.method.uppercase().ifBlank { "GET" }
        val proxy = NetProxyResolver.resolve(req.proxyConfig).getOrThrow()
        val client =
            NetProxyResolver.buildOkHttpClient(
                proxy = proxy,
                timeoutMs = req.timeoutMs,
                followRedirects = req.followRedirects,
                insecureSsl = req.insecureSsl,
            )

        val headersBuilder = Headers.Builder()
        req.headersText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    if (key.isNotEmpty()) headersBuilder.add(key, value)
                }
            }
        val headers = headersBuilder.build()
        val needsBody = method in setOf("POST", "PUT", "PATCH")
        val contentType = headers["Content-Type"] ?: "application/json; charset=utf-8"
        val body =
            when {
                needsBody -> req.bodyText.toRequestBody(contentType.toMediaTypeOrNull())
                method == "DELETE" && req.bodyText.isNotBlank() ->
                    req.bodyText.toRequestBody(contentType.toMediaTypeOrNull())
                else -> null
            }

        val okReq =
            Request.Builder()
                .url(normalizedUrl)
                .headers(headers)
                .method(method, body)
                .build()

        val startNs = System.nanoTime()
        val call = client.newCall(okReq)
        onCallCreated?.invoke(call)
        call.execute().use { resp ->
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val respHeaders = (0 until resp.headers.size).map { i -> resp.headers.name(i) to resp.headers.value(i) }
            val respBody = resp.body
            val contentLength = respBody?.contentLength() ?: 0L
            val (displayBytes, truncated) =
                if (respBody != null) {
                    NetProxyResolver.readCappedBytes(respBody.byteStream(), MAX_BODY_BYTES)
                } else {
                    ByteArray(0) to false
                }
            val bodyText =
                if (method == "HEAD") {
                    ""
                } else {
                    String(displayBytes, Charsets.UTF_8)
                }
            CurlResponse(
                url = resp.request.url.toString(),
                protocol = resp.protocol.toString().uppercase(),
                code = resp.code,
                message = resp.message,
                elapsedMs = elapsedMs,
                proxySummary = proxy?.summary(),
                headers = respHeaders,
                body = bodyText,
                truncated = truncated,
                bodyBytes = if (contentLength >= 0) contentLength else displayBytes.size.toLong(),
            )
        }
    }
}

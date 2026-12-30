package info.loveyu.mfca.output.http

import info.loveyu.mfca.util.LogManager
import okhttp3.Interceptor
import okhttp3.Response

/**
 * OkHttp 网络拦截器：在 Debug 模式下打印完整请求和响应信息。
 * 使用 addNetworkInterceptor 可以捕获 OkHttp 最终发出的原始 header，
 * 包括自动添加的 Host、User-Agent、Content-Length、Accept-Encoding 等默认值。
 */
internal class OkHttpLoggingInterceptor(private val outputName: String) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!LogManager.isDebugEnabled()) return chain.proceed(chain.request())

        val request = chain.request()

        // 仅在请求体 <= 64KB 时记录预览，避免 DEBUG 下发送大图时无界 writeTo(buffer) 导致 OOM
        val reqBodyStr =
            request.body?.let { body ->
                val len = runCatching { body.contentLength() }.getOrDefault(-1L)
                if (len < 0L || len > 64 * 1024L) {
                    "(${if (len >= 0) "${len}B" else "stream"} body omitted)"
                } else {
                    val buffer = okio.Buffer()
                    body.writeTo(buffer)
                    buffer.readUtf8().take(500).let { s ->
                        if (len > 500) "$s…(${len}B)" else s
                    }
                }
            } ?: "(no body)"

        LogManager.logDebug(
            "OKHTTP",
            "[$outputName] --> ${request.method} ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(request.url.toString())}\n" +
                "Headers: ${info.loveyu.mfca.util.SensitiveRedactor.redactHeadersMultimap(request.headers.toMultimap())}\n" +
                "Body: $reqBodyStr",
        )

        val response = chain.proceed(request)

        // 仅在 DEBUG 且有限字节窗口内窥视响应，避免 source.request(Long.MAX_VALUE) + 全量解压触发 OOM
        val respBody = response.body
        val respBodyStr =
            if (respBody != null) {
                val contentEncoding = response.header("Content-Encoding")
                when {
                    contentEncoding.equals("gzip", ignoreCase = true) ||
                        contentEncoding.equals("deflate", ignoreCase = true) ||
                        contentEncoding.equals("br", ignoreCase = true) -> {
                        "($contentEncoding encoded, contentLength=${respBody.contentLength()}B)"
                    }
                    else -> {
                        runCatching {
                            response.peekBody(4096L).string().take(500)
                        }.getOrDefault("(preview unavailable)")
                    }
                }
            } else {
                "(no body)"
            }

        LogManager.logDebug(
            "OKHTTP",
            "[$outputName] <-- ${response.code} ${response.message} ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(request.url.toString())}\n" +
                "Headers: ${info.loveyu.mfca.util.SensitiveRedactor.redactHeadersMultimap(response.headers.toMultimap())}\n" +
                "Body: $respBodyStr",
        )

        return response
    }
}

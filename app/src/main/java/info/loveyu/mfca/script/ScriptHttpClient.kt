package info.loveyu.mfca.script

import android.annotation.SuppressLint
import info.loveyu.mfca.util.network.WifiEventMonitor
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Proxy
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 脚本 HTTP 请求客户端（复用项目 OkHttp）。
 *
 * 支持按 `networkHandle` 将连接绑定到特定 WiFi `Network`（未认证 WiFi 探测/登录核心能力），
 * 并支持控制超时、`followRedirects`（探测 302 跳转）与 `insecureSsl`。
 */
internal object ScriptHttpClient {
    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024 // 2MB 上限，防止大响应体 OOM

    // 派生自 HttpOutput 共享连接池与 Dispatcher，避免额外常驻独立 OkHttp 线程池
    private val baseClient: OkHttpClient by lazy {
        info.loveyu.mfca.output.http.HttpOutput.newSharedClientBuilder().build()
    }

    /** 执行请求并返回 JSON 字符串：`{ ok, status, url, body, headers, error? }`。 */
    fun request(
        optionsJson: String,
        fallbackNetworkHandle: Long? = null,
        maxTimeoutMs: Long? = null,
        onCallCreated: ((Call) -> (() -> Unit))? = null,
    ): String =
        try {
            val opts = JSONObject(optionsJson)
            val url = opts.getString("url")
            val method = opts.optString("method", "GET").uppercase()
            val body = if (opts.has("body") && !opts.isNull("body")) opts.optString("body") else null
            val contentType = opts.optString("contentType", "application/json; charset=utf-8")
            val requestedTimeoutMs = opts.optLong("timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(500L, 60_000L)
            val timeoutMs =
                if (maxTimeoutMs != null) {
                    if (maxTimeoutMs <= 0L) {
                        return errorJson("script timeout exceeded")
                    }
                    requestedTimeoutMs.coerceAtMost(maxTimeoutMs).coerceAtLeast(1L)
                } else {
                    requestedTimeoutMs
                }
            val followRedirects = opts.optBoolean("followRedirects", true)
            val insecureSsl = opts.optBoolean("insecureSsl", false)
            val networkHandle =
                if (opts.has("networkHandle") && !opts.isNull("networkHandle")) {
                    opts.optLong("networkHandle")
                } else {
                    fallbackNetworkHandle
                }

            val clientBuilder =
                baseClient
                    .newBuilder()
                    .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .followRedirects(followRedirects)
                    .followSslRedirects(followRedirects)

            if (networkHandle != null) {
                val net =
                    WifiEventMonitor.getNetwork(networkHandle)
                        ?: return errorJson("networkHandle unavailable")
                // 绑定特定网卡时禁止走系统代理，防止 Portal 认证等请求被系统代理劫持
                clientBuilder.proxy(Proxy.NO_PROXY)
                clientBuilder.socketFactory(net.socketFactory)
                clientBuilder.dns { host -> net.getAllByName(host).toList() }
            }

            if (insecureSsl) {
                applyInsecureSsl(clientBuilder)
            }

            val reqBuilder = Request.Builder().url(url)
            opts.optJSONObject("headers")?.let { headers ->
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    reqBuilder.header(k, headers.optString(k))
                }
            }

            val reqBody =
                when (method) {
                    "GET", "HEAD" -> null
                    else -> (body ?: "").toRequestBody(contentType.toMediaTypeOrNull())
                }
            reqBuilder.method(method, reqBody)

            val call = clientBuilder.build().newCall(reqBuilder.build())
            val unregister = onCallCreated?.invoke(call)
            try {
                call.execute().use { resp ->
                    val respHeaders = JSONObject()
                    resp.headers.names().forEach { name ->
                        val values = resp.headers.values(name)
                        val joined =
                            when {
                                values.isEmpty() -> ""
                                values.size == 1 -> values[0]
                                name.equals("set-cookie", ignoreCase = true) -> values.joinToString("\n")
                                else -> values.joinToString(", ")
                            }
                        respHeaders.put(name, joined)
                    }
                    val (bodyText, truncated) = readBodyLimited(resp.body)
                    JSONObject()
                        .apply {
                            put("ok", resp.isSuccessful)
                            put("status", resp.code)
                            put("url", resp.request.url.toString())
                            put("headers", respHeaders)
                            put("body", bodyText)
                            if (truncated) put("truncated", true)
                        }.toString()
                }
            } finally {
                unregister?.invoke()
            }
        } catch (e: Exception) {
            errorJson(e.message ?: e.javaClass.simpleName)
        }

    private fun errorJson(error: String): String =
        JSONObject()
            .apply {
                put("ok", false)
                put("status", 0)
                put("body", "")
                put("error", error)
            }.toString()

    private fun readBodyLimited(body: okhttp3.ResponseBody?): Pair<String, Boolean> {
        if (body == null) return "" to false
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        var truncated = false
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                val remaining = MAX_RESPONSE_BYTES - total
                if (read <= remaining) {
                    out.write(buffer, 0, read)
                    total += read
                } else {
                    if (remaining > 0) {
                        out.write(buffer, 0, remaining)
                        total += remaining
                    }
                    truncated = true
                    break
                }
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return String(out.toByteArray(), charset) to truncated
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun applyInsecureSsl(builder: OkHttpClient.Builder) {
        val trustAll =
            object : X509TrustManager {
                override fun checkClientTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                ) = Unit

                override fun checkServerTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                ) = Unit

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, trustAll)
        builder.hostnameVerifier { _, _ -> true }
    }
}

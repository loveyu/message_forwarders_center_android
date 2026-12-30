package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.syncthing.SyncthingConfigHelper
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.MonotonicClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Syncthing 本地 Web GUI 反向代理与一次性短效票据存储。
 */
internal class DebugApiSyncthingWebProxy(
    private val context: Context,
) {
    companion object {
        private const val MAX_PROXY_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_UPSTREAM_RESPONSE_BYTES = 16 * 1024 * 1024

        internal fun toNanoStatus(code: Int, message: String?): Response.IStatus =
            Status.lookup(code)
                ?: object : Response.IStatus {
                    override fun getDescription(): String =
                        "$code ${message?.takeIf { it.isNotBlank() } ?: "Upstream"}"

                    override fun getRequestStatus(): Int = code
                }

        internal fun isSameOriginRequest(headers: Map<String, String>): Boolean {
            val rawHost = headers["host"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
            val (hostName, hostPort) = parseHostHeader(rawHost) ?: return false
            val origin = headers["origin"]?.trim()?.takeIf { it.isNotEmpty() }
            val referer = headers["referer"]?.trim()?.takeIf { it.isNotEmpty() }
            val source = origin ?: referer ?: return false
            val parsed = runCatching { URI(source) }.getOrNull() ?: return false
            val srcHost = parsed.host?.lowercase() ?: return false
            val defaultPort = if (parsed.scheme.equals("https", ignoreCase = true)) 443 else 80
            val srcPort = if (parsed.port > 0) parsed.port else defaultPort
            val expectedPort = hostPort ?: defaultPort
            return srcHost == hostName && srcPort == expectedPort
        }

        internal fun buildUpstreamUrl(guiPort: Int, subPath: String, queryStr: String): HttpUrl {
            val builder = HttpUrl.Builder().scheme("http").host("127.0.0.1").port(guiPort)
            val normalized = subPath.ifEmpty { "/" }
            val trimmedStart = normalized.trimStart('/')
            if (trimmedStart.isNotEmpty()) {
                val hasTrailingSlash = normalized.endsWith("/")
                val segments = trimmedStart.trimEnd('/').split('/').filter { it.isNotEmpty() }
                segments.forEach { seg -> builder.addPathSegment(seg) }
                if (hasTrailingSlash) builder.addPathSegment("")
            }
            if (queryStr.isNotEmpty()) {
                builder.encodedQuery(queryStr)
            }
            return builder.build()
        }

        /**
         * 构造 303 重定向的规范 ASCII Location：拒绝控制字符防止响应头注入，并对 NanoHTTPD 已解码路径重新按段编码。
         */
        internal fun buildRedirectLocation(rawUri: String, queryStr: String): String? {
            if (containsHeaderControlChars(rawUri) || containsHeaderControlChars(queryStr)) {
                return null
            }
            val prefix = DebugApiSyncthingHandlers.UI_PROXY_PREFIX
            val subPath =
                if (rawUri == prefix) {
                    "/"
                } else {
                    rawUri.removePrefix(prefix).ifEmpty { "/" }
                }
            val encodedSub = buildUpstreamUrl(18384, subPath, "").encodedPath
            val baseTarget = "$prefix$encodedSub"
            return if (queryStr.isNotEmpty()) "$baseTarget?$queryStr" else baseTarget
        }

        private fun containsHeaderControlChars(value: String): Boolean =
            value.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

        private fun parseHostHeader(rawHost: String): Pair<String, Int?>? {
            if (rawHost.startsWith("[")) {
                val closeIdx = rawHost.indexOf(']')
                if (closeIdx <= 1) return null
                val hostPart = rawHost.substring(0, closeIdx + 1)
                val rest = rawHost.substring(closeIdx + 1)
                if (rest.isEmpty()) return hostPart to null
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return hostPart to port
            }
            val firstColon = rawHost.indexOf(':')
            if (firstColon < 0) return rawHost to null
            if (rawHost.indexOf(':', firstColon + 1) >= 0) return null
            val hostPart = rawHost.substring(0, firstColon).takeIf { it.isNotEmpty() } ?: return null
            val port = rawHost.substring(firstColon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return hostPart to port
        }
    }

    private class ChunkedNotSupportedException : IllegalArgumentException("不支持 Transfer-Encoding: chunked，请提供 Content-Length")

    private class PayloadLimitExceededException(message: String) : IllegalArgumentException(message)

    // 派生自 SyncthingRestClient 共享连接池与 Dispatcher，避免每次重启 DebugApiServer 泄漏独立 OkHttp 线程池
    private val proxyClient: OkHttpClient by lazy {
        info.loveyu.mfca.syncthing.SyncthingRestClient.client
            .newBuilder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            // Syncthing /rest/events 默认 60s 长轮询，读超时需高于 60s 避免边界碰撞误报 503
            .readTimeout(75, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    fun handleProxyWebGui(
        session: IHTTPSession,
        uiCookieToken: String,
        ticketConsumed: Boolean,
        authorizedByCookieOnly: Boolean = false,
    ): Response {
        val prefix = DebugApiSyncthingHandlers.UI_PROXY_PREFIX
        val cookieName = DebugApiSyncthingHandlers.UI_COOKIE_NAME
        val rawUri = session.uri ?: prefix
        // NanoHTTPD 2.3.1 Keep-Alive 复用连接时无 query 请求可能残留旧 queryParameterString，用重建的 parameters 判空防护
        val queryStr = if (session.parameters.isNullOrEmpty()) "" else stripTicketFromQuery(session.queryParameterString)
        if (session.method == Method.GET && (rawUri == prefix || ticketConsumed)) {
            val targetLocation =
                buildRedirectLocation(rawUri, queryStr)
                    ?: return NanoHTTPD.newFixedLengthResponse(
                        Status.BAD_REQUEST,
                        "text/plain; charset=utf-8",
                        "非法重定向路径",
                    ).apply { addHeader("Connection", "close") }
            return NanoHTTPD.newFixedLengthResponse(Status.REDIRECT_SEE_OTHER, "text/plain; charset=utf-8", "").apply {
                addHeader("Location", targetLocation)
                addHeader("Cache-Control", "no-store")
                addHeader(
                    "Set-Cookie",
                    "$cookieName=$uiCookieToken; Path=$prefix/; HttpOnly; SameSite=Strict",
                )
            }
        }

        val isWriteMethod = session.method in setOf(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)
        if (authorizedByCookieOnly && isWriteMethod && !isSameOriginRequest(session.headers)) {
            return NanoHTTPD.newFixedLengthResponse(
                Status.FORBIDDEN,
                "text/plain; charset=utf-8",
                "拒绝跨源写请求（Origin/Referer 与当前 Host 不一致）",
            ).apply { addHeader("Connection", "close") }
        }

        val subPath = rawUri.removePrefix(prefix).ifEmpty { "/" }
        val guiPort = SyncthingPluginManager.runningGuiPort(context)
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val targetUrl = buildUpstreamUrl(guiPort, subPath, queryStr)

        val reqBuilder = Request.Builder().url(targetUrl).header("X-API-Key", apiKey)
        session.headers.forEach { (k, v) ->
            val lower = k.lowercase()
            if (lower in setOf(
                    "host",
                    "authorization",
                    "x-debug-token",
                    "x-api-key",
                    "origin",
                    "referer",
                    "connection",
                    "content-length",
                    "accept-encoding",
                    "transfer-encoding",
                )
            ) {
                return@forEach
            }
            if (lower == "cookie") {
                val filtered =
                    v.split(";")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("$cookieName=") }
                        .joinToString("; ")
                if (filtered.isNotEmpty()) reqBuilder.header("Cookie", filtered)
                return@forEach
            }
            reqBuilder.header(k, v)
        }

        val reqBody =
            if (isWriteMethod) {
                val bytes =
                    try {
                        readBoundedBody(session)
                    } catch (e: ChunkedNotSupportedException) {
                        return NanoHTTPD.newFixedLengthResponse(Status.LENGTH_REQUIRED, "text/plain; charset=utf-8", e.message ?: "length required")
                            .apply { addHeader("Connection", "close") }
                    } catch (e: PayloadLimitExceededException) {
                        return NanoHTTPD.newFixedLengthResponse(Status.PAYLOAD_TOO_LARGE, "text/plain; charset=utf-8", e.message ?: "payload too large")
                            .apply { addHeader("Connection", "close") }
                    } catch (e: IOException) {
                        return NanoHTTPD.newFixedLengthResponse(Status.BAD_REQUEST, "text/plain; charset=utf-8", "读取代理请求体超时或中断: ${e.message}")
                            .apply { addHeader("Connection", "close") }
                    } catch (e: IllegalArgumentException) {
                        return NanoHTTPD.newFixedLengthResponse(Status.BAD_REQUEST, "text/plain; charset=utf-8", e.message ?: "bad request")
                            .apply { addHeader("Connection", "close") }
                    }
                val contentType = session.headers["content-type"]?.toMediaTypeOrNull()
                bytes.toRequestBody(contentType)
            } else {
                null
            }
        reqBuilder.method(session.method.name, reqBody)

        return try {
            proxyClient.newCall(reqBuilder.build()).execute().use { upstream ->
                val respBytes = readBoundedUpstream(upstream.body.byteStream())
                val mime = upstream.header("Content-Type") ?: "application/octet-stream"
                val status = toNanoStatus(upstream.code, upstream.message)
                NanoHTTPD.newFixedLengthResponse(
                    status,
                    mime,
                    ByteArrayInputStream(respBytes),
                    respBytes.size.toLong(),
                ).apply {
                    upstream.headers.forEach { (name, value) ->
                        val lower = name.lowercase()
                        if (lower !in setOf("transfer-encoding", "connection", "content-length", "content-type")) {
                            val rewritten =
                                if (lower == "location" && value.startsWith("/") && !value.startsWith("//") && !value.startsWith("$prefix/")) {
                                    "$prefix$value"
                                } else {
                                    value
                                }
                            addHeader(name, rewritten)
                        }
                    }
                }
            }
        } catch (e: PayloadLimitExceededException) {
            NanoHTTPD.newFixedLengthResponse(Status.PAYLOAD_TOO_LARGE, "text/plain; charset=utf-8", e.message ?: "upstream response too large")
        } catch (e: Exception) {
            NanoHTTPD.newFixedLengthResponse(
                Status.SERVICE_UNAVAILABLE,
                "text/plain; charset=utf-8",
                "Syncthing Web GUI 不可达 (127.0.0.1:$guiPort): ${e.message}",
            )
        }
    }

    private fun readBoundedBody(session: IHTTPSession): ByteArray {
        val te = session.headers["transfer-encoding"]?.lowercase().orEmpty()
        if (te.contains("chunked")) {
            throw ChunkedNotSupportedException()
        }
        val rawLen = session.headers["content-length"]?.trim()
        val lenLong =
            if (rawLen.isNullOrEmpty()) {
                0L
            } else {
                rawLen.toLongOrNull()?.takeIf { it >= 0L }
                    ?: throw IllegalArgumentException("无效的 Content-Length: $rawLen")
            }
        if (lenLong == 0L) return ByteArray(0)
        if (lenLong > MAX_PROXY_BODY_BYTES.toLong()) {
            throw PayloadLimitExceededException("代理请求体超过 16MB 限制")
        }
        val len = lenLong.toInt()
        val input = session.inputStream
        val out = ByteArrayOutputStream(len.coerceAtMost(65_536))
        val buf = ByteArray(8192)
        var remaining = len
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        if (remaining > 0) {
            throw IllegalArgumentException("代理请求体未完整传输（缺少 $remaining 字节）")
        }
        return out.toByteArray()
    }

    private fun readBoundedUpstream(stream: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > MAX_UPSTREAM_RESPONSE_BYTES) {
                throw PayloadLimitExceededException("上游 Web GUI 响应超过 16MB 限制")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun stripTicketFromQuery(rawQuery: String?): String {
        if (rawQuery.isNullOrBlank()) return ""
        return rawQuery.split("&")
            .filter { it.isNotBlank() && !it.startsWith("ticket=", ignoreCase = true) }
            .joinToString("&")
    }
}

/** 一次性短效 Web GUI 票据存储（默认使用单调时钟防系统时间回拨影响 TTL）。 */
internal class SyncthingUiTicketStore(
    private val ttlMs: Long = DebugApiSyncthingHandlers.UI_TICKET_TTL_MS,
    private val maxActive: Int = 16,
) {
    private val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val random = SecureRandom()
    private val lock = Any()
    private val tickets = LinkedHashMap<String, Long>()

    fun issue(nowMs: Long = MonotonicClock.elapsedRealtimeMs()): String {
        val token = buildString(32) { repeat(32) { append(alphabet[random.nextInt(alphabet.length)]) } }
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            while (tickets.size >= maxActive) {
                val eldest = tickets.keys.firstOrNull() ?: break
                tickets.remove(eldest)
            }
            tickets[token] = nowMs + ttlMs
        }
        return token
    }

    fun consume(ticket: String?, nowMs: Long = MonotonicClock.elapsedRealtimeMs()): Boolean {
        val trimmed = ticket?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val exp = tickets.remove(trimmed) ?: return false
            return exp >= nowMs
        }
    }

    fun clear() {
        synchronized(lock) {
            tickets.clear()
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = tickets.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value < nowMs) iter.remove()
        }
    }
}

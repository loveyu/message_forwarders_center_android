package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.syncthing.SyncthingBackupManager
import info.loveyu.mfca.syncthing.SyncthingConfigHelper
import info.loveyu.mfca.syncthing.SyncthingControlMode
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.StoragePathResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 远程调试 API：Syncthing 插件状态、启停/热更新、数据导出导入以及本地 Web GUI 反向代理。
 */
internal class DebugApiSyncthingHandlers(
    private val context: Context,
) {
    companion object {
        const val UI_PROXY_PREFIX = "/api/debug/syncthing-ui"
        const val UI_COOKIE_NAME = "fg_syncthing_token"
        private const val UI_COOKIE_HMAC_SCOPE = "flowgate:syncthing-ui-cookie:v1"
        private const val MAX_PROXY_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_UPSTREAM_RESPONSE_BYTES = 16 * 1024 * 1024
        internal const val UI_TICKET_TTL_MS = 30_000L

        /** 基于主调试 Token 派生仅用于 Syncthing Web GUI 代理的 Cookie 令牌，避免在代理 Cookie 中暴露全权限主 Token。 */
        internal fun deriveUiCookieToken(authToken: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(authToken.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val bytes = mac.doFinal(UI_COOKIE_HMAC_SCOPE.toByteArray(Charsets.UTF_8))
            return buildString(bytes.size * 2) {
                for (b in bytes) append(String.format("%02x", b))
            }
        }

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
            val trimmedStart = normalized.removePrefix("/")
            if (trimmedStart.isNotEmpty()) {
                val hasTrailingSlash = normalized.endsWith("/")
                val segments = trimmedStart.removeSuffix("/").split('/')
                segments.forEach { seg -> builder.addPathSegment(seg) }
                if (hasTrailingSlash) builder.addPathSegment("")
            }
            if (queryStr.isNotEmpty()) {
                builder.encodedQuery(queryStr)
            }
            return builder.build()
        }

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

    private val ticketStore = SyncthingUiTicketStore()

    private val proxyClient: OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            // Syncthing /rest/events 默认 60s 长轮询，读超时需高于 60s 避免边界碰撞误报 503
            .readTimeout(75, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

    fun handleStatus(query: Map<String, String>): ApiResult {
        val includeRest = query["detail"]?.lowercase() != "false"
        val status = SyncthingPluginManager.getStatus(context, includeRestSummary = includeRest)
        return ApiResult.ok(status.toJsonObject())
    }

    fun handleLogs(query: Map<String, String>): ApiResult {
        val lines = query["lines"]?.toIntOrNull()?.coerceIn(10, 2000) ?: 200
        val text = SyncthingPluginManager.readRecentLogs(context, lines)
        return ApiResult.ok(
            JSONObject().apply {
                put("logFile", SyncthingPaths.logFile(context).absolutePath)
                put("lines", lines)
                put("content", text)
            },
        )
    }

    /** 签发短效一次性 Web GUI 跳转票据（30s 有效、用后即焚），避免在 URL Query 中暴露长效主调试 Token。 */
    fun handleIssueUiTicket(): ApiResult {
        val ticket = ticketStore.issue()
        return ApiResult.ok(
            JSONObject().apply {
                put("ticket", ticket)
                put("expiresInSec", UI_TICKET_TTL_MS / 1000L)
                put("url", "$UI_PROXY_PREFIX/?ticket=$ticket")
            },
        )
    }

    internal fun consumeUiTicket(ticket: String?): Boolean = ticketStore.consume(ticket)

    /** 主调试 Token 重置时清空全部未消费短效票据，防止旧票据换取新会话 Cookie。 */
    internal fun clearUiTickets() = ticketStore.clear()

    fun handleAction(body: String): ApiResult {
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val action = json.optString("action").trim().lowercase()
        val result: Result<Any> =
            when (action) {
                "start" ->
                    SyncthingPluginManager.start(
                        context,
                        updateModeToManual = json.optBoolean("manual", true),
                    )
                "stop" ->
                    SyncthingPluginManager.stopAndWait(
                        context,
                        updateModeToManual = json.optBoolean("manual", true),
                    )
                "restart" -> SyncthingPluginManager.restart(context)
                "install" -> {
                    val source = json.optString("source").trim().ifEmpty { SyncthingPluginManager.activeCoreUrl() }
                    val proxy = json.optString("proxy").trim().ifEmpty { SyncthingPluginManager.activeDownloadProxy() }
                    SyncthingPluginManager.installOrUpdatePlugin(
                        context,
                        source = source,
                        proxyAddress = proxy.ifBlank { null },
                        restartIfWasRunning = json.optBoolean("restartIfWasRunning", true),
                    )
                }
                "rollback" -> SyncthingPluginManager.rollbackPlugin(context)
                "reset_index", "resetindex" ->
                    SyncthingBackupManager.resetIndexDatabase(context).map {
                        SyncthingPluginManager.getStatus(context, includeRestSummary = false)
                    }
                "set_mode", "setmode" -> {
                    val mode = SyncthingControlMode.fromKey(json.optString("mode"))
                    SyncthingPluginManager.setControlModeAndSync(context, mode)
                }
                "set_proxy", "setproxy" -> {
                    val enabled = json.optBoolean("enabled", false)
                    val debounced = json.optBoolean("debounced", false)
                    SyncthingPluginManager.setProxyEnabled(context, enabled = enabled, debounced = debounced)
                }
                "proxy_enable", "proxyenable" ->
                    SyncthingPluginManager.setProxyEnabled(
                        context,
                        enabled = true,
                        debounced = json.optBoolean("debounced", false),
                    )
                "proxy_disable", "proxydisable" ->
                    SyncthingPluginManager.setProxyEnabled(
                        context,
                        enabled = false,
                        debounced = json.optBoolean("debounced", false),
                    )
                "toggle_proxy", "toggleproxy", "proxy_toggle", "proxytoggle" ->
                    SyncthingPluginManager.toggleProxyEnabled(
                        context,
                        debounced = json.optBoolean("debounced", false),
                    )
                else -> return ApiResult.error(Status.BAD_REQUEST, "不支持的 action: $action")
            }

        return result.fold(
            onSuccess = { value ->
                val data =
                    when (value) {
                        is info.loveyu.mfca.syncthing.SyncthingStatus -> value.toJsonObject()
                        else -> SyncthingPluginManager.getStatus(context, includeRestSummary = false).toJsonObject()
                    }
                ApiResult.ok(data)
            },
            onFailure = { e -> ApiResult.error(Status.BAD_REQUEST, e.message ?: "操作失败") },
        )
    }

    /** 导出备份 ZIP（默认不加密，可选 password 加密；内部在独占锁下强制确认 Syncthing 已停止）。 */
    fun handleExport(body: String): ApiResult {
        val json = if (body.isBlank()) JSONObject() else parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val outputPath = json.optString("outputPath").trim().ifEmpty { SyncthingPaths.defaultExportPath() }
        if (outputPath.startsWith("file://", ignoreCase = true)) {
            return ApiResult.error(Status.BAD_REQUEST, "不允许使用 file:// 绝对路径，请使用 sdcard://、data:// 或 cache://")
        }
        val resolvedOutput =
            try {
                StoragePathResolver.resolveFile(context, outputPath, allowRawPath = false)
            } catch (e: Exception) {
                return ApiResult.error(Status.BAD_REQUEST, "非法导出路径: ${e.message}")
            }
        val password = json.optString("password").takeIf { it.isNotEmpty() }
        val includeIndexDb = json.optBoolean("includeIndexDb", true)
        return SyncthingBackupManager.exportBackup(context, resolvedOutput.absolutePath, password, includeIndexDb).fold(
            onSuccess = { ApiResult.ok(it.toJsonObject()) },
            onFailure = { e -> ApiResult.error(Status.BAD_REQUEST, e.message ?: "导出失败") },
        )
    }

    /** 导入备份 ZIP（兼容 syncthing-android 导出包，支持未加密与 AES-256 加密；内部在独占锁下强制确认已停止）。 */
    fun handleImport(body: String): ApiResult {
        val json = if (body.isBlank()) JSONObject() else parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val sourcePath = json.optString("sourcePath").trim().ifEmpty { SyncthingPaths.defaultImportPath() }
        if (sourcePath.startsWith("file://", ignoreCase = true)) {
            return ApiResult.error(Status.BAD_REQUEST, "不允许使用 file:// 绝对路径，请使用 sdcard://、data:// 或 cache://")
        }
        val resolvedSource =
            try {
                StoragePathResolver.resolveFile(context, sourcePath, allowRawPath = false)
            } catch (e: Exception) {
                return ApiResult.error(Status.BAD_REQUEST, "非法导入路径: ${e.message}")
            }
        val password = json.optString("password").takeIf { it.isNotEmpty() }
        val guiPort = json.optInt("guiPort", SyncthingPluginManager.activeGuiPort()).takeIf { it in 1024..65535 }
            ?: SyncthingPluginManager.activeGuiPort()
        return SyncthingBackupManager.importBackup(context, resolvedSource.absolutePath, password, guiPort).fold(
            onSuccess = { ApiResult.ok(it.toJsonObject()) },
            onFailure = { e -> ApiResult.error(Status.BAD_REQUEST, e.message ?: "导入失败") },
        )
    }

    /**
     * 透明反向代理到本机 Syncthing Web GUI (`http://127.0.0.1:<guiPort>`),
     * 仅接受 Header Token、衍生 HttpOnly Cookie 或一次性短效票据 `?ticket=` 鉴权。
     */
    fun handleProxyWebGui(
        session: IHTTPSession,
        uiCookieToken: String,
        ticketConsumed: Boolean,
        authorizedByCookieOnly: Boolean = false,
    ): Response {
        val rawUri = session.uri ?: UI_PROXY_PREFIX
        // NanoHTTPD 2.3.1 Keep-Alive 复用连接时无 query 请求可能残留旧 queryParameterString，用重建的 parameters 判空防护
        val queryStr = if (session.parameters.isNullOrEmpty()) "" else stripTicketFromQuery(session.queryParameterString)
        if (session.method == Method.GET && (rawUri == UI_PROXY_PREFIX || ticketConsumed)) {
            val baseTarget = if (rawUri == UI_PROXY_PREFIX) "$UI_PROXY_PREFIX/" else rawUri
            val targetLocation = if (queryStr.isNotEmpty()) "$baseTarget?$queryStr" else baseTarget
            return NanoHTTPD.newFixedLengthResponse(Status.REDIRECT_SEE_OTHER, "text/plain; charset=utf-8", "").apply {
                addHeader("Location", targetLocation)
                addHeader("Cache-Control", "no-store")
                addHeader(
                    "Set-Cookie",
                    "$UI_COOKIE_NAME=$uiCookieToken; Path=$UI_PROXY_PREFIX/; HttpOnly; SameSite=Strict",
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

        val subPath = rawUri.removePrefix(UI_PROXY_PREFIX).ifEmpty { "/" }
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
                        .filter { it.isNotEmpty() && !it.startsWith("$UI_COOKIE_NAME=") }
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
                                if (lower == "location" && value.startsWith("/") && !value.startsWith("//") && !value.startsWith("$UI_PROXY_PREFIX/")) {
                                    "$UI_PROXY_PREFIX$value"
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

    private fun parseJsonBody(body: String): JSONObject? =
        runCatching { JSONObject(body.trim()) }.getOrNull()
}

/** 一次性短效 Web GUI 票据存储（无 Android 依赖，便于纯 JVM 单元测试）。 */
internal class SyncthingUiTicketStore(
    private val ttlMs: Long = DebugApiSyncthingHandlers.UI_TICKET_TTL_MS,
    private val maxActive: Int = 16,
) {
    private val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val random = SecureRandom()
    private val lock = Any()
    private val tickets = LinkedHashMap<String, Long>()

    fun issue(nowMs: Long = System.currentTimeMillis()): String {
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

    fun consume(ticket: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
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

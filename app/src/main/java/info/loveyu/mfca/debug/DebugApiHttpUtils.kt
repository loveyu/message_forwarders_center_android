package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import org.json.JSONObject

/**
 * 远程调试 HTTP 服务端通用工具：静态资产安全解析、MIME、鉴权、请求体读取与标准 JSON 响应构造。
 */
internal object DebugApiHttpUtils {
    const val MAX_BODY_BYTES = 4 * 1024 * 1024 // 4 MB
    const val MIME_JSON = "application/json; charset=utf-8"
    private const val WEB_ASSET_ROOT = "web"

    /** 将 HTTP 路径安全映射为 `assets/web/...` 路径，阻止路径穿越（`..`、反斜杠、空字节）。 */
    fun resolveWebAssetPath(uri: String): String? {
        val cleaned = uri.substringBefore('?').substringBefore('#')
        if (cleaned.contains('\\') || cleaned.contains('\u0000')) return null
        val segments = cleaned.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) return null
        return if (segments.isEmpty()) {
            "$WEB_ASSET_ROOT/index.html"
        } else {
            "$WEB_ASSET_ROOT/${segments.joinToString("/")}"
        }
    }

    /** 判断路径是否指向静态资源文件（缺失时应直接 404 而非 SPA 回退 index.html）。 */
    fun isStaticAssetPath(uri: String): Boolean {
        if (uri.startsWith("/static/")) return true
        val lastSegment = uri.substringAfterLast('/')
        return lastSegment.contains('.')
    }

    fun guessMimeType(assetPath: String): String {
        return when (assetPath.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "txt" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }

    fun tokenMatches(provided: String?, expectedToken: String): Boolean {
        if (provided.isNullOrEmpty() || expectedToken.isBlank()) return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8),
        )
    }

    fun extractCookie(cookieHeader: String?, name: String): String? {
        if (cookieHeader.isNullOrBlank()) return null
        val prefix = "$name="
        return cookieHeader.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.substring(prefix.length)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** 常量时间校验 `Authorization: Bearer <token>` 或 `X-Debug-Token: <token>`。 */
    fun isAuthorized(headers: Map<String, String>, expectedToken: String): Boolean {
        if (expectedToken.isBlank()) return false
        val authHeader = headers["authorization"]?.trim()
        val provided =
            when {
                authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true) ->
                    authHeader.substring(7).trim()
                else -> headers["x-debug-token"]?.trim()
            } ?: return false
        if (provided.isEmpty()) return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8),
        )
    }

    fun resolveClientIp(remoteIp: String?, headers: Map<String, String>): String {
        val normalizedRemote = normalizeIpToken(remoteIp) ?: "unknown"
        val forwardedRaw =
            headers.entries
                .firstOrNull { it.key.equals("x-forwarded-for", ignoreCase = true) }
                ?.value
                ?.split(',')
                ?.firstNotNullOfOrNull { normalizeIpToken(it) }
                ?: headers.entries
                    .firstOrNull { it.key.equals("x-real-ip", ignoreCase = true) }
                    ?.value
                    ?.let { normalizeIpToken(it) }
        return if (forwardedRaw != null && !forwardedRaw.equals(normalizedRemote, ignoreCase = true)) {
            "$forwardedRaw (via $normalizedRemote)"
        } else {
            normalizedRemote
        }
    }

    private fun normalizeIpToken(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var cleaned = raw.trim().trim('"').removePrefix("[").removeSuffix("]")
        if (cleaned.startsWith("::ffff:", ignoreCase = true)) {
            cleaned = cleaned.substring(7)
        }
        val zoneIdx = cleaned.indexOf('%')
        if (zoneIdx > 0) {
            cleaned = cleaned.substring(0, zoneIdx)
        }
        if (cleaned.isEmpty() || cleaned.length > 45) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' }) {
            return null
        }
        return cleaned
    }

    fun parseQueryParams(queryString: String?): Map<String, String> {
        if (queryString.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        queryString.split("&").forEach { pair ->
            if (pair.isBlank()) return@forEach
            val parts = pair.split("=", limit = 2)
            val key = runCatching { URLDecoder.decode(parts[0], "UTF-8") }.getOrDefault(parts[0])
            val value =
                if (parts.size == 2) {
                    runCatching { URLDecoder.decode(parts[1], "UTF-8") }.getOrDefault(parts[1])
                } else {
                    ""
                }
            result[key] = value
        }
        return result
    }

    fun readRequestBody(
        headers: Map<String, String>,
        input: InputStream,
        maxBodyBytes: Int = MAX_BODY_BYTES,
    ): String {
        val rawLength = headers["content-length"]?.trim()
        val transferEncoding = headers["transfer-encoding"]?.trim()
        // 凡含 Transfer-Encoding: chunked（即便同时带 Content-Length）均明确拒绝，防 RFC 9112 帧错位
        if (transferEncoding?.contains("chunked", ignoreCase = true) == true) {
            throw DebugApiServer.LengthRequiredException("暂不支持 chunked 编码，请提供 Content-Length")
        }
        val contentLength =
            if (rawLength == null) {
                0L
            } else {
                rawLength.toLongOrNull()?.takeIf { it >= 0L }
                    ?: throw IOException("无效的 Content-Length: $rawLength")
            }
        if (contentLength == 0L) return ""
        if (contentLength > maxBodyBytes) {
            throw DebugApiServer.PayloadTooLargeException("请求体超过限制 (${maxBodyBytes} bytes)")
        }

        val expected = contentLength.toInt()
        val output = ByteArrayOutputStream(expected.coerceAtMost(65_536))
        val buffer = ByteArray(8_192)
        var remaining = expected

        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) break
            output.write(buffer, 0, read)
            remaining -= read
        }
        if (remaining > 0) {
            throw IOException("请求体未完整传输")
        }
        return output.toString(Charsets.UTF_8.name())
    }

    fun serveWebAsset(
        appContext: Context,
        method: NanoHTTPD.Method,
        uri: String,
    ): NanoHTTPD.Response {
        if (method != NanoHTTPD.Method.GET && method != NanoHTTPD.Method.HEAD) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED,
                NanoHTTPD.MIME_PLAINTEXT,
                "Method Not Allowed",
            ).apply { addHeader("Connection", "close") }
        }
        val assetPath =
            resolveWebAssetPath(uri)
                ?: return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.FORBIDDEN,
                    NanoHTTPD.MIME_PLAINTEXT,
                    "Forbidden",
                )

        readAssetBytesOrNull(appContext, assetPath)?.let { return buildAssetResponse(assetPath, it) }

        if (isStaticAssetPath(uri)) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND,
                NanoHTTPD.MIME_PLAINTEXT,
                "Not Found",
            )
        }

        val indexPath = "$WEB_ASSET_ROOT/index.html"
        readAssetBytesOrNull(appContext, indexPath)?.let { return buildAssetResponse(indexPath, it) }

        val hintHtml =
            """
            <!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><title>FlowGate Web 控制台未构建</title></head>
            <body style="font-family:sans-serif;max-width:600px;margin:48px auto;line-height:1.6;padding:0 16px;">
              <h2>FlowGate 内置 Web 控制台尚未构建</h2>
              <p>当前 APK 未包含 <code>assets/web/index.html</code>。</p>
              <p>请在项目根目录执行 <code>pnpm --dir web build</code> 后重新打包，或在开发机执行 <code>cd web &amp;&amp; pnpm dev</code> 代理到本机调试 API。</p>
            </body></html>
            """.trimIndent()
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
            "text/html; charset=utf-8",
            hintHtml,
        )
    }

    private fun readAssetBytesOrNull(appContext: Context, assetPath: String): ByteArray? =
        try {
            appContext.assets.open(assetPath).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }

    private fun buildAssetResponse(assetPath: String, bytes: ByteArray): NanoHTTPD.Response {
        val response =
            NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                guessMimeType(assetPath),
                ByteArrayInputStream(bytes),
                bytes.size.toLong(),
            )
        val cacheControl =
            if (assetPath.startsWith("$WEB_ASSET_ROOT/static/")) {
                "public, max-age=31536000, immutable"
            } else {
                "no-cache"
            }
        response.addHeader("Cache-Control", cacheControl)
        return response
    }

    fun jsonResponse(status: NanoHTTPD.Response.Status, body: JSONObject): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(status, MIME_JSON, body.toString())

    fun jsonError(
        status: NanoHTTPD.Response.Status,
        message: String,
        closeConnection: Boolean = false,
    ): NanoHTTPD.Response {
        val payload =
            JSONObject().apply {
                put("ok", false)
                put("error", message)
            }
        return jsonResponse(status, payload).apply {
            if (closeConnection) addHeader("Connection", "close")
        }
    }
}

internal data class ApiResult(
    val status: NanoHTTPD.Response.Status,
    val body: JSONObject,
) {
    companion object {
        fun ok(data: JSONObject): ApiResult {
            val envelope =
                JSONObject().apply {
                    put("ok", true)
                    put("data", data)
                }
            return ApiResult(NanoHTTPD.Response.Status.OK, envelope)
        }

        fun error(
            status: NanoHTTPD.Response.Status,
            message: String,
            details: JSONObject? = null,
        ): ApiResult {
            val envelope =
                JSONObject().apply {
                    put("ok", false)
                    put("error", message)
                    if (details != null) put("details", details)
                }
            return ApiResult(status, envelope)
        }
    }
}

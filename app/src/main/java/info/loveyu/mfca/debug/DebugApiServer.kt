package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.http.BoundedNanoHttpdRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import org.json.JSONObject

/**
 * 远程调试 HTTP API 与内置 Web 控制台服务端（基于项目已有 NanoHTTPD，监听 0.0.0.0 局域网可用端口）。
 *
 * - `/api/debug/` 下所有接口强制校验 Bearer Token（或 X-Debug-Token 请求头），响应统一为 JSON 结构；
 * - 非 `/api/` 的 GET 请求从 APK `assets/web/` 提供本地 Web 控制台静态资源（免 Token，前端携带 Token 调 API）。
 */
internal class DebugApiServer(
    context: Context,
    private val listenPort: Int,
    initialToken: String,
) : NanoHTTPD("0.0.0.0", listenPort) {

    private val appContext = context.applicationContext

    companion object {
        private const val TAG = "DEBUG_API"
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024 // 4 MB
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val WEB_ASSET_ROOT = "web"

        /**
         * 将 HTTP 路径安全映射为 `assets/web/...` 路径，阻止路径穿越（`..`、反斜杠、空字节）。
         * 返回 null 表示路径非法。
         */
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

        /**
         * 常量时间校验请求头中的调试 Token。
         * 支持 `Authorization: Bearer <token>` 与 `X-Debug-Token: <token>`。
         */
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

        /**
         * 从转发请求头与底层连接地址中解析客户端显示 IP。
         *
         * 优先读取合法的 `X-Forwarded-For`（首个有效 IP）或 `X-Real-IP`；
         * 当与底层连接地址不同（例如经由 ADB forward 或本地 Vite 代理转发）时，
         * 返回 `<forwardedIp> (via <remoteIp>)`，便于同时定位真实来源与转发通道。
         */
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
                val key = URLDecoder.decode(parts[0], "UTF-8")
                val value = if (parts.size == 2) URLDecoder.decode(parts[1], "UTF-8") else ""
                result[key] = value
            }
            return result
        }

        internal fun readRequestBody(
            headers: Map<String, String>,
            input: InputStream,
            maxBodyBytes: Int = MAX_BODY_BYTES,
        ): String {
            val rawLength = headers["content-length"]?.trim()
            val transferEncoding = headers["transfer-encoding"]?.trim()
            // 凡含 Transfer-Encoding: chunked（即便同时带 Content-Length）均明确拒绝，防 RFC 9112 帧错位
            if (transferEncoding?.contains("chunked", ignoreCase = true) == true) {
                throw LengthRequiredException("暂不支持 chunked 编码，请提供 Content-Length")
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
                throw PayloadTooLargeException("请求体超过限制 (${maxBodyBytes} bytes)")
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
    }

    @Volatile private var authToken: String = initialToken

    init {
        setAsyncRunner(BoundedNanoHttpdRunner("debug-api", maxThreads = 32))
    }

    private val handlers = DebugApiHandlers(context.applicationContext)
    private val controlHandlers = DebugApiControlHandlers(context.applicationContext)
    private val settingsHandlers =
        DebugApiSettingsHandlers(context.applicationContext, controlHandlers)
    private val pluginHandlers = DebugApiPluginHandlers(context.applicationContext)
    private val logFileHandlers = DebugApiLogFileHandlers(context.applicationContext)
    private val m2mLogHandlers = DebugApiM2mLogHandlers(context.applicationContext)
    private val m2mRuntimeHandlers = DebugApiM2mRuntimeHandlers(context)
    private val fileHandlers = DebugApiFileHandlers(context.applicationContext)
    private val backupHandlers = DebugApiBackupHandlers(context.applicationContext)
    private val notificationHandlers = DebugApiNotificationHandlers(context.applicationContext)
    private val traceHandlers = DebugApiTraceHandlers(context.applicationContext)
    private val toolHandlers = DebugApiToolHandlers(context.applicationContext)
    private val scriptHandlers = DebugApiScriptHandlers(context.applicationContext)
    private val terminalHandlers = DebugApiTerminalHandlers(context.applicationContext)
    private val syncthingHandlers = DebugApiSyncthingHandlers(context.applicationContext)

    fun updateToken(newToken: String) {
        authToken = newToken
        syncthingHandlers.clearUiTickets()
    }

    @Throws(IOException::class)
    fun startServer() {
        start(SOCKET_READ_TIMEOUT, false)
    }

    fun stopServer() {
        stop()
    }

    override fun serve(session: IHTTPSession): Response {
        // Doze 期间自动关闭定时器会暂停计数，入口强制按单调时钟复核过期态
        if (DebugApiManager.expireIfNeeded()) {
            return jsonError(Response.Status.SERVICE_UNAVAILABLE, "debug api expired", closeConnection = true)
        }
        val uri = (session.uri ?: "/").trimEnd('/').ifEmpty { "/" }
        val method = session.method

        if (!uri.startsWith("/api/")) {
            return serveWebAsset(method, uri)
        }

        // 专用轻量探活端点：免鉴权、不暴露任何业务/配置信息，供 Vite 代理健康检查等使用
        if (uri == "/api/debug/health" && (method == Method.GET || method == Method.HEAD)) {
            val data = JSONObject().apply { put("alive", true) }
            val result = ApiResult.ok(data)
            return jsonResponse(result.status, result.body)
        }

        // Syncthing Web GUI 反向代理：支持 Header Token、衍生 HttpOnly Cookie 或仅限 GET 的一次性短效票据 ?ticket= 鉴权
        if (uri == DebugApiSyncthingHandlers.UI_PROXY_PREFIX ||
            uri.startsWith("${DebugApiSyncthingHandlers.UI_PROXY_PREFIX}/")
        ) {
            return try {
                val currentToken = authToken
                val uiCookieToken = DebugApiSyncthingHandlers.deriveUiCookieToken(currentToken)
                val query = extractQueryParams(session)
                val cookieToken = extractCookie(session.headers["cookie"], DebugApiSyncthingHandlers.UI_COOKIE_NAME)
                val headerAuth = isAuthorized(session.headers, currentToken)
                val cookieAuth = !headerAuth && tokenMatches(cookieToken, uiCookieToken)
                val ticketConsumed =
                    if (!headerAuth && !cookieAuth && method == Method.GET) {
                        syncthingHandlers.consumeUiTicket(query["ticket"])
                    } else {
                        false
                    }
                if (!headerAuth && !cookieAuth && !ticketConsumed) {
                    return jsonError(Response.Status.UNAUTHORIZED, "unauthorized", closeConnection = true)
                }
                syncthingHandlers.handleProxyWebGui(
                    session = session,
                    uiCookieToken = uiCookieToken,
                    ticketConsumed = ticketConsumed,
                    authorizedByCookieOnly = cookieAuth,
                )
            } catch (e: Exception) {
                LogManager.logError(TAG, "处理 Syncthing 代理请求异常 ${method.name} $uri: ${e.message}")
                jsonError(Response.Status.INTERNAL_ERROR, e.message ?: e::class.java.simpleName, closeConnection = true)
            }
        }

        if (!isAuthorized(session.headers, authToken)) {
            val clientIp = resolveClientIp(session.remoteIpAddress, session.headers)
            LogManager.logWarn(
                TAG,
                "未授权访问调试 API: ${method.name} $uri from=$clientIp",
            )
            return jsonError(Response.Status.UNAUTHORIZED, "unauthorized", closeConnection = true)
        }

        // NanoHTTPD 2.3.1 在 HTTP Keep-Alive 复用连接时，若后续请求不含 `?` 不会重置 queryParameterString，
        // 而 session.parameters 每次请求均重新创建，故改用 session.parameters 避免上次请求的查询参数串扰。
        val query = extractQueryParams(session)

        return try {
            // 流式文件上传/下载与备份导出/恢复绕过 readRequestBody 的 4MB 内存缓冲限制
            when {
                uri == "/api/debug/files/upload" && (method == Method.POST || method == Method.PUT) ->
                    fileHandlers.handleUploadFile(session, query)
                uri == "/api/debug/files/download" && method == Method.GET ->
                    fileHandlers.handleDownloadFile(query)
                uri == "/api/debug/backup/export" && method == Method.GET ->
                    backupHandlers.handleExport(query)
                uri == "/api/debug/backup/import" && (method == Method.POST || method == Method.PUT) ->
                    backupHandlers.handleImport(session)
                uri == "/api/debug/screenshot" && method == Method.GET ->
                    handleScreenshotRequest(query)
                else -> {
                    val body =
                        if (method == Method.POST || method == Method.PUT) {
                            try {
                                readRequestBody(session)
                            } catch (e: LengthRequiredException) {
                                return jsonError(
                                    Response.Status.LENGTH_REQUIRED,
                                    e.message ?: "length required",
                                    closeConnection = true,
                                )
                            } catch (e: PayloadTooLargeException) {
                                return jsonError(
                                    Response.Status.PAYLOAD_TOO_LARGE,
                                    e.message ?: "body too large",
                                    closeConnection = true,
                                )
                            } catch (e: Exception) {
                                return jsonError(
                                    Response.Status.BAD_REQUEST,
                                    "读取请求体失败: ${e.message}",
                                    closeConnection = true,
                                )
                            }
                        } else {
                            ""
                        }
                    val result = route(method, uri, query, body)
                    jsonResponse(result.status, result.body)
                }
            }
        } catch (e: Exception) {
            LogManager.logError(TAG, "处理请求异常 ${method.name} $uri: ${e.message}")
            jsonError(Response.Status.INTERNAL_ERROR, e.message ?: e::class.java.simpleName)
        }
    }

    private fun extractQueryParams(session: IHTTPSession): Map<String, String> {
        val params = session.parameters
        if (params.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        params.forEach { (key, values) ->
            if (!key.isNullOrEmpty()) {
                result[key] = values?.lastOrNull() ?: ""
            }
        }
        return result
    }

    private fun route(
        method: Method,
        uri: String,
        query: Map<String, String>,
        body: String,
    ): ApiResult {
        return when {
            uri == "/api/debug/status" && method == Method.GET -> handlers.handleStatus()
            uri == "/api/debug/components" && method == Method.GET ->
                handlers.handleComponents(query)
            uri == "/api/debug/network" && method == Method.GET -> handlers.handleNetwork(query)
            uri == "/api/debug/m2m" && method == Method.GET -> handlers.handleM2m()
            uri == "/api/debug/m2m/logs" && method == Method.GET ->
                m2mLogHandlers.handleGetLogs(query)
            uri == "/api/debug/m2m/logs/clear" && method == Method.POST ->
                m2mLogHandlers.handleClearLogs(body)
            uri == "/api/debug/m2m/proxies" && method == Method.GET ->
                m2mRuntimeHandlers.handleGetProxies()
            uri == "/api/debug/m2m/proxies/select" && method == Method.POST ->
                m2mRuntimeHandlers.handleSelectProxy(body)
            uri == "/api/debug/m2m/proxies/delay" && method == Method.POST ->
                m2mRuntimeHandlers.handleTestProxyDelay(body)
            uri == "/api/debug/m2m/providers" && method == Method.GET ->
                m2mRuntimeHandlers.handleGetProviders()
            uri == "/api/debug/m2m/providers/update" && method == Method.POST ->
                m2mRuntimeHandlers.handleUpdateProvider(body)
            uri == "/api/debug/m2m/providers/healthcheck" && method == Method.POST ->
                m2mRuntimeHandlers.handleHealthcheckProvider(body)
            uri == "/api/debug/m2m/connections" && method == Method.GET ->
                m2mRuntimeHandlers.handleGetConnections()
            uri == "/api/debug/m2m/connections/close" && method == Method.POST ->
                m2mRuntimeHandlers.handleCloseConnections(body)
            uri == "/api/debug/m2m/candidate-config" && method == Method.GET ->
                m2mRuntimeHandlers.handleGetCandidateConfig(query)
            uri == "/api/debug/m2m/dns/query" && method == Method.GET ->
                m2mRuntimeHandlers.handleQueryDns(query)
            uri == "/api/debug/m2m/log-level" && method == Method.POST ->
                m2mRuntimeHandlers.handleSetLogLevel(body)
            uri == "/api/debug/logs" && method == Method.GET -> handlers.handleLogs(query)
            uri == "/api/debug/log-files" && method == Method.GET ->
                logFileHandlers.handleListLogFiles()
            uri == "/api/debug/log-files/content" && method == Method.GET ->
                logFileHandlers.handleReadLogFileContent(query)
            uri == "/api/debug/log-files/clear" && method == Method.POST ->
                logFileHandlers.handleClearLogFile(body)
            uri == "/api/debug/log-files/delete" && method == Method.POST ->
                logFileHandlers.handleDeleteLogFile(body)
            uri == "/api/debug/files/list" && method == Method.GET ->
                fileHandlers.handleListFiles(query)
            uri == "/api/debug/files/delete" && method == Method.POST ->
                fileHandlers.handleDeleteFile(body)
            uri == "/api/debug/plugins" && method == Method.GET ->
                pluginHandlers.handlePlugins()
            uri == "/api/debug/plugins/config" && method == Method.GET ->
                pluginHandlers.handleGetPluginConfig(query)
            uri == "/api/debug/notifications/history" && method == Method.GET ->
                notificationHandlers.handleListNotifyHistory(query)
            uri == "/api/debug/notifications/history/delete" && method == Method.POST ->
                notificationHandlers.handleDeleteNotifyHistory(body)
            uri == "/api/debug/notifications/captured" && method == Method.GET ->
                notificationHandlers.handleListCapturedNotifications(query)
            uri == "/api/debug/notifications/captured/delete" && method == Method.POST ->
                notificationHandlers.handleDeleteCapturedNotifications(body)
            uri == "/api/debug/traces" && method == Method.GET ->
                traceHandlers.handleListTraces(query)
            uri == "/api/debug/traces/detail" && method == Method.GET ->
                traceHandlers.handleGetTraceDetail(query)
            uri == "/api/debug/traces/delete" && method == Method.POST ->
                traceHandlers.handleDeleteTraces(body)
            uri == "/api/debug/log-level" && method == Method.POST ->
                handlers.handleSetLogLevel(query, body)
            uri == "/api/debug/config" && method == Method.GET -> controlHandlers.handleGetConfig()
            uri == "/api/debug/config/validate" && method == Method.POST ->
                controlHandlers.handleValidateConfig(body)
            uri == "/api/debug/config/apply" && method == Method.POST ->
                controlHandlers.handleApplyConfig(query, body)
            uri == "/api/debug/config/download" && method == Method.POST ->
                settingsHandlers.handleDownloadConfig(body)
            uri == "/api/debug/config/backups" && method == Method.GET ->
                settingsHandlers.handleListBackups()
            uri == "/api/debug/config/backups/restore" && method == Method.POST ->
                settingsHandlers.handleRestoreBackup(body)
            uri == "/api/debug/settings" && method == Method.GET ->
                settingsHandlers.handleGetSettings()
            uri == "/api/debug/settings" && method == Method.POST ->
                settingsHandlers.handleUpdateSettings(body)
            uri == "/api/debug/action" && method == Method.POST ->
                controlHandlers.handleAction(query, body)
            uri == "/api/debug/inject" && method == Method.POST ->
                controlHandlers.handleInject(body)
            uri == "/api/debug/tools/wifi-scan" && method == Method.GET ->
                toolHandlers.handleWifiScan(query)
            uri == "/api/debug/tools/cell-scan" && method == Method.GET ->
                toolHandlers.handleCellScan(query)
            uri == "/api/debug/tools/bluetooth" && method == Method.GET ->
                toolHandlers.handleBluetoothStatus()
            uri == "/api/debug/tools/bluetooth/start" && method == Method.POST ->
                toolHandlers.handleBluetoothStart(body)
            uri == "/api/debug/tools/bluetooth/stop" && method == Method.POST ->
                toolHandlers.handleBluetoothStop()
            uri == "/api/debug/tools/app-check/targets" && method == Method.GET ->
                toolHandlers.handleListAppCheckTargets()
            uri == "/api/debug/tools/app-check/monitors" && method == Method.GET ->
                toolHandlers.handleListAppMonitors()
            uri == "/api/debug/tools/installed-apps" && method == Method.GET ->
                toolHandlers.handleListInstalledApps(query)
            uri == "/api/debug/scripts" && method == Method.GET ->
                scriptHandlers.handleListScripts(query)
            uri == "/api/debug/scripts/save" && method == Method.POST ->
                scriptHandlers.handleSaveScript(body)
            uri == "/api/debug/scripts/delete" && method == Method.POST ->
                scriptHandlers.handleDeleteScript(body)
            uri == "/api/debug/scripts/run" && method == Method.POST ->
                scriptHandlers.handleRunScript(body)
            uri == "/api/debug/scripts/validate" && method == Method.POST ->
                scriptHandlers.handleValidateScript(body)
            uri == "/api/debug/scripts/refresh" && method == Method.POST ->
                scriptHandlers.handleRefreshScripts(body)
            uri == "/api/debug/popup/test" && method == Method.POST ->
                scriptHandlers.handlePopupTest(body)
            uri == "/api/debug/wifi/status" && method == Method.GET ->
                scriptHandlers.handleWifiStatus()
            uri == "/api/debug/tools/app-check/targets" && method == Method.POST ->
                toolHandlers.handleUpsertAppCheckTarget(body)
            uri == "/api/debug/tools/app-check/targets/delete" && method == Method.POST ->
                toolHandlers.handleDeleteAppCheckTarget(body)
            uri == "/api/debug/tools/app-check/run" && method == Method.POST ->
                toolHandlers.handleRunAppCheck(body)
            uri == "/api/debug/tools/app-check/monitors/action" && method == Method.POST ->
                toolHandlers.handleAppMonitorAction(body)
            uri == "/api/debug/terminal/env" && method == Method.GET ->
                terminalHandlers.handleGetEnv()
            uri == "/api/debug/terminal/config" && method == Method.POST ->
                terminalHandlers.handleUpdateConfig(body)
            uri == "/api/debug/terminal/sessions" && method == Method.GET ->
                terminalHandlers.handleListSessions()
            uri == "/api/debug/terminal/sessions" && method == Method.POST ->
                terminalHandlers.handleCreateSession(body)
            uri == "/api/debug/terminal/sessions/output" && method == Method.GET ->
                terminalHandlers.handleReadOutput(query)
            uri == "/api/debug/terminal/sessions/input" && method == Method.POST ->
                terminalHandlers.handleWriteInput(body)
            uri == "/api/debug/terminal/sessions/resize" && method == Method.POST ->
                terminalHandlers.handleResizeSession(body)
            uri == "/api/debug/terminal/sessions/close" && method == Method.POST ->
                terminalHandlers.handleCloseSession(body)
            uri == "/api/debug/terminal/exec" && method == Method.POST ->
                terminalHandlers.handleExecCommand(body)
            uri == "/api/debug/terminal/cli-plugin/install" && method == Method.POST ->
                terminalHandlers.handleInstallCliPlugin(body)
            uri == "/api/debug/syncthing/status" && method == Method.GET ->
                syncthingHandlers.handleStatus(query)
            uri == "/api/debug/syncthing/logs" && method == Method.GET ->
                syncthingHandlers.handleLogs(query)
            uri == "/api/debug/syncthing/ui-ticket" && method == Method.POST ->
                syncthingHandlers.handleIssueUiTicket()
            uri == "/api/debug/syncthing/action" && method == Method.POST ->
                syncthingHandlers.handleAction(body)
            uri == "/api/debug/syncthing/export" && method == Method.POST ->
                syncthingHandlers.handleExport(body)
            uri == "/api/debug/syncthing/import" && method == Method.POST ->
                syncthingHandlers.handleImport(body)
            else -> ApiResult.error(Response.Status.NOT_FOUND, "not found: ${method.name} $uri")
        }
    }

    private fun handleScreenshotRequest(query: Map<String, String>): Response {
        val rawSize = query["size"]?.takeIf { it.isNotBlank() }
        val size =
            if (rawSize == null) {
                ScreenshotSize.SMALL
            } else {
                ScreenshotSize.parseOrNull(rawSize)
                    ?: return jsonError(
                        Response.Status.BAD_REQUEST,
                        "不支持的 size: $rawSize（可选: ${ScreenshotSize.allowedKeysText}，默认 small）",
                    )
            }
        val format = query["format"]?.takeIf { it.isNotBlank() }
        val quality = query["quality"]?.toIntOrNull()
        val rawBinary = query["raw"].equals("true", ignoreCase = true)

        val result = DebugScreenshotHelper.captureCurrentActivity(size, format, quality)
        return result.fold(
            onSuccess = { shot ->
                if (rawBinary) {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        shot.mimeType,
                        ByteArrayInputStream(shot.bytes),
                        shot.bytes.size.toLong(),
                    )
                } else {
                    val apiResult = ApiResult.ok(shot.toJson())
                    jsonResponse(apiResult.status, apiResult.body)
                }
            },
            onFailure = { err ->
                val status =
                    when (err) {
                        is IllegalArgumentException -> Response.Status.BAD_REQUEST
                        is IllegalStateException -> Response.Status.CONFLICT
                        else -> Response.Status.INTERNAL_ERROR
                    }
                jsonError(status, err.message ?: err::class.java.simpleName)
            },
        )
    }

    private fun serveWebAsset(method: Method, uri: String): Response {
        if (method != Method.GET && method != Method.HEAD) {
            return newFixedLengthResponse(
                Response.Status.METHOD_NOT_ALLOWED,
                MIME_PLAINTEXT,
                "Method Not Allowed",
            ).apply { addHeader("Connection", "close") }
        }
        val assetPath =
            resolveWebAssetPath(uri)
                ?: return newFixedLengthResponse(
                    Response.Status.FORBIDDEN,
                    MIME_PLAINTEXT,
                    "Forbidden",
                )

        val bytes = readAssetBytesOrNull(assetPath)
        if (bytes != null) {
            return buildAssetResponse(assetPath, bytes)
        }

        if (isStaticAssetPath(uri)) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
        }

        val indexPath = "$WEB_ASSET_ROOT/index.html"
        val indexBytes = readAssetBytesOrNull(indexPath)
        if (indexBytes != null) {
            return buildAssetResponse(indexPath, indexBytes)
        }

        val hintHtml =
            """
            <!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><title>FlowGate Web 控制台未构建</title></head>
            <body style="font-family:sans-serif;max-width:600px;margin:48px auto;line-height:1.6;padding:0 16px;">
              <h2>FlowGate 内置 Web 控制台尚未构建</h2>
              <p>当前 APK 未包含 <code>assets/web/index.html</code>。</p>
              <p>请在项目根目录执行 <code>pnpm --dir web build</code> 后重新打包，或在开发机执行 <code>cd web &amp;&amp; pnpm dev</code> 代理到本机调试 API。</p>
            </body></html>
            """.trimIndent()
        return newFixedLengthResponse(
            Response.Status.SERVICE_UNAVAILABLE,
            "text/html; charset=utf-8",
            hintHtml,
        )
    }

    private fun readAssetBytesOrNull(assetPath: String): ByteArray? {
        return try {
            appContext.assets.open(assetPath).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }

    private fun buildAssetResponse(assetPath: String, bytes: ByteArray): Response {
        val response =
            newFixedLengthResponse(
                Response.Status.OK,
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

    private fun readRequestBody(session: IHTTPSession): String =
        readRequestBody(session.headers, session.inputStream)

    private fun jsonResponse(status: Response.Status, body: JSONObject): Response {
        return newFixedLengthResponse(status, MIME_JSON, body.toString())
    }

    private fun jsonError(status: Response.Status, message: String, closeConnection: Boolean = false): Response {
        val payload =
            JSONObject().apply {
                put("ok", false)
                put("error", message)
            }
        return jsonResponse(status, payload).apply {
            if (closeConnection) addHeader("Connection", "close")
        }
    }

    internal class PayloadTooLargeException(message: String) : IOException(message)

    internal class LengthRequiredException(message: String) : IOException(message)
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

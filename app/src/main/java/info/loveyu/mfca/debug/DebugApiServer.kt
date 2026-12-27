package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.http.BoundedNanoHttpdRunner
import java.io.IOException
import java.io.InputStream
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
    private val expirationChecker: () -> Boolean = {
        DebugApiManager.expireIfNeeded(stopDelayMs = EXPIRED_STOP_DELAY_MS)
    },
) : NanoHTTPD("0.0.0.0", listenPort) {

    private val appContext = context.applicationContext

    companion object {
        private const val TAG = "DEBUG_API"
        private const val EXPIRED_STOP_DELAY_MS = 250L

        fun resolveWebAssetPath(uri: String): String? = DebugApiHttpUtils.resolveWebAssetPath(uri)

        fun isStaticAssetPath(uri: String): Boolean = DebugApiHttpUtils.isStaticAssetPath(uri)

        fun guessMimeType(assetPath: String): String = DebugApiHttpUtils.guessMimeType(assetPath)

        fun tokenMatches(provided: String?, expectedToken: String): Boolean =
            DebugApiHttpUtils.tokenMatches(provided, expectedToken)

        fun extractCookie(cookieHeader: String?, name: String): String? =
            DebugApiHttpUtils.extractCookie(cookieHeader, name)

        fun isAuthorized(headers: Map<String, String>, expectedToken: String): Boolean =
            DebugApiHttpUtils.isAuthorized(headers, expectedToken)

        fun resolveClientIp(remoteIp: String?, headers: Map<String, String>): String =
            DebugApiHttpUtils.resolveClientIp(remoteIp, headers)

        fun parseQueryParams(queryString: String?): Map<String, String> =
            DebugApiHttpUtils.parseQueryParams(queryString)

        internal fun readRequestBody(
            headers: Map<String, String>,
            input: InputStream,
            maxBodyBytes: Int = DebugApiHttpUtils.MAX_BODY_BYTES,
        ): String = DebugApiHttpUtils.readRequestBody(headers, input, maxBodyBytes)
    }

    @Volatile private var authToken: String = initialToken
    private val routerLazy = lazy { DebugApiRouter(context) }
    private val router: DebugApiRouter
        get() = routerLazy.value

    init {
        setAsyncRunner(BoundedNanoHttpdRunner("debug-api", maxThreads = 32))
    }

    fun updateToken(newToken: String) {
        authToken = newToken
        if (routerLazy.isInitialized()) {
            router.syncthingHandlers.clearUiTickets()
        }
    }

    @Throws(IOException::class)
    fun startServer() {
        start(SOCKET_READ_TIMEOUT, false)
    }

    fun stopServer() {
        stop()
    }

    override fun serve(session: IHTTPSession): Response {
        // Doze 期间自动关闭定时器会暂停计数，入口按单调时钟复核过期态并异步延迟关服（保证 503 响应先写回）
        if (expirationChecker()) {
            return DebugApiHttpUtils.jsonError(
                Response.Status.SERVICE_UNAVAILABLE,
                "debug api expired",
                closeConnection = true,
            )
        }
        val uri = (session.uri ?: "/").trimEnd('/').ifEmpty { "/" }
        val method = session.method

        if (!uri.startsWith("/api/")) {
            return DebugApiHttpUtils.serveWebAsset(appContext, method, uri)
        }

        // 专用轻量探活端点：免鉴权、不暴露任何业务/配置信息，供 Vite 代理健康检查等使用
        if (uri == "/api/debug/health" && (method == Method.GET || method == Method.HEAD)) {
            val data = JSONObject().apply { put("alive", true) }
            val result = ApiResult.ok(data)
            return DebugApiHttpUtils.jsonResponse(result.status, result.body)
        }

        // Syncthing Web GUI 反向代理：支持 Header Token、衍生 HttpOnly Cookie 或仅限 GET 的一次性短效票据 ?ticket= 鉴权
        if (uri == DebugApiSyncthingHandlers.UI_PROXY_PREFIX ||
            uri.startsWith("${DebugApiSyncthingHandlers.UI_PROXY_PREFIX}/")
        ) {
            return serveSyncthingProxy(session, method, uri)
        }

        if (!isAuthorized(session.headers, authToken)) {
            val clientIp = resolveClientIp(session.remoteIpAddress, session.headers)
            LogManager.logWarn(TAG, "未授权访问调试 API: ${method.name} $uri from=$clientIp")
            return DebugApiHttpUtils.jsonError(
                Response.Status.UNAUTHORIZED,
                "unauthorized",
                closeConnection = true,
            )
        }

        // NanoHTTPD 2.3.1 在 Keep-Alive 复用连接时不重置 queryParameterString，改用 session.parameters 避免参数串扰
        val query = extractQueryParams(session)

        return try {
            when {
                uri == "/api/debug/files/upload" && (method == Method.POST || method == Method.PUT) ->
                    router.fileHandlers.handleUploadFile(session, query)
                uri == "/api/debug/files/download" && method == Method.GET ->
                    router.fileHandlers.handleDownloadFile(query)
                uri == "/api/debug/backup/export" && method == Method.GET ->
                    router.backupHandlers.handleExport(query)
                uri == "/api/debug/backup/import" && (method == Method.POST || method == Method.PUT) ->
                    router.backupHandlers.handleImport(session)
                uri == "/api/debug/screenshot" && method == Method.GET ->
                    router.handleScreenshotRequest(query)
                else -> serveJsonEndpoint(session, method, uri, query)
            }
        } catch (e: Exception) {
            LogManager.logError(TAG, "处理请求异常 ${method.name} $uri: ${e.message}")
            DebugApiHttpUtils.jsonError(
                Response.Status.INTERNAL_ERROR,
                e.message ?: e::class.java.simpleName,
            )
        }
    }

    private fun serveSyncthingProxy(
        session: IHTTPSession,
        method: Method,
        uri: String,
    ): Response {
        return try {
            val currentToken = authToken
            val uiCookieToken = DebugApiSyncthingHandlers.deriveUiCookieToken(currentToken)
            val query = extractQueryParams(session)
            val cookieToken =
                extractCookie(session.headers["cookie"], DebugApiSyncthingHandlers.UI_COOKIE_NAME)
            val headerAuth = isAuthorized(session.headers, currentToken)
            val cookieAuth = !headerAuth && tokenMatches(cookieToken, uiCookieToken)
            val ticketConsumed =
                if (!headerAuth && !cookieAuth && method == Method.GET) {
                    router.syncthingHandlers.consumeUiTicket(query["ticket"])
                } else {
                    false
                }
            if (!headerAuth && !cookieAuth && !ticketConsumed) {
                return DebugApiHttpUtils.jsonError(
                    Response.Status.UNAUTHORIZED,
                    "unauthorized",
                    closeConnection = true,
                )
            }
            router.syncthingHandlers.handleProxyWebGui(
                session = session,
                uiCookieToken = uiCookieToken,
                ticketConsumed = ticketConsumed,
                authorizedByCookieOnly = cookieAuth,
            )
        } catch (e: Exception) {
            LogManager.logError(TAG, "处理 Syncthing 代理请求异常 ${method.name} $uri: ${e.message}")
            DebugApiHttpUtils.jsonError(
                Response.Status.INTERNAL_ERROR,
                e.message ?: e::class.java.simpleName,
                closeConnection = true,
            )
        }
    }

    private fun serveJsonEndpoint(
        session: IHTTPSession,
        method: Method,
        uri: String,
        query: Map<String, String>,
    ): Response {
        val body =
            if (method == Method.POST || method == Method.PUT) {
                try {
                    readRequestBody(session.headers, session.inputStream)
                } catch (e: LengthRequiredException) {
                    return DebugApiHttpUtils.jsonError(
                        Response.Status.LENGTH_REQUIRED,
                        e.message ?: "length required",
                        closeConnection = true,
                    )
                } catch (e: PayloadTooLargeException) {
                    return DebugApiHttpUtils.jsonError(
                        Response.Status.PAYLOAD_TOO_LARGE,
                        e.message ?: "body too large",
                        closeConnection = true,
                    )
                } catch (e: Exception) {
                    return DebugApiHttpUtils.jsonError(
                        Response.Status.BAD_REQUEST,
                        "读取请求体失败: ${e.message}",
                        closeConnection = true,
                    )
                }
            } else {
                ""
            }
        val result = router.route(method, uri, query, body)
        return DebugApiHttpUtils.jsonResponse(result.status, result.body)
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

    internal class PayloadTooLargeException(message: String) : IOException(message)

    internal class LengthRequiredException(message: String) : IOException(message)
}

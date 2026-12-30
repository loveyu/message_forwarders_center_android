package info.loveyu.mfca.input.http

import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.models.CookieAuth
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.HttpInputDsnParser
import info.loveyu.mfca.config.models.BasicAuth
import info.loveyu.mfca.config.models.BearerAuth
import info.loveyu.mfca.config.models.HttpInputParsedConfig
import info.loveyu.mfca.config.models.QueryAuth
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.net.BindException

/**
 * HTTP 输入源 - DSN 协议配置
 *
 * DSN 格式: http://[user:pass@]host:port[?params]
 */
class HttpInput(
    private val httpConfig: HttpInputConfig
) : NanoHTTPD(parseListen(httpConfig.dsn), parsePort(httpConfig.dsn)), InputSource {

    private val parsedConfig: HttpInputParsedConfig
    override val inputName: String = httpConfig.name
    override val inputType: InputType = InputType.http

    private val lifecycleLock = Any()
    @Volatile private var running = false
    @Volatile private var fatalError: String? = null
    @Volatile private var lastError: String? = null
    private var messageListener: ((InputMessage) -> Unit)? = null
    private var pluginDispatcher: InputPluginDispatcher? = null

    fun setPluginDispatcher(dispatcher: InputPluginDispatcher?) {
        pluginDispatcher = dispatcher
    }

    init {
        parsedConfig = try {
            HttpInputDsnParser.parse(httpConfig.dsn)
        } catch (e: Exception) {
            val safeErr = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)
            fatalError = "DSN 解析失败: $safeErr"
            LogManager.logError("HTTP", "DSN parse error for $inputName: $safeErr")
            // Fallback config so NanoHTTPD doesn't crash
            HttpInputParsedConfig(listen = "0.0.0.0", port = 0)
        }
    }

    override fun start() {
        synchronized(lifecycleLock) {
            // 避免配置加载 startAll() 与网络/链路回调 checkAllInputConditions() 并发触发重复 bind
            if (running) return
            if (fatalError != null) {
                LogManager.logWarn("HTTP", "HTTP input $inputName skipped: $fatalError")
                return
            }
            try {
                setAsyncRunner(info.loveyu.mfca.util.http.BoundedNanoHttpdRunner("http-in-$inputName"))
                start(SOCKET_READ_TIMEOUT, false)
                running = true
                lastError = null
                LogManager.logDebug("HTTP", "HTTP input started: $inputName on ${parsedConfig.listen}:${parsedConfig.port} paths=${httpConfig.paths}")
            } catch (e: BindException) {
                running = false
                lastError = "端口 ${parsedConfig.port} 暂时被占用，将自动重试"
                LogManager.logWarn("HTTP", "HTTP input $inputName bind conflict on ${parsedConfig.listen}:${parsedConfig.port}, will retry: ${e.message}")
            } catch (e: Exception) {
                running = false
                lastError = "启动失败: ${e.message}"
                LogManager.logError("HTTP", "Failed to start HTTP input: $inputName - ${e.message}")
            }
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            try {
                super.stop()
                if (fatalError == null) {
                    lastError = null
                }
                LogManager.logDebug("HTTP", "HTTP input stopped: $inputName")
            } catch (e: Exception) {
                LogManager.logError("HTTP", "Error stopping HTTP input: $inputName - ${e.message}")
            }
        }
    }

    override fun isRunning(): Boolean = running

    override fun getError(): String? = fatalError ?: lastError

    override fun hasFatalError(): Boolean = fatalError != null

    fun getParsedConfig(): HttpInputParsedConfig = parsedConfig

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    override fun serve(session: IHTTPSession): Response {
        // IP access control
        val remoteIp = session.remoteIpAddress
        if (!checkIpAccess(remoteIp, parsedConfig)) {
            LogManager.logWarn("HTTP", "IP denied: $remoteIp for $inputName")
            return closeResponse(Response.Status.FORBIDDEN, "Forbidden")
        }

        // Authentication - all configured methods must pass
        if (!authenticate(session, parsedConfig)) {
            LogManager.logWarn("HTTP", "Auth failed for $inputName from $remoteIp")
            return closeResponse(Response.Status.UNAUTHORIZED, "Unauthorized")
        }

        // Multi-path matching (empty paths = allow all)
        val uri = session.uri ?: "/"
        if (httpConfig.paths.isNotEmpty() && !httpConfig.paths.contains(uri)) {
            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("HTTP", "Path not matched: $uri for $inputName (allowed: ${httpConfig.paths})")
            }
            return closeResponse(Response.Status.NOT_FOUND, "Not Found")
        }

        // Method check (empty methods = allow all)
        if (parsedConfig.methods.isNotEmpty()) {
            if (!parsedConfig.methods.contains(session.method.name.uppercase())) {
                LogManager.logDebug("HTTP", "Method ${session.method} not allowed for $inputName (allowed: ${parsedConfig.methods})")
                return closeResponse(Response.Status.NOT_FOUND, "Not Found")
            }
        }

        return handleRequest(
            session = session,
            uri = uri,
            sourceName = inputName,
            parsedConfig = parsedConfig,
            messageListener = messageListener,
            pluginDispatcher = pluginDispatcher,
        )
    }

    companion object {
        private fun parseListen(dsn: String): String {
            return try {
                val uri = java.net.URI(dsn)
                uri.host ?: "0.0.0.0"
            } catch (e: Exception) {
                "0.0.0.0"
            }
        }

        private fun parsePort(dsn: String): Int {
            return try {
                val uri = java.net.URI(dsn)
                if (uri.port > 0) uri.port else 8080
            } catch (e: Exception) {
                8080
            }
        }

        /**
         * IP 访问控制检查
         */
        fun checkIpAccess(remoteIp: String, parsedConfig: HttpInputParsedConfig): Boolean {
            // Deny list takes priority
            if (parsedConfig.denyIps.isNotEmpty()) {
                if (parsedConfig.denyIps.any { NetworkChecker.isIpInRange(remoteIp, it) }) {
                    return false
                }
            }

            // Allow list - if specified, must match
            if (parsedConfig.allowIps.isNotEmpty()) {
                return parsedConfig.allowIps.any { NetworkChecker.isIpInRange(remoteIp, it) }
            }

            return true
        }

        /**
         * 多认证检查 - 所有已配置的认证方式必须全部通过
         */
        fun authenticate(session: NanoHTTPD.IHTTPSession, parsedConfig: HttpInputParsedConfig): Boolean {
            parsedConfig.basicAuth?.let {
                if (!authenticateBasic(session, it)) return false
            }

            parsedConfig.bearerAuth?.let {
                if (!authenticateBearer(session, it)) return false
            }

            parsedConfig.queryAuth?.let {
                if (!authenticateQuery(session, it)) return false
            }

            parsedConfig.cookieAuth?.let {
                if (!authenticateCookie(session, it)) return false
            }

            return true
        }

        private fun authenticateBasic(session: NanoHTTPD.IHTTPSession, basicAuth: BasicAuth): Boolean {
            val authHeader = session.headers["authorization"] ?: return false

            if (!authHeader.startsWith("Basic ")) return false

            val encoded = authHeader.removePrefix("Basic ")
            val decoded =
                try {
                    String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    return false
                }
            val parts = decoded.split(":", limit = 2)
            if (parts.size != 2) return false

            return parts[0] == basicAuth.username && parts[1] == basicAuth.password
        }

        private fun authenticateBearer(session: NanoHTTPD.IHTTPSession, bearerAuth: BearerAuth): Boolean {
            val authHeader = session.headers["authorization"] ?: return false
            return authHeader == "Bearer ${bearerAuth.token}"
        }

        private fun authenticateQuery(session: NanoHTTPD.IHTTPSession, queryAuth: QueryAuth): Boolean {
            // NanoHTTPD 2.3.1 Keep-Alive 复用连接时 queryParameterString 可能残留上次请求值，改读每次重置的 parameters
            val params = session.parameters
            if (params.isNullOrEmpty()) return false
            return params[queryAuth.key]?.lastOrNull() == queryAuth.value
        }

        fun parseQueryParameters(queryString: String?): Map<String, String> {
            if (queryString.isNullOrEmpty()) return emptyMap()

            val queryParams = mutableMapOf<String, String>()
            queryString.split("&").forEach { pair ->
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2) {
                    val key = runCatching { java.net.URLDecoder.decode(kv[0], "UTF-8") }.getOrDefault(kv[0])
                    val value = runCatching { java.net.URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1])
                    queryParams[key] = value
                } else if (kv.isNotEmpty() && kv[0].isNotEmpty()) {
                    val key = runCatching { java.net.URLDecoder.decode(kv[0], "UTF-8") }.getOrDefault(kv[0])
                    queryParams[key] = ""
                }
            }
            return queryParams
        }

        private fun authenticateCookie(session: NanoHTTPD.IHTTPSession, cookieAuth: CookieAuth): Boolean {
            val cookieHeader = session.headers["cookie"] ?: return false
            // Parse cookies: "key1=value1; key2=value2"
            val cookies = cookieHeader.split(";").associate { cookie ->
                val kv = cookie.trim().split("=", limit = 2)
                if (kv.size == 2) kv[0].trim() to kv[1].trim() else kv[0].trim() to ""
            }
            return cookies[cookieAuth.key] == cookieAuth.value
        }

        /** 构造带 Connection: close 的纯文本错误响应，防止未消费完 body 时 Keep-Alive 帧失步。 */
        internal fun closeResponse(
            status: NanoHTTPD.Response.IStatus,
            body: String,
        ): NanoHTTPD.Response =
            NanoHTTPD.newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, body).apply {
                addHeader("Connection", "close")
            }

        /**
         * Handle a request: parse body, build message, invoke listener, return response.
         */
        fun handleRequest(
            session: NanoHTTPD.IHTTPSession,
            uri: String,
            sourceName: String,
            parsedConfig: HttpInputParsedConfig,
            messageListener: ((InputMessage) -> Unit)?,
            pluginDispatcher: InputPluginDispatcher? = null,
        ): NanoHTTPD.Response =
            HttpInputRequestHandler.handleRequest(
                session = session,
                uri = uri,
                sourceName = sourceName,
                parsedConfig = parsedConfig,
                messageListener = messageListener,
                pluginDispatcher = pluginDispatcher,
            )
    }
}

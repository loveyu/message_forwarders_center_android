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
import org.json.JSONObject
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
                    val key = java.net.URLDecoder.decode(kv[0], "UTF-8")
                    val value = java.net.URLDecoder.decode(kv[1], "UTF-8")
                    queryParams[key] = value
                } else if (kv.isNotEmpty() && kv[0].isNotEmpty()) {
                    val key = java.net.URLDecoder.decode(kv[0], "UTF-8")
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

        private const val MAX_REQUEST_BODY_BYTES = 4L * 1024L * 1024L // 4MB 上限防 OOM
        private const val STREAM_BUFFER_BYTES = 8192
        private const val MAX_INITIAL_CAPACITY_BYTES = 65_536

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
        ): NanoHTTPD.Response {
            try {
                val transferEncoding = session.headers["transfer-encoding"]?.lowercase()
                if (transferEncoding?.contains("chunked") == true) {
                    return closeResponse(
                        NanoHTTPD.Response.Status.LENGTH_REQUIRED,
                        "Chunked transfer encoding requires Content-Length",
                    )
                }
                val rawLength = session.headers["content-length"]
                val contentLength =
                    if (rawLength != null) {
                        rawLength.toLongOrNull() ?: return closeResponse(
                            NanoHTTPD.Response.Status.BAD_REQUEST,
                            "Invalid Content-Length",
                        )
                    } else {
                        0L
                    }
                if (contentLength < 0L) {
                    return closeResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid Content-Length")
                }
                if (contentLength > MAX_REQUEST_BODY_BYTES) {
                    return closeResponse(
                        NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE,
                        "Payload exceeds $MAX_REQUEST_BODY_BYTES bytes",
                    )
                }
                val body: ByteArray = if (contentLength > 0L) {
                    readExactBody(session.inputStream, contentLength.toInt())
                } else {
                    ByteArray(0)
                }

                val headersMap = mutableMapOf<String, String>()
                session.headers.forEach { (key, value) ->
                    headersMap[key] = value
                }
                headersMap["X-Matched-Path"] = uri

                val queryParams = session.parameters
                if (!queryParams.isNullOrEmpty()) {
                    session.queryParameterString?.let { queryStr ->
                        headersMap["queryRaw"] = queryStr
                    }
                    val queryJson = JSONObject()
                    queryParams.forEach { (key, values) ->
                        if (!key.isNullOrEmpty()) {
                            queryJson.put(key, values?.lastOrNull() ?: "")
                        }
                    }
                    headersMap["X-Query-Params"] = queryJson.toString()
                }

                var message = InputMessage(
                    source = sourceName,
                    data = body,
                    headers = headersMap
                )

                // ★ Input front plugin
                val processedMessage =
                    if (pluginDispatcher != null) {
                        pluginDispatcher.interceptFront(message)
                    } else {
                        message
                    }

                if (processedMessage == null) {
                    LogManager.logDebug("HTTP", "Message dropped by input plugin for $sourceName path=$uri")
                } else if (messageListener != null) {
                    messageListener.invoke(processedMessage)
                } else {
                    LogManager.logWarn("HTTP", "No message listener for $sourceName, message dropped (path=$uri)")
                }
                LogManager.logDebug("HTTP", "Message received from $sourceName path=$uri (${body.size} bytes)")

                val defaultResponse = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    NanoHTTPD.MIME_PLAINTEXT,
                    "OK"
                )

                // ★ Input rear plugin
                val rearResult = pluginDispatcher?.interceptRear(
                    sourceName = sourceName,
                    uri = uri,
                    method = session.method.name,
                    statusCode = NanoHTTPD.Response.Status.OK.requestStatus,
                    responseBody = "OK",
                    responseHeaders = emptyMap(),
                )
                if (rearResult != null) {
                    val status: NanoHTTPD.Response.IStatus =
                        NanoHTTPD.Response.Status.lookup(rearResult.statusCode)
                            ?: object : NanoHTTPD.Response.IStatus {
                                override fun getDescription(): String = "${rearResult.statusCode}"
                                override fun getRequestStatus(): Int = rearResult.statusCode
                            }
                    val resp = NanoHTTPD.newFixedLengthResponse(
                        status,
                        rearResult.responseHeaders["content-type"] ?: NanoHTTPD.MIME_PLAINTEXT,
                        rearResult.responseBody,
                    )
                    rearResult.responseHeaders.forEach { (k, v) ->
                        if (!k.equals("content-type", ignoreCase = true)) {
                            resp.addHeader(k, v)
                        }
                    }
                    return resp
                }
                return defaultResponse
            } catch (e: java.io.EOFException) {
                LogManager.logWarn("HTTP", "Incomplete body from $sourceName: ${e.message}")
                return closeResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Incomplete request body")
            } catch (e: Exception) {
                LogManager.logError("HTTP", "Error processing request from $sourceName: ${e.message}")
                return closeResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Internal Error")
            }
        }

        private fun readExactBody(input: java.io.InputStream, expectedLength: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream(expectedLength.coerceAtMost(MAX_INITIAL_CAPACITY_BYTES))
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var remaining = expectedLength
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (n == -1) {
                    throw java.io.EOFException("Unexpected EOF: read ${expectedLength - remaining} of $expectedLength bytes")
                }
                out.write(buffer, 0, n)
                remaining -= n
            }
            return out.toByteArray()
        }
    }
}

/**
 * 虚拟 HTTP 输入 - 用于共享模式下的独立路由单元
 *
 * 不继承 NanoHTTPD，仅持有 config 和 messageListener。
 * start()/stop() 为空操作（服务器由 SharedHttpInput 管理）。
 */
class HttpVirtualInput(
    private val httpConfig: HttpInputConfig,
    private val appContext: android.content.Context? = null,
) : InputSource {
    companion object {
        const val NO_MATCH_PRIORITY = 0
        const val CATCH_ALL_PRIORITY = 1
        const val EXACT_PATH_PRIORITY = 2
    }

    private val parsedConfig: HttpInputParsedConfig
    override val inputName: String = httpConfig.name
    override val inputType: InputType = InputType.http

    @Volatile private var error: String? = null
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
            error = "DSN 解析失败: $safeErr"
            LogManager.logError("HTTP", "DSN parse error for virtual input $inputName: $safeErr")
            HttpInputParsedConfig(listen = "0.0.0.0", port = 0)
        }
    }

    // Lifecycle managed by SharedHttpInput
    override fun start() {}
    override fun stop() {}
    override fun isRunning(): Boolean = true

    override fun getError(): String? = error

    override fun hasFatalError(): Boolean = error != null

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    fun getParsedConfig(): HttpInputParsedConfig = parsedConfig

    /**
     * Check if this virtual input matches the given URI path.
     */
    fun matchesPath(uri: String): Boolean {
        return matchPriority(uri) != NO_MATCH_PRIORITY
    }

    fun matchPriority(uri: String): Int {
        return when {
            httpConfig.paths.contains(uri) -> EXACT_PATH_PRIORITY
            httpConfig.paths.isEmpty() -> CATCH_ALL_PRIORITY
            else -> NO_MATCH_PRIORITY
        }
    }

    /**
     * Attempt to handle a request. Returns a NanoHTTPD Response if this input
     * matches and processes the request, or null if no match.
     */
    fun matchAndHandle(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        val uri = session.uri ?: "/"

        // Path matching
        if (!matchesPath(uri)) return null

        // Network conditions (when/deny)
        val ctx = appContext
        if (ctx != null && !NetworkChecker.shouldEnable(ctx, httpConfig.whenCondition, httpConfig.deny)) {
            LogManager.logDebug("HTTP", "Virtual input $inputName skipped: network conditions not met")
            return null
        }

        // IP access control
        val remoteIp = session.remoteIpAddress
        if (!HttpInput.checkIpAccess(remoteIp, parsedConfig)) {
            LogManager.logWarn("HTTP", "IP denied: $remoteIp for $inputName")
            return HttpInput.closeResponse(NanoHTTPD.Response.Status.FORBIDDEN, "Forbidden")
        }

        // Authentication
        if (!HttpInput.authenticate(session, parsedConfig)) {
            LogManager.logWarn("HTTP", "Auth failed for virtual input $inputName from $remoteIp")
            return HttpInput.closeResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "Unauthorized")
        }

        // Method check
        if (parsedConfig.methods.isNotEmpty()) {
            if (!parsedConfig.methods.contains(session.method.name.uppercase())) {
                LogManager.logDebug("HTTP", "Method ${session.method} not allowed for virtual input $inputName")
                return HttpInput.closeResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Not Found")
            }
        }

        return HttpInput.handleRequest(
            session = session,
            uri = uri,
            sourceName = inputName,
            parsedConfig = parsedConfig,
            messageListener = messageListener,
            pluginDispatcher = pluginDispatcher,
        )
    }
}

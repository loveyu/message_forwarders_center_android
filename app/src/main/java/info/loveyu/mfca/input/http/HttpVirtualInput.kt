package info.loveyu.mfca.input.http

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.HttpInputDsnParser
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.HttpInputParsedConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 虚拟 HTTP 输入 - 用于共享模式下的独立路由单元
 *
 * 不继承 NanoHTTPD，仅持有 config 和 messageListener。
 * start()/stop() 为空操作（服务器由 SharedHttpInput 管理）。
 * 当 DSN 解析失败时强制 Fail-Closed：拒绝一切匹配请求并返回 503，避免空配置绕过认证与 IP 限制。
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
        parsedConfig =
            try {
                HttpInputDsnParser.parse(httpConfig.dsn)
            } catch (e: Exception) {
                val safeErr = SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)
                error = "DSN 解析失败: $safeErr"
                LogManager.logError("HTTP", "DSN parse error for virtual input $inputName: $safeErr")
                HttpInputParsedConfig(listen = "0.0.0.0", port = 0)
            }
    }

    // Lifecycle managed by SharedHttpInput
    override fun start() {}

    override fun stop() {}

    override fun isRunning(): Boolean = error == null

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

    /** 检查当前虚拟输入自身网络条件（when/deny）是否允许接收请求。 */
    internal fun isNetworkEnabled(): Boolean {
        val ctx = appContext ?: return true
        return NetworkChecker.shouldEnable(ctx, httpConfig.whenCondition, httpConfig.deny)
    }

    /**
     * Attempt to handle a request. Returns a NanoHTTPD Response if this input
     * matches and processes the request, or null if no match.
     */
    fun matchAndHandle(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        val uri = session.uri ?: "/"

        // Path matching
        if (!matchesPath(uri)) return null

        // DSN 解析失败时强制 Fail-Closed，绝不以空 parsedConfig 放行无认证请求
        if (hasFatalError()) {
            LogManager.logWarn("HTTP", "Virtual input $inputName rejected request due to fatal config error: $error")
            return HttpInput.closeResponse(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "Service Unavailable")
        }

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

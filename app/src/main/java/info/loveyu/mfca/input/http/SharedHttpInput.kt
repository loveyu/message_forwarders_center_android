package info.loveyu.mfca.input.http

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.util.LogManager
import java.net.BindException

/**
 * 共享 HTTP 输入服务器
 *
 * 多个 HttpVirtualInput 共用同一个 NanoHTTPD 服务器实例。
 * 请求按 YAML 定义顺序遍历 virtual inputs，精确匹配 paths 后执行对应 input 的处理逻辑。
 */
class SharedHttpInput(
    linkConfig: LinkConfig
) : NanoHTTPD(parseListenFromLink(linkConfig), parsePortFromLink(linkConfig)), InputSource {

    private val configuredListen = parseListenFromLink(linkConfig)
    private val configuredPort = parsePortFromLink(linkConfig)
    private val virtualInputs = mutableListOf<HttpVirtualInput>()
    private val lifecycleLock = Any()
    @Volatile private var running = false
    @Volatile private var fatalError: String? = null
    @Volatile private var lastError: String? = null

    override val inputName: String = "__shared_http_${linkConfig.id}"
    override val inputType: InputType = InputType.http

    private var messageListener: ((InputMessage) -> Unit)? = null

    fun addVirtualInput(virtualInput: HttpVirtualInput) {
        virtualInputs.add(virtualInput)
    }

    fun getVirtualInputs(): List<HttpVirtualInput> = virtualInputs.toList()

    override fun start() {
        synchronized(lifecycleLock) {
            // 避免配置加载 startAll() 与网络/链路回调 checkAllInputConditions() 并发触发重复 bind
            if (running) return
            if (fatalError != null) {
                LogManager.logWarn("HTTP", "Shared HTTP server $inputName skipped: $fatalError")
                return
            }
            try {
                setAsyncRunner(info.loveyu.mfca.util.http.BoundedNanoHttpdRunner("shared-http-$configuredPort"))
                start(SOCKET_READ_TIMEOUT, false)
                running = true
                lastError = null
                LogManager.logDebug("HTTP", "Shared HTTP server $inputName started with ${virtualInputs.size} virtual inputs on ${configuredListen}:${configuredPort}")
            } catch (e: BindException) {
                running = false
                lastError = "端口 ${configuredPort} 暂时被占用，将自动重试"
                LogManager.logWarn("HTTP", "Shared HTTP server $inputName bind conflict on ${configuredListen}:${configuredPort}, will retry: ${e.message}")
            } catch (e: Exception) {
                running = false
                lastError = "启动失败: ${e.message}"
                LogManager.logError("HTTP", "Failed to start shared HTTP server $inputName: ${e.message}")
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
                LogManager.logDebug("HTTP", "Shared HTTP server $inputName stopped")
            } catch (e: Exception) {
                LogManager.logError("HTTP", "Error stopping shared HTTP server $inputName: ${e.message}")
            }
        }
    }

    override fun isRunning(): Boolean = running

    override fun getError(): String? = fatalError ?: lastError

    override fun hasFatalError(): Boolean = fatalError != null

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    fun findMatchingVirtualInputs(uri: String): List<HttpVirtualInput> {
        // 先剔除当前网络条件（when/deny）未启用的虚拟输入，再按路径优先级选取最高优先级组，
        // 既允许高优先级路径未启用时回退到 catch-all，又保持同路径认证/方法隔离不被低优先级接管
        val candidates =
            virtualInputs.mapNotNull { input ->
                if (!input.isNetworkEnabled()) return@mapNotNull null
                val priority = input.matchPriority(uri)
                if (priority == HttpVirtualInput.NO_MATCH_PRIORITY) null else input to priority
            }
        val maxPriority = candidates.maxOfOrNull { it.second } ?: return emptyList()
        return candidates.filter { it.second == maxPriority }.map { it.first }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        // Prefer explicit path matches over catch-all inputs, then keep YAML order.
        for (virtualInput in findMatchingVirtualInputs(uri)) {
            val response = virtualInput.matchAndHandle(session)
            if (response != null) {
                return response
            }
        }

        // No virtual input matched
        if (LogManager.isDebugEnabled()) {
            LogManager.logDebug("HTTP", "No virtual input matched in $inputName: $uri from ${session.remoteIpAddress}")
        }
        return HttpInput.closeResponse(Response.Status.NOT_FOUND, "Not Found")
    }

    companion object {
        private fun parseListenFromLink(linkConfig: LinkConfig): String {
            val dsn = linkConfig.dsn ?: return "0.0.0.0"
            return try {
                val uri = java.net.URI(dsn)
                uri.host ?: "0.0.0.0"
            } catch (e: Exception) {
                "0.0.0.0"
            }
        }

        private fun parsePortFromLink(linkConfig: LinkConfig): Int {
            val dsn = linkConfig.dsn ?: return 8080
            return try {
                val uri = java.net.URI(dsn)
                if (uri.port > 0) uri.port else 8080
            } catch (e: Exception) {
                8080
            }
        }
    }
}

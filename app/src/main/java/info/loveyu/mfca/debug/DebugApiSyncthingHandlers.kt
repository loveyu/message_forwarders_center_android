package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.syncthing.SyncthingBackupManager
import info.loveyu.mfca.syncthing.SyncthingControlMode
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.StoragePathResolver
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl
import org.json.JSONObject

/**
 * 远程调试 API：Syncthing 插件状态、启停/热更新、数据导出导入以及本地 Web GUI 反向代理入口。
 */
internal class DebugApiSyncthingHandlers(
    private val context: Context,
) {
    companion object {
        const val UI_PROXY_PREFIX = "/api/debug/syncthing-ui"
        const val UI_COOKIE_NAME = "fg_syncthing_token"
        private const val UI_COOKIE_HMAC_SCOPE = "flowgate:syncthing-ui-cookie:v1"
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
            DebugApiSyncthingWebProxy.toNanoStatus(code, message)

        internal fun isSameOriginRequest(headers: Map<String, String>): Boolean =
            DebugApiSyncthingWebProxy.isSameOriginRequest(headers)

        internal fun buildUpstreamUrl(guiPort: Int, subPath: String, queryStr: String): HttpUrl =
            DebugApiSyncthingWebProxy.buildUpstreamUrl(guiPort, subPath, queryStr)

        internal fun buildRedirectLocation(rawUri: String, queryStr: String): String? =
            DebugApiSyncthingWebProxy.buildRedirectLocation(rawUri, queryStr)
    }

    private val ticketStore = SyncthingUiTicketStore()
    private val webProxy = DebugApiSyncthingWebProxy(context)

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

    fun handleProxyWebGui(
        session: IHTTPSession,
        uiCookieToken: String,
        ticketConsumed: Boolean,
        authorizedByCookieOnly: Boolean = false,
    ): Response = webProxy.handleProxyWebGui(session, uiCookieToken, ticketConsumed, authorizedByCookieOnly)

    private fun parseJsonBody(body: String): JSONObject? =
        runCatching { JSONObject(body.trim()) }.getOrNull()
}

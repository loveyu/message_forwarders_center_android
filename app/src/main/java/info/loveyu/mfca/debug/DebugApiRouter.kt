package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import java.io.ByteArrayInputStream

/**
 * 远程调试 API 路由分发器，集中装配全部业务处理器并分发 JSON/截图端点。
 */
internal class DebugApiRouter(context: Context) {
    private val appContext = context.applicationContext

    private val handlers = DebugApiHandlers(appContext)
    private val controlHandlers = DebugApiControlHandlers(appContext)
    private val settingsHandlers = DebugApiSettingsHandlers(appContext, controlHandlers)
    private val pluginHandlers = DebugApiPluginHandlers(appContext)
    private val logFileHandlers = DebugApiLogFileHandlers(appContext)
    private val m2mLogHandlers = DebugApiM2mLogHandlers(appContext)
    private val m2mRuntimeHandlers = DebugApiM2mRuntimeHandlers(context)
    val fileHandlers = DebugApiFileHandlers(appContext)
    val backupHandlers = DebugApiBackupHandlers(appContext)
    private val notificationHandlers = DebugApiNotificationHandlers(appContext)
    private val clipboardHandlers = DebugApiClipboardHandlers(appContext)
    private val traceHandlers = DebugApiTraceHandlers(appContext)
    private val toolHandlers = DebugApiToolHandlers(appContext)
    private val scriptHandlers = DebugApiScriptHandlers(appContext)
    private val terminalHandlers = DebugApiTerminalHandlers(appContext)
    private val navigationHandlers = DebugApiNavigationHandlers(appContext)
    val syncthingHandlers = DebugApiSyncthingHandlers(appContext)

    fun route(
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
            uri == "/api/debug/clipboard/history" && method == Method.GET ->
                clipboardHandlers.handleListHistory(query)
            uri == "/api/debug/clipboard/action" && method == Method.POST ->
                clipboardHandlers.handleAction(body)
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
            uri == "/api/debug/ui/pages" && method == Method.GET ->
                navigationHandlers.handleListPages()
            uri == "/api/debug/ui/open" && method == Method.POST ->
                navigationHandlers.handleOpenPage(body)
            uri == "/api/debug/ui/back" && method == Method.POST ->
                navigationHandlers.handleBack(body)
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

    fun handleScreenshotRequest(query: Map<String, String>): Response {
        val rawSize = query["size"]?.takeIf { it.isNotBlank() }
        val size =
            if (rawSize == null) {
                ScreenshotSize.SMALL
            } else {
                ScreenshotSize.parseOrNull(rawSize)
                    ?: return DebugApiHttpUtils.jsonError(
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
                    NanoHTTPD.newFixedLengthResponse(
                        Response.Status.OK,
                        shot.mimeType,
                        ByteArrayInputStream(shot.bytes),
                        shot.bytes.size.toLong(),
                    )
                } else {
                    val apiResult = ApiResult.ok(shot.toJson())
                    DebugApiHttpUtils.jsonResponse(apiResult.status, apiResult.body)
                }
            },
            onFailure = { err ->
                val status =
                    when (err) {
                        is IllegalArgumentException -> Response.Status.BAD_REQUEST
                        is IllegalStateException -> Response.Status.CONFLICT
                        else -> Response.Status.INTERNAL_ERROR
                    }
                DebugApiHttpUtils.jsonError(status, err.message ?: err::class.java.simpleName)
            },
        )
    }
}

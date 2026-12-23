package info.loveyu.mfca.input.appmonitor

import info.loveyu.mfca.config.models.AppMonitorEmitEvent
import info.loveyu.mfca.config.models.AppMonitorPopupConfig
import info.loveyu.mfca.config.models.AppMonitorPopupMode
import info.loveyu.mfca.config.models.AppMonitorTargetConfig
import info.loveyu.mfca.tools.AppCheckTargetResult
import info.loveyu.mfca.ui.popup.PopupAction
import info.loveyu.mfca.ui.popup.PopupField
import info.loveyu.mfca.ui.popup.PopupMode
import info.loveyu.mfca.ui.popup.PopupRequest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import org.json.JSONObject

/** 触发的弹窗类型。 */
internal enum class AppMonitorPopupKind(val wireValue: String) {
    WARNING("warning"),
    ONLINE("online"),
    RECOVER("recover"),
}

/** 单个受监控目标的运行时状态快照。 */
internal data class AppMonitorTargetState(
    val lastStatus: String? = null,
    val lastCheckAtMs: Long = 0L,
    val lastPopupAtMs: Long = 0L,
    val lastPopupKind: AppMonitorPopupKind? = null,
    val snoozedUntilMs: Long = 0L,
    val consecutiveAbnormalCount: Int = 0,
    val notifiedAlertSignature: String? = null,
    val lastResult: AppCheckTargetResult? = null,
)

/**
 * 程序运行状态监控纯决策逻辑（无 Android 依赖，便于单元测试）：
 * 负责弹窗触发时机、静音控制、规则事件过滤、模板渲染与弹窗请求构建。
 */
internal object AppMonitorPolicy {
    const val ACTION_OPEN_APP = "open_app"
    const val ACTION_RECHECK = "recheck"
    const val ACTION_SNOOZE = "snooze"
    const val ACTION_DISMISS = "dismiss"

    private val PLACEHOLDER_REGEX = Regex("\\{([a-zA-Z0-9_]+)\\}")

    /** 判断本次异常是否达到告警阈值（明确未安装/禁用/系统强停立即触发，无需等待防抖）。 */
    fun hasReachedFailureThreshold(
        state: AppMonitorTargetState,
        result: AppCheckTargetResult,
        failureThreshold: Int,
    ): Boolean {
        if (result.status == "healthy") return false
        if (result.invalidTarget || result.forceStopped) return true
        return state.consecutiveAbnormalCount + 1 >= failureThreshold.coerceAtLeast(1)
    }

    /** 判定本次检查是否需要弹出后台提醒窗口。 */
    fun evaluatePopupDecision(
        popup: AppMonitorPopupConfig?,
        state: AppMonitorTargetState,
        result: AppCheckTargetResult,
        nowMs: Long,
        failureThreshold: Int = 1,
    ): AppMonitorPopupKind? {
        if (popup == null || !popup.enabled) return null

        val isHealthy = result.status == "healthy"
        val isSnoozed = nowMs < state.snoozedUntilMs
        val wasAbnormal = state.lastStatus != null && state.lastStatus != "healthy"
        val reachedThreshold = hasReachedFailureThreshold(state, result, failureThreshold)

        return when (popup.mode) {
            AppMonitorPopupMode.ON_ERROR -> {
                if (!isHealthy) {
                    if (isSnoozed || !reachedThreshold) {
                        null
                    } else if (state.lastStatus == null ||
                        state.lastStatus == "healthy" ||
                        state.lastPopupKind != AppMonitorPopupKind.WARNING
                    ) {
                        AppMonitorPopupKind.WARNING
                    } else if (nowMs - state.lastPopupAtMs >= popup.repeatIntervalMs) {
                        AppMonitorPopupKind.WARNING
                    } else {
                        null
                    }
                } else {
                    if (popup.notifyOnRecover && wasAbnormal) {
                        AppMonitorPopupKind.RECOVER
                    } else {
                        null
                    }
                }
            }

            AppMonitorPopupMode.PERIODIC -> {
                if (isSnoozed) {
                    null
                } else if (!isHealthy && reachedThreshold && state.lastStatus == "healthy") {
                    // 定期模式下刚检测到掉线立即弹警告，不等到下个周期
                    AppMonitorPopupKind.WARNING
                } else if (state.lastPopupAtMs == 0L || nowMs - state.lastPopupAtMs >= popup.repeatIntervalMs) {
                    if (isHealthy) AppMonitorPopupKind.ONLINE
                    else if (reachedThreshold) AppMonitorPopupKind.WARNING
                    else null
                } else {
                    null
                }
            }
        }
    }

    /** 根据检查结果与弹窗结果推进目标状态机。 */
    fun nextState(
        prev: AppMonitorTargetState,
        result: AppCheckTargetResult,
        popupKind: AppMonitorPopupKind?,
        nowMs: Long,
        notifiedAlertSignature: String? = prev.notifiedAlertSignature,
    ): AppMonitorTargetState {
        val isHealthy = result.status == "healthy"
        val wasAbnormal = prev.lastStatus != null && prev.lastStatus != "healthy"
        // 从异常恢复正常时自动解除静音，确保下次再次异常能够及时提醒
        val nextSnoozeUntil = if (isHealthy && wasAbnormal) 0L else prev.snoozedUntilMs
        return prev.copy(
            lastStatus = result.status,
            lastCheckAtMs = nowMs,
            lastPopupAtMs = if (popupKind != null) nowMs else prev.lastPopupAtMs,
            lastPopupKind = popupKind ?: prev.lastPopupKind,
            snoozedUntilMs = nextSnoozeUntil,
            consecutiveAbnormalCount = if (isHealthy) 0 else prev.consecutiveAbnormalCount + 1,
            notifiedAlertSignature = if (isHealthy) null else notifiedAlertSignature,
            lastResult = result,
        )
    }

    /** 判定本次检查是否推送事件到规则引擎。 */
    fun shouldEmitEvent(
        emitEvent: AppMonitorEmitEvent,
        prevStatus: String?,
        currentStatus: String,
    ): Boolean =
        when (emitEvent) {
            AppMonitorEmitEvent.NEVER -> false
            AppMonitorEmitEvent.ALWAYS -> true
            AppMonitorEmitEvent.ON_ERROR -> currentStatus != "healthy"
            AppMonitorEmitEvent.ON_CHANGE ->
                if (prevStatus == null) {
                    // 首次启动巡检若本来就健康不刷屏；若首检即异常则上报
                    currentStatus != "healthy"
                } else {
                    prevStatus != currentStatus
                }
        }

    /** 构造用于展示的通用弹窗请求，所有标题/正文/字段/按钮文案均支持模板变量替换。 */
    fun buildPopupRequest(
        inputName: String,
        target: AppMonitorTargetConfig,
        popup: AppMonitorPopupConfig,
        result: AppCheckTargetResult,
        kind: AppMonitorPopupKind,
        nowMs: Long = result.checkedAtMs,
    ): PopupRequest {
        val vars = buildTemplateVars(target, popup, result, kind, nowMs)
        val isWarning = kind == AppMonitorPopupKind.WARNING
        val title = renderTemplate(if (isWarning) popup.warningTitle else popup.onlineTitle, vars)
        val message = renderTemplate(if (isWarning) popup.warningMessage else popup.onlineMessage, vars)

        val fields =
            if (popup.fields.isNotEmpty()) {
                popup.fields.map { f ->
                    PopupField(
                        key = renderTemplate(f.key, vars),
                        value = renderTemplate(f.value, vars),
                    )
                }
            } else {
                buildDefaultFields(target, result, vars)
            }

        val actions = mutableListOf<PopupAction>()
        // 目标应用未安装或已禁用时不再提供无意义的「打开应用」按钮
        val hasOpenApp = popup.showOpenApp && target.packageName.isNotBlank() && !result.invalidTarget
        if (hasOpenApp) {
            actions +=
                PopupAction(
                    id = ACTION_OPEN_APP,
                    label = renderTemplate(popup.openAppLabel, vars),
                    primary = isWarning,
                )
        }
        if (popup.showRecheck) {
            actions +=
                PopupAction(
                    id = ACTION_RECHECK,
                    label = renderTemplate(popup.recheckLabel, vars),
                    primary = !isWarning || !hasOpenApp,
                )
        }
        if (popup.showSnooze) {
            actions +=
                PopupAction(
                    id = ACTION_SNOOZE,
                    label = renderTemplate(popup.snoozeLabel, vars),
                    primary = false,
                )
        }
        if (actions.isEmpty()) {
            actions +=
                PopupAction(
                    id = ACTION_DISMISS,
                    label = renderTemplate(popup.dismissLabel, vars),
                    primary = true,
                )
        }

        return PopupRequest(
            requestId = UUID.randomUUID().toString(),
            mode = PopupMode.CARD,
            title = title,
            message = message,
            fields = fields,
            actions = actions,
            dismissible = true,
            waitForResult = true,
            timeoutMs = 5 * 60_000L,
            tag = "app_monitor:$inputName:${target.id}",
        )
    }

    /** 构造推送给规则引擎的结构化 JSON 事件负载。 */
    fun buildEventPayload(
        inputName: String,
        deviceName: String,
        target: AppMonitorTargetConfig,
        result: AppCheckTargetResult,
        prevStatus: String?,
        popupKind: AppMonitorPopupKind?,
        nowMs: Long,
    ): JSONObject =
        JSONObject().apply {
            put("type", "app_monitor")
            put("input", inputName)
            put("device", deviceName)
            put("t", nowMs / 1000.0)
            put("targetId", target.id)
            put("name", target.name)
            put("packageName", target.packageName)
            put("status", result.status)
            put("statusText", statusLabel(result.status))
            put("invalidTarget", result.invalidTarget)
            put("probeWarning", result.probeWarning ?: JSONObject.NULL)
            put("previousStatus", prevStatus ?: JSONObject.NULL)
            put("healthy", result.status == "healthy")
            put("changed", prevStatus != null && prevStatus != result.status)
            put("summary", result.summary)
            put("popupTriggered", popupKind != null)
            put("popupKind", popupKind?.wireValue ?: JSONObject.NULL)
            put("installed", result.installed)
            put("versionName", result.versionName ?: JSONObject.NULL)
            put("appEnabled", result.appEnabled)
            put("forceStopped", result.forceStopped)
            put("ongoingNotificationCount", result.ongoingNotificationCount)
            put("activeNotificationCount", result.activeNotificationCount)
            put("resolvedFilePath", result.resolvedFilePath ?: JSONObject.NULL)
            put("fileExists", result.fileExists ?: JSONObject.NULL)
            put("fileAgeSeconds", result.fileAgeSeconds ?: JSONObject.NULL)
            put("fileFresh", result.fileFresh ?: JSONObject.NULL)
            put("tcpReachable", result.tcpReachable ?: JSONObject.NULL)
            put("tcpLatencyMs", result.tcpLatencyMs ?: JSONObject.NULL)
            put("tcpError", result.tcpError ?: JSONObject.NULL)
            put("checkedAtMs", result.checkedAtMs)
        }

    internal fun renderTemplate(template: String, vars: Map<String, String>): String =
        PLACEHOLDER_REGEX.replace(template) { match ->
            val key = match.groupValues[1]
            vars[key] ?: match.value
        }

    internal fun statusLabel(status: String): String =
        when (status) {
            "healthy" -> "正常在线"
            "warning" -> "告警"
            "stopped" -> "异常/未运行"
            else -> status
        }

    private fun buildTemplateVars(
        target: AppMonitorTargetConfig,
        popup: AppMonitorPopupConfig,
        result: AppCheckTargetResult,
        kind: AppMonitorPopupKind,
        nowMs: Long,
    ): Map<String, String> {
        val checkedAt = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(nowMs))
        val snoozeMin = ((popup.snoozeDurationMs + 59_999L) / 60_000L).coerceAtLeast(1L)
        val repeatMin = ((popup.repeatIntervalMs + 59_999L) / 60_000L).coerceAtLeast(1L)
        return mapOf(
            "id" to target.id,
            "name" to target.name,
            "packageName" to target.packageName,
            "status" to result.status,
            "statusText" to statusLabel(result.status),
            "summary" to result.summary,
            "versionName" to result.versionName.orEmpty(),
            "resolvedFilePath" to result.resolvedFilePath.orEmpty(),
            "fileAgeSeconds" to (result.fileAgeSeconds?.toString() ?: "-"),
            "fileExists" to (result.fileExists?.toString() ?: "-"),
            "tcpReachable" to (result.tcpReachable?.toString() ?: "-"),
            "tcpLatencyMs" to (result.tcpLatencyMs?.toString() ?: "-"),
            "tcpError" to result.tcpError.orEmpty(),
            "ongoingNotificationCount" to result.ongoingNotificationCount.toString(),
            "notificationTitles" to result.notificationTitles.joinToString(" | "),
            "checkedAt" to checkedAt,
            "snoozeMinutes" to snoozeMin.toString(),
            "repeatMinutes" to repeatMin.toString(),
            "kind" to kind.wireValue,
        )
    }

    private fun buildDefaultFields(
        target: AppMonitorTargetConfig,
        result: AppCheckTargetResult,
        vars: Map<String, String>,
    ): List<PopupField> =
        buildList {
            add(PopupField("当前状态", "${statusLabel(result.status)} (${result.status})"))
            if (result.summary.isNotBlank()) {
                add(PopupField("检查摘要", result.summary))
            }
            if (target.packageName.isNotBlank()) {
                val ver = result.versionName?.let { " v$it" } ?: ""
                add(PopupField("应用包名", "${target.packageName}$ver"))
            }
            result.resolvedFilePath?.let { path ->
                val fileDesc =
                    when {
                        result.fileExists != true -> "不存在"
                        result.fileAgeSeconds != null -> "${result.fileAgeSeconds} 秒前更新"
                        else -> "存在"
                    }
                add(PopupField("文件状态", "$fileDesc ($path)"))
            }
            if (target.tcpPort > 0) {
                val host = target.tcpHost.ifBlank { "127.0.0.1" }
                val tcpDesc =
                    if (result.tcpReachable == true) {
                        "可达 (${result.tcpLatencyMs}ms)"
                    } else {
                        "不可达 (${result.tcpError ?: "失败"})"
                    }
                add(PopupField("TCP $host:${target.tcpPort}", tcpDesc))
            }
            add(PopupField("检查时间", vars["checkedAt"].orEmpty()))
        }
}

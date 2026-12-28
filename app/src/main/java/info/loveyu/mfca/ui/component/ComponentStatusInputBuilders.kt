package info.loveyu.mfca.ui.component

import android.content.Context
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.AppMonitorInputConfig
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.NotificationInputConfig
import info.loveyu.mfca.config.models.SystemInputConfig
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.config.models.Udp2RawInputConfig
import info.loveyu.mfca.input.http.HttpInput
import info.loveyu.mfca.input.http.HttpVirtualInput
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.syncthing.SyncthingControlMode
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.tools.AppRuntimeCheckTool
import info.loveyu.mfca.tools.LocalAppCheckScheduler
import info.loveyu.mfca.util.network.NetworkChecker

internal fun buildHttpInputStatus(
    context: Context,
    appConfig: AppConfig,
    httpConfig: HttpInputConfig
): ComponentStatus {
    val enableResult =
        NetworkChecker.getEnableReason(context, httpConfig.whenCondition, httpConfig.deny)
    val input = InputManager.getInput(httpConfig.name, httpConfig.linkId)
    val parsedConfig = when (input) {
        is HttpInput -> input.getParsedConfig()
        is HttpVirtualInput -> input.getParsedConfig()
        else -> parseHttpInputConfigSafely(httpConfig)
    }
    val sharedServerError =
        httpConfig.linkId?.let(InputManager::getSharedHttpInputError)
    val errorMessages = listOfNotNull(input?.getError(), sharedServerError).distinct()
    val error = errorMessages.takeIf { it.isNotEmpty() }?.joinToString("\n")
    val isRunning = if (httpConfig.linkId != null) {
        InputManager.getSharedHttpInputState(httpConfig.linkId) && input?.hasFatalError() != true
    } else {
        input?.isRunning() ?: false
    }
    val listenDsn = if (httpConfig.linkId != null) {
        appConfig.links.find { it.id == httpConfig.linkId }?.dsn
    } else {
        httpConfig.dsn
    }
    val accessInfo = parseHttpAccessInfo(listenDsn, httpConfig.paths)
    val details = buildString {
        if (httpConfig.linkId != null) {
            append("Shared Server: ${httpConfig.linkId}")
        } else if (parsedConfig != null) {
            append("Listen Host: ${parsedConfig.listen}")
        }
        appendHttpAccessDetails(accessInfo)
        append(
            "\nPaths: ${if (httpConfig.paths.isNotEmpty()) httpConfig.paths.joinToString() else "*"}"
        )
        if (!parsedConfig?.methods.isNullOrEmpty()) {
            append("\nMethods: ${parsedConfig?.methods?.joinToString()}")
        }
        val authMethods = mutableListOf<String>()
        parsedConfig?.basicAuth?.let { authMethods.add("basic") }
        parsedConfig?.bearerAuth?.let { authMethods.add("bearer") }
        parsedConfig?.queryAuth?.let { authMethods.add("query") }
        parsedConfig?.cookieAuth?.let { authMethods.add("cookie") }
        if (authMethods.isNotEmpty()) {
            append("\nAuth: ${authMethods.joinToString(", ")}")
        }
        if (!parsedConfig?.allowIps.isNullOrEmpty()) {
            append("\nAllow IPs: ${parsedConfig?.allowIps?.joinToString()}")
        }
        if (!parsedConfig?.denyIps.isNullOrEmpty()) {
            append("\nDeny IPs: ${parsedConfig?.denyIps?.joinToString()}")
        }
        if (httpConfig.whenCondition != null || httpConfig.deny != null) {
            append(
                "\n\n${NetworkChecker.getMatchedConditions(context, httpConfig.whenCondition, httpConfig.deny)}"
            )
        }
    }
    return ComponentStatus(
        id = if (httpConfig.linkId != null) "${httpConfig.name}@${httpConfig.linkId}" else httpConfig.name,
        name = httpConfig.name,
        type = ComponentType.HTTP_INPUT,
        isEnabled = enableResult.enabled,
        isRunning = isRunning,
        notEnabledReason = enableResult.reason,
        details = details,
        error = error,
        copyableLinks = accessInfo.accessUrls
    )
}

internal fun buildLinkInputStatus(
    context: Context,
    config: LinkInputConfig,
    linkId: String,
    includeLinkIdInName: Boolean
): ComponentStatus {
    val inputEnableResult =
        NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    val linkConfig = LinkManager.getLinkConfig(linkId)
    val linkEnableResult = if (linkConfig != null) {
        NetworkChecker.getEnableReason(context, linkConfig.whenCondition, linkConfig.deny)
    } else {
        NetworkChecker.EnableResult(enabled = false, reason = "Link $linkId not found")
    }
    val input = InputManager.getInput(config.name, linkId)
    val linkConnected = LinkManager.getLink(linkId)?.isConnected() ?: false
    val isEnabled = inputEnableResult.enabled && linkEnableResult.enabled
    val notEnabledReason = when {
        !inputEnableResult.enabled -> inputEnableResult.reason
        !linkEnableResult.enabled -> linkEnableResult.reason
        !linkConnected -> "Link $linkId not connected"
        else -> null
    }
    val details = buildString {
        append("Link: $linkId")
        append("\nRole: ${config.role}")
        config.topic?.let { append("\nTopic: $it") }
        config.topics?.let { append("\nTopics: ${it.joinToString()}") }
        config.excludeTopics?.takeIf { it.isNotEmpty() }?.let {
            append("\nExclude: ${it.joinToString()}")
        }
        if (!linkConnected) {
            append("\n⚠ Link not connected")
        }
        if (config.whenCondition != null || config.deny != null) {
            append("\n\nInput Conditions:")
            append(
                "\n${NetworkChecker.getMatchedConditions(context, config.whenCondition, config.deny)}"
            )
        }
        if (linkConfig?.whenCondition != null || linkConfig?.deny != null) {
            append("\n\nLink Conditions:")
            append(
                "\n${NetworkChecker.getMatchedConditions(context, linkConfig?.whenCondition, linkConfig?.deny)}"
            )
        }
    }
    return ComponentStatus(
        id = "${config.name}@$linkId",
        name = if (includeLinkIdInName) "${config.name} · $linkId" else config.name,
        type = ComponentType.LINK_INPUT,
        isEnabled = isEnabled,
        isRunning = (input?.isRunning() == true) && linkConnected,
        notEnabledReason = notEnabledReason,
        details = details
    )
}

internal fun buildUdp2RawInputStatus(
    context: Context,
    config: Udp2RawInputConfig
): ComponentStatus {
    val input = InputManager.getInput(config.name)
    val networkEnableResult =
        NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    val isEnabled = config.enabled && networkEnableResult.enabled
    val notEnabledReason = when {
        !config.enabled -> "Input disabled"
        !networkEnableResult.enabled -> networkEnableResult.reason
        else -> null
    }
    val resolvedRemote =
        (input as? info.loveyu.mfca.input.Udp2RawInput)?.getResolvedRemote()
    val details = buildString {
        append("Type: udp2raw")
        if (config.dsn != null) {
            append("\nDSN: ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(config.dsn)}")
        }
        if (config.args.isNotEmpty()) {
            append("\nArgs: ${info.loveyu.mfca.util.SensitiveRedactor.redactCliArgs(config.args)}")
        } else if (config.dsn == null) {
            append("\nArgs: (none)")
        }
        resolvedRemote?.let { append("\nResolved: $it") }
        if (config.whenCondition != null || config.deny != null) {
            append(
                "\n\n${NetworkChecker.getMatchedConditions(context, config.whenCondition, config.deny)}"
            )
        }
    }
    return ComponentStatus(
        id = config.name,
        name = config.name,
        type = ComponentType.UDP2RAW,
        isEnabled = isEnabled,
        isRunning = input?.isRunning() ?: false,
        notEnabledReason = notEnabledReason,
        details = details,
        error = input?.getError()
    )
}

internal fun buildNotificationInputStatus(
    context: Context,
    config: NotificationInputConfig,
): ComponentStatus {
    val input = InputManager.getInput(config.name)
    val enableResult = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    val listenerConnected = NotificationCaptureService.isConnected
    val details = buildString {
        append("Type: notification")
        append("\nListener Connected: $listenerConnected")
        config.deviceName?.let { append("\nDevice: $it") }
        append("\nExtract Icon: ${config.extractIcon}")
        append("\nHistory Limit: ${config.historyLimit}")
    }
    return ComponentStatus(
        id = config.name,
        name = config.name,
        type = ComponentType.SYSTEM_INPUT,
        isEnabled = enableResult.enabled,
        isRunning = (input?.isRunning() ?: false) && listenerConnected,
        notEnabledReason = enableResult.reason,
        details = details,
        error = input?.getError(),
    )
}

internal fun buildActionInputStatus(
    context: Context,
    config: ActionInputConfig,
): ComponentStatus {
    val input = InputManager.getInput(config.name)
    val enableResult = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    return ComponentStatus(
        id = config.name,
        name = config.name,
        type = ComponentType.SYSTEM_INPUT,
        isEnabled = enableResult.enabled,
        isRunning = input?.isRunning() ?: false,
        notEnabledReason = enableResult.reason,
        details = "Type: action (clipboard / latest image)",
        error = input?.getError(),
    )
}

internal fun buildSystemInputStatus(
    context: Context,
    config: SystemInputConfig,
): ComponentStatus {
    val input = InputManager.getInput(config.name)
    val enableResult = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    val enabledCollectors =
        buildList {
            if (config.sms.received) add("sms-received")
            if (config.sms.sent) add("sms-send")
            if (config.call.incoming) add("in-call")
            if (config.call.outgoing) add("out-call")
            if (config.network.wifi) add("wifi")
            if (config.network.bluetooth) add("bluetooth")
            if (config.wifiScan.enabled) add("wifiScan")
            if (config.cellTower.enabled) add("cellTower")
        }
    return ComponentStatus(
        id = config.name,
        name = config.name,
        type = ComponentType.SYSTEM_INPUT,
        isEnabled = enableResult.enabled,
        isRunning = input?.isRunning() ?: false,
        notEnabledReason = enableResult.reason,
        details = "Type: system\nCollectors: ${enabledCollectors.joinToString(", ").ifEmpty { "none" }}",
        error = input?.getError(),
    )
}

internal fun buildAppMonitorInputStatus(
    context: Context,
    config: AppMonitorInputConfig,
): ComponentStatus {
    val input = InputManager.getInput(config.name)
    val networkEnable = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
    val isEnabled = config.enabled && networkEnable.enabled
    val notEnabledReason =
        when {
            !config.enabled -> "Input disabled"
            !networkEnable.enabled -> networkEnable.reason
            else -> null
        }
    val enabledCount = config.targets.count { it.enabled }
    val targetNames = config.targets.joinToString(", ") { it.name }.ifEmpty { "none" }
    val details =
        buildString {
            append("Type: appMonitor")
            append("\nTargets: $enabledCount/${config.targets.size} ($targetNames)")
            append("\nDefault Interval: ${config.checkIntervalMs / 1000L}s")
            if (config.whenCondition != null || config.deny != null) {
                append("\n\n${NetworkChecker.getMatchedConditions(context, config.whenCondition, config.deny)}")
            }
        }
    return ComponentStatus(
        id = config.name,
        name = config.name,
        type = ComponentType.SYSTEM_INPUT,
        isEnabled = isEnabled,
        isRunning = input?.isRunning() ?: false,
        notEnabledReason = notEnabledReason,
        details = details,
        error = input?.getError(),
    )
}

/** 构建本地程序运行状态检查清单组件状态（清单为空时返回 null，不产生额外噪声）。 */
internal fun buildLocalAppCheckStatus(context: Context): ComponentStatus? {
    val allTargets = AppRuntimeCheckTool.listTargets(context)
    if (allTargets.isEmpty()) return null
    val enabledTargets = allTargets.filter { it.enabled }
    val problems = LocalAppCheckScheduler.getCurrentProblemResults()
    val errorSummary =
        problems
            .map { r ->
                val prefix = if (r.invalidTarget) "[失效] " else ""
                "$prefix${r.target.name}: ${r.summary}"
            }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("; ")
    val details =
        buildString {
            append("Type: localAppCheck")
            append("\nTargets: ${enabledTargets.size}/${allTargets.size} (${allTargets.joinToString(", ") { it.name }})")
            append("\nInterval: ${LocalAppCheckScheduler.CHECK_INTERVAL_MS / 1000L}s")
            if (LocalAppCheckScheduler.lastCheckedAtMs() == 0L && enabledTargets.isNotEmpty()) {
                append("\nStatus: 待首次巡检")
            }
            if (problems.isNotEmpty()) {
                append("\nProblems: ${problems.size}")
            }
        }
    return ComponentStatus(
        id = "local_app_check",
        name = "程序状态检查",
        type = ComponentType.SYSTEM_INPUT,
        isEnabled = enabledTargets.isNotEmpty(),
        isRunning = enabledTargets.isNotEmpty() && LocalAppCheckScheduler.isRunning(),
        notEnabledReason = if (enabledTargets.isEmpty()) "所有检查项已禁用" else null,
        details = details,
        error = errorSummary,
    )
}

/** 构建内置 Syncthing 核心插件组件状态（零阻塞轻量快照，尊重条件停服与手动模式）。 */
internal fun buildSyncthingComponentStatus(
    context: Context,
    config: SyncthingConfig,
): ComponentStatus {
    val summary = SyncthingPluginManager.getLightweightPluginSummary(context)
    val networkEnable = NetworkChecker.getEnableReason(context, config.whenCondition, config.denyCondition)
    val isEnabled =
        when (summary.controlMode) {
            SyncthingControlMode.FORCE_STOP -> false
            SyncthingControlMode.FORCE_START -> true
            SyncthingControlMode.AUTO -> networkEnable.enabled
        }
    val notEnabledReason =
        when {
            summary.controlMode == SyncthingControlMode.FORCE_STOP -> "已手动强制关闭"
            summary.controlMode == SyncthingControlMode.AUTO && !networkEnable.enabled -> networkEnable.reason
            !summary.installed -> "核心插件未安装"
            !summary.running -> "服务未运行"
            else -> null
        }
    val details =
        buildString {
            append("Type: syncthing")
            append("\nMode: ${summary.controlMode.key}")
            append("\nGUI Port: ${summary.guiPort}")
            summary.version?.takeIf { it.isNotBlank() }?.let { append("\nVersion: $it") }
            if (config.whenCondition != null || config.denyCondition != null) {
                append("\n\n${NetworkChecker.getMatchedConditions(context, config.whenCondition, config.denyCondition)}")
            }
        }
    return ComponentStatus(
        id = "syncthing_core",
        name = "Syncthing",
        type = ComponentType.PLUGIN,
        isEnabled = isEnabled,
        isRunning = summary.running,
        notEnabledReason = notEnabledReason,
        details = details,
        error = summary.error?.takeIf { it.isNotBlank() },
    )
}

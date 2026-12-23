package info.loveyu.mfca.ui.component

import android.content.Context
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.service.ForwardService

internal val forwardServiceCurrentConfig: AppConfig?
    get() = ForwardService.currentConfig

/**
 * 汇总系统组件实时状态。
 *
 * @param includeExtensions 为 true 时额外纳入原生插件槽位（PLUGIN）与 QuickJS 脚本（SCRIPT）；
 *   默认 false，保持远程调试 API（`/api/debug/components`）与流程图拓扑的原有契约不变。
 */
fun getAllComponentStatuses(
    context: Context,
    includeExtensions: Boolean = false,
): List<ComponentStatus> {
    val statuses = mutableListOf<ComponentStatus>()
    getConfiguredLinkStatuses(context).forEach(statuses::add)
    forwardServiceCurrentConfig?.let { appConfig ->
        appConfig.inputs.http.forEach { httpConfig ->
            statuses.add(buildHttpInputStatus(context, appConfig, httpConfig))
        }
        appConfig.inputs.link.forEach { linkInputConfig ->
            val targetLinkIds =
                if (linkInputConfig.linkIds.isNotEmpty()) {
                    linkInputConfig.linkIds
                } else {
                    listOf(linkInputConfig.linkId)
                }
            targetLinkIds.forEach { linkId ->
                statuses.add(
                    buildLinkInputStatus(
                        context = context,
                        config = linkInputConfig,
                        linkId = linkId,
                        includeLinkIdInName = targetLinkIds.size > 1,
                    ),
                )
            }
        }
        appConfig.inputs.udp2raw.forEach { udp2rawConfig ->
            statuses.add(buildUdp2RawInputStatus(context, udp2rawConfig))
        }
        appConfig.inputs.notification.forEach { notiConfig ->
            statuses.add(buildNotificationInputStatus(context, notiConfig))
        }
        appConfig.inputs.action.forEach { actionConfig ->
            statuses.add(buildActionInputStatus(context, actionConfig))
        }
        appConfig.inputs.system.forEach { systemConfig ->
            statuses.add(buildSystemInputStatus(context, systemConfig))
        }
        appConfig.inputs.appMonitor.forEach { monitorConfig ->
            statuses.add(buildAppMonitorInputStatus(context, monitorConfig))
        }
        if (appConfig.syncthing.enabled) {
            statuses.add(buildSyncthingComponentStatus(context, appConfig.syncthing))
        }
        appConfig.rules.forEach { ruleConfig -> statuses.add(buildRuleStatus(context, ruleConfig)) }
        appConfig.outputs.http.forEach { httpOutputConfig ->
            statuses.add(buildHttpOutputStatus(context, httpOutputConfig))
        }
        appConfig.outputs.link.forEach { linkOutputConfig ->
            statuses.add(buildLinkOutputStatus(context, linkOutputConfig))
        }
        appConfig.outputs.internal.forEach { internalOutputConfig ->
            statuses.add(buildInternalOutputStatus(context, internalOutputConfig))
        }
    }
    buildLocalAppCheckStatus(context)?.let(statuses::add)
    QueueManager.getAllQueues().forEach { (_, queue) -> statuses.add(buildQueueStatus(queue)) }
    if (includeExtensions) {
        statuses.addAll(buildPluginStatuses(context, forwardServiceCurrentConfig))
        statuses.addAll(buildScriptStatuses(context))
    }
    return statuses
}

fun getGroupedComponentStatuses(
    context: Context,
    includeExtensions: Boolean = false,
): List<Pair<ComponentType, List<ComponentStatus>>> =
    getAllComponentStatuses(context, includeExtensions = includeExtensions)
        .groupBy { it.type }
        .toList()
        .sortedBy { getComponentTypeOrder(it.first) }

fun getEnabledAndDisabledComponents(
    context: Context,
): Pair<List<ComponentStatus>, List<ComponentStatus>> {
    val all = getAllComponentStatuses(context)
    val enabled = all.filter { it.isEnabled }
    val disabled = all.filter { !it.isEnabled }
    return Pair(enabled, disabled)
}

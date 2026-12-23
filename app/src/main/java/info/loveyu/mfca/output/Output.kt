package info.loveyu.mfca.output

import android.content.Context
import info.loveyu.mfca.config.models.OutputFormatStep
import info.loveyu.mfca.config.models.QueueRefConfig
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 输出目标接口
 */
interface Output {
    val name: String
    val type: OutputType

    /** 输出前的数据/header 格式化步骤（null 表示不处理） */
    val formatSteps: List<OutputFormatStep>?
        get() = null

    /** 输出关联的队列配置（null 表示不使用队列，直接发送） */
    val queueRef: QueueRefConfig?
        get() = null

    fun send(item: QueueItem, callback: ((Boolean) -> Unit)? = null)
    fun isAvailable(): Boolean

    /** 释放输出持有的协程作用域、连接池或文件句柄（配置重载/停服时由 OutputManager 统一调用）。 */
    fun shutdown() {}

    /**
     * 返回输出当前不可用的具体诊断原因；可用时返回 null。
     */
    fun unavailableReason(): String? = if (isAvailable()) null else "output unavailable"
}

/**
 * 统一解析基于 Link 的输出不可用原因（输出网络条件 / Link 网络条件 / Link 连接状态）。
 */
internal fun resolveLinkOutputUnavailableReason(
    context: Context,
    outputWhen: String?,
    outputDeny: String?,
    linkId: String,
    hasLinkInstance: Boolean,
    isLinkConnected: Boolean,
): String? {
    val outputNet = NetworkChecker.getEnableReason(context, outputWhen, outputDeny)
    if (!outputNet.enabled) {
        return "output 网络条件不满足: ${outputNet.reason ?: "disabled"}"
    }
    val linkConfig = LinkManager.getLinkConfig(linkId)
    if (linkConfig == null) {
        return "link [$linkId] 未找到"
    }
    val linkNet = NetworkChecker.getEnableReason(context, linkConfig.whenCondition, linkConfig.deny)
    if (!linkNet.enabled) {
        return "link [$linkId] 网络条件不满足: ${linkNet.reason ?: "disabled"}"
    }
    if (!hasLinkInstance) {
        return "link [$linkId] 未初始化"
    }
    if (!isLinkConnected) {
        return "link [$linkId] 未连接"
    }
    return null
}

/**
 * 输出类型
 */
enum class OutputType {
    http, mqtt, websocket, tcp, internal
}

/**
 * 输出结果
 */
sealed class OutputResult {
    data class Success(val responseCode: Int = 200) : OutputResult()
    data class Failure(
        val error: String,
        val exception: Exception? = null,
        val retryable: Boolean = true,
    ) : OutputResult()
    object Unavailable : OutputResult()
}

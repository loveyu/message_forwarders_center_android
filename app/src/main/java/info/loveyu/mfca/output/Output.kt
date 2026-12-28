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

    /**
     * 当常规 [isAvailable] 为 false（例如 Link 暂时未连接）但网络条件满足且已配置队列/失败队列时，
     * 允许规则引擎放行进入队列或 onFailureQueue 异步补偿，避免断链重连窗口静默丢消息。
     */
    fun canQueueWhenUnavailable(): Boolean = false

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

/** 对退避延迟施加 ±20% 随机抖动，打散突发失败后的同步重试惊群。 */
internal fun applyRetryJitterMs(
    delayMs: Long,
    jitterRatio: Double = 0.2,
    randomUnit: Double = java.util.concurrent.ThreadLocalRandom.current().nextDouble(),
): Long {
    val safeDelay = delayMs.coerceAtLeast(100L)
    val clampedRatio = jitterRatio.coerceIn(0.0, 0.5)
    val factor = 1.0 - clampedRatio + (randomUnit.coerceIn(0.0, 1.0) * 2.0 * clampedRatio)
    return (safeDelay * factor).toLong().coerceAtLeast(100L)
}

/** 轻度指数退避（最多放大 8 倍，上限 [maxBackoffMs]）并附加随机抖动。 */
internal fun computeJitteredRetryDelayMs(
    baseIntervalMs: Long,
    attempt: Int,
    maxBackoffMs: Long = 30_000L,
): Long {
    val safeBase = baseIntervalMs.coerceAtLeast(100L)
    val shift = (attempt - 1).coerceIn(0, 3)
    val mult = 1L shl shift
    val baseBackoff = if (safeBase > maxBackoffMs / mult) maxBackoffMs else minOf(safeBase * mult, maxBackoffMs)
    return applyRetryJitterMs(baseBackoff)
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

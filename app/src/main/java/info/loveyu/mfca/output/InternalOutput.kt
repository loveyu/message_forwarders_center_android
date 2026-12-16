package info.loveyu.mfca.output

import android.content.Context
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 内部输出接口
 */
interface InternalOutput : Output {
    override val name: String
    val internalContext: Context
    val internalConfig: InternalOutputConfig
    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?)
    override fun isAvailable(): Boolean =
        NetworkChecker.shouldEnable(internalContext, internalConfig.whenCondition, internalConfig.deny)

    override fun unavailableReason(): String? {
        val eval = NetworkChecker.getEnableReason(internalContext, internalConfig.whenCondition, internalConfig.deny)
        return if (eval.enabled) null else "output 网络条件不满足: ${eval.reason ?: "disabled"}"
    }
}

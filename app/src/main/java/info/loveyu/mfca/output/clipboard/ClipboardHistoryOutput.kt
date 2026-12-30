package info.loveyu.mfca.output.clipboard

import android.content.Context
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.clipboard.detectContentType
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.LogManager

class ClipboardHistoryOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config

    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val historyDbHelper = ClipboardHistoryDbHelper.getInstance(context)

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        if (!isAvailable()) {
            LogManager.logDebug("CLIPBOARD", "[$name] Skipping: network conditions not met")
            callback?.invoke(false)
            return
        }
        try {
            val text = item.text
            val contentType = detectContentType(text)
            historyDbHelper.insertOrUpdate(text, contentType)
            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("CLIPBOARD", "History recorded: $name (len=${text.length}, type=$contentType)")
            }
            callback?.invoke(true)
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "ClipboardHistory failed: $name - ${e.message}")
            callback?.invoke(false)
        }
    }
}

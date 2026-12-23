package info.loveyu.mfca.input.action

import android.os.Build
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 手动快捷动作输入源（如通知栏「发剪贴板」「发图片」按钮触发）。
 */
class ActionInput(
    private val config: ActionInputConfig,
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.action

    private val lifecycleLock = Any()
    @Volatile
    private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null

    companion object {
        const val TYPE_CLIPBOARD_TEXT = "clipboardText"
        const val TYPE_CLIPBOARD_IMAGE = "clipboardImage"
        const val TYPE_LATEST_IMAGE = "latestImage"

        private val activeInputs = CopyOnWriteArrayList<ActionInput>()

        /**
         * 向所有已启动的 ActionInput 投递快捷动作事件，返回接收该事件的输入源数量。
         */
        fun emitAction(
            actionType: String,
            content: String,
            mimeType: String? = null,
            fileName: String? = null,
        ): Int {
            var count = 0
            for (input in activeInputs) {
                if (input.emit(actionType, content, mimeType, fileName)) {
                    count++
                }
            }
            return count
        }
    }

    override fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            activeInputs.add(this)
            LogManager.logDebug("ACTION_INPUT", "[$inputName] ActionInput started")
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            if (!running) return
            running = false
            activeInputs.remove(this)
            LogManager.logDebug("ACTION_INPUT", "[$inputName] ActionInput stopped")
        }
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    private fun emit(
        actionType: String,
        content: String,
        mimeType: String?,
        fileName: String?,
    ): Boolean {
        if (!running) return false
        val listener = messageListener ?: return false
        val deviceName = config.deviceName?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "android")
        val json =
            JSONObject().apply {
                put("type", actionType)
                put("content", content)
                put("deviceName", deviceName)
                mimeType?.let { put("mimeType", it) }
                fileName?.let { put("fileName", it) }
            }
        listener.invoke(
            InputMessage(
                source = inputName,
                data = json.toString().toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json"),
                metadata = mapOf("actionType" to actionType),
            ),
        )
        return true
    }
}

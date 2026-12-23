package info.loveyu.mfca.input.tcp

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.util.LogManager

/**
 * TCP 消费者输入
 */
class TcpInput(
    private val config: LinkInputConfig
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.tcp

    private val lifecycleLock = Any()
    @Volatile private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null

    private val tcpLink: info.loveyu.mfca.link.TcpLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.TcpLink

    override fun start() {
        val link =
            synchronized(lifecycleLock) {
                if (running) return
                val l = tcpLink ?: run {
                    LogManager.logError("TCP", "Link not found: ${config.linkId} for input: $inputName")
                    return
                }
                running = true
                l
            }

        link.setOnMessageListener { data ->
            if (!running) return@setOnMessageListener
            val message = InputMessage(
                source = inputName,
                data = data,
                headers = emptyMap()
            )
            LogManager.logDebug("TCP", "Message received for $inputName (${data.size} bytes)")
            if (messageListener != null) {
                messageListener!!.invoke(message)
            } else {
                LogManager.logWarn("TCP", "No message listener for $inputName, message dropped")
            }
        }

        if (!link.isConnected()) {
            link.connect()
        }

        LogManager.logDebug("TCP", "TCP input started: $inputName")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
        }
        LogManager.logDebug("TCP", "TCP input stopped: $inputName")
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }
}

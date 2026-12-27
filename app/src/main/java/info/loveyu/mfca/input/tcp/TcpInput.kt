package info.loveyu.mfca.input.tcp

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.link.TcpLink
import info.loveyu.mfca.util.LogManager

/**
 * TCP 消费者输入
 */
class TcpInput(
    private val config: LinkInputConfig,
    private val linkProvider: (String) -> TcpLink? = { LinkManager.getLink(it) as? TcpLink },
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.tcp

    private val lifecycleLock = Any()
    @Volatile private var running = false
    @Volatile private var lifecycleGen = 0L
    private var registeredLink: TcpLink? = null
    private var messageListener: ((InputMessage) -> Unit)? = null

    private val tcpLink: TcpLink?
        get() = linkProvider(config.linkId)

    override fun start() {
        val link: TcpLink
        val myGen: Long
        synchronized(lifecycleLock) {
            if (running) return
            link = tcpLink ?: run {
                LogManager.logError("TCP", "Link not found: ${config.linkId} for input: $inputName")
                return
            }
            running = true
            myGen = ++lifecycleGen
            registeredLink = link
            link.addOnMessageListener(inputName) { data ->
                if (!running || lifecycleGen != myGen) return@addOnMessageListener
                val message = InputMessage(
                    source = inputName,
                    data = data,
                    headers = emptyMap(),
                )
                LogManager.logDebug("TCP", "Message received for $inputName (${data.size} bytes)")
                val listener = messageListener
                if (listener != null) {
                    listener.invoke(message)
                } else {
                    LogManager.logWarn("TCP", "No message listener for $inputName, message dropped")
                }
            }
        }

        if (!running || lifecycleGen != myGen) return
        if (!link.isConnected()) {
            LinkManager.requestConnectAsync(link)
        }

        LogManager.logDebug("TCP", "TCP input started: $inputName")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            lifecycleGen++
            val linkToUnregister = registeredLink ?: tcpLink
            registeredLink = null
            linkToUnregister?.removeOnMessageListener(inputName)
        }
        LogManager.logDebug("TCP", "TCP input stopped: $inputName")
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }
}

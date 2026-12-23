package info.loveyu.mfca.input.tcp

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.GotifyReplaySupport
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.util.LogManager

/**
 * WebSocket 消费者输入
 */
class WebSocketInput(
    private val config: LinkInputConfig
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.websocket

    private val lifecycleLock = Any()
    @Volatile private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null
    @Volatile private var replaySupport: GotifyReplaySupport? = null

    private val wsLink: info.loveyu.mfca.link.WebSocketLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.WebSocketLink

    override fun start() {
        LogManager.logDebug("WSINPUT", "WebSocketInput.start called: inputName=$inputName, linkId=${config.linkId}")
        val link: info.loveyu.mfca.link.WebSocketLink
        val replay: GotifyReplaySupport?
        synchronized(lifecycleLock) {
            if (running) return
            link = wsLink ?: run {
                LogManager.logError("WS", "Link not found: ${config.linkId} for input: $inputName")
                return
            }
            replay = getReplaySupportLocked()
            running = true
        }

        link.setOnMessageListener { data ->
            if (!running) return@setOnMessageListener
            LogManager.logDebug("WSINPUT", "listener invoked: inputName=$inputName")
            if (replay != null) {
                replay.handleRealtimeMessage(data, emptyMap())
            } else {
                val message = InputMessage(
                    source = inputName,
                    data = data,
                    headers = emptyMap()
                )
                LogManager.logDebug("WS", "Message received for $inputName (${data.size} bytes)")
                if (messageListener != null) {
                    messageListener!!.invoke(message)
                } else {
                    LogManager.logWarn("WS", "No message listener for $inputName, message dropped")
                }
            }
        }

        replay?.start()

        if (!link.isConnected()) {
            link.connect()
        }

        LogManager.logDebug("WS", "WebSocket input started: $inputName")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            replaySupport?.stop()
        }
        LogManager.logDebug("WS", "WebSocket input stopped: $inputName")
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        LogManager.logDebug("WSINPUT", "setOnMessageListener called for $inputName")
        messageListener = listener
    }

    private fun getReplaySupportLocked(): GotifyReplaySupport? {
        if (!GotifyReplaySupport.isEnabled(config)) return null
        val context = LinkManager.getContext() ?: return null
        if (replaySupport == null) {
            replaySupport = GotifyReplaySupport(context, config) { message ->
                if (messageListener != null) {
                    messageListener!!.invoke(message)
                } else {
                    LogManager.logWarn("WS", "No message listener for $inputName, replayed message dropped")
                }
            }
        }
        return replaySupport
    }
}

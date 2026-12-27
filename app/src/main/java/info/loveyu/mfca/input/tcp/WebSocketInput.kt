package info.loveyu.mfca.input.tcp

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.GotifyReplaySupport
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.link.WebSocketLink
import info.loveyu.mfca.util.LogManager

/**
 * WebSocket 消费者输入
 */
class WebSocketInput(
    private val config: LinkInputConfig,
    private val linkProvider: (String) -> WebSocketLink? = { LinkManager.getLink(it) as? WebSocketLink },
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.websocket

    private val lifecycleLock = Any()
    @Volatile private var running = false
    @Volatile private var lifecycleGen = 0L
    private var registeredLink: WebSocketLink? = null
    private var messageListener: ((InputMessage) -> Unit)? = null
    @Volatile private var replaySupport: GotifyReplaySupport? = null

    private val wsLink: WebSocketLink?
        get() = linkProvider(config.linkId)

    override fun start() {
        LogManager.logDebug("WSINPUT", "WebSocketInput.start called: inputName=$inputName, linkId=${config.linkId}")
        val link: WebSocketLink
        val replay: GotifyReplaySupport?
        val myGen: Long
        synchronized(lifecycleLock) {
            if (running) return
            link = wsLink ?: run {
                LogManager.logError("WS", "Link not found: ${config.linkId} for input: $inputName")
                return
            }
            replay = getReplaySupportLocked()
            running = true
            myGen = ++lifecycleGen
            registeredLink = link
            link.addOnMessageListener(inputName) { data ->
                if (!running || lifecycleGen != myGen) return@addOnMessageListener
                LogManager.logDebug("WSINPUT", "listener invoked: inputName=$inputName")
                if (replay != null) {
                    replay.handleRealtimeMessage(data, emptyMap())
                } else {
                    val message = InputMessage(
                        source = inputName,
                        data = data,
                        headers = emptyMap(),
                    )
                    LogManager.logDebug("WS", "Message received for $inputName (${data.size} bytes)")
                    val listener = messageListener
                    if (listener != null) {
                        listener.invoke(message)
                    } else {
                        LogManager.logWarn("WS", "No message listener for $inputName, message dropped")
                    }
                }
            }
        }

        if (!running || lifecycleGen != myGen) return
        replay?.start()

        if (!running || lifecycleGen != myGen) return
        if (!link.isConnected()) {
            LinkManager.requestConnectAsync(link)
        }

        LogManager.logDebug("WS", "WebSocket input started: $inputName")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            lifecycleGen++
            val linkToUnregister = registeredLink ?: wsLink
            registeredLink = null
            linkToUnregister?.removeOnMessageListener(inputName)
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
                val listener = messageListener
                if (listener != null) {
                    listener.invoke(message)
                } else {
                    LogManager.logWarn("WS", "No message listener for $inputName, replayed message dropped")
                }
            }
        }
        return replaySupport
    }
}

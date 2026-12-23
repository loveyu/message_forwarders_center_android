package info.loveyu.mfca.input.mqtt

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.GotifyReplaySupport
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.util.LogManager

/**
 * MQTT 消费者输入
 */
class MqttInput(
    private val config: LinkInputConfig
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.mqtt

    private val lifecycleLock = Any()
    @Volatile private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null
    @Volatile private var replaySupport: GotifyReplaySupport? = null

    private val mqttLink: info.loveyu.mfca.link.MqttLink?
        get() = LinkManager.getLink(config.linkId) as? info.loveyu.mfca.link.MqttLink

    // 获取要订阅的主题列表
    private fun getTopicsToSubscribe(): List<String> {
        val topics = config.topics ?: config.topic?.let { listOf(it) } ?: emptyList()
        return topics.filter { topic ->
            config.excludeTopics?.contains(topic) != true
        }
    }

    override fun start() {
        val link: info.loveyu.mfca.link.MqttLink
        val topicsToSubscribe: List<String>
        val qos: Int
        val replay: GotifyReplaySupport?
        synchronized(lifecycleLock) {
            if (running) return
            link = mqttLink ?: run {
                LogManager.logError("MQTT", "Link not found: ${config.linkId} for input: $inputName")
                return
            }
            topicsToSubscribe = getTopicsToSubscribe()
            if (topicsToSubscribe.isEmpty()) {
                LogManager.logWarn("MQTT", "No topics to subscribe for input: $inputName")
                return
            }
            qos = config.qos ?: 1
            // 在注册回调前先完成 replaySupport 初始化并置 running=true，防止并发双建或丢首包/retained
            replay = getReplaySupportLocked()
            running = true
        }

        link.setOnMqttMessageListener { topic, msg ->
            if (!running) return@setOnMqttMessageListener
            // Check exclude_topics filter
            if (config.excludeTopics?.contains(topic) == true) {
                LogManager.logDebug("MQTT", "Excluded topic: $topic for $inputName")
                return@setOnMqttMessageListener
            }

            val headers = mapOf(
                "mqtt_topic" to topic,
                "mqtt_qos" to msg.qos.toString(),
                "mqtt_retained" to msg.isRetained.toString()
            )
            if (replay != null) {
                replay.handleRealtimeMessage(
                    data = msg.payload.copyOf(),
                    headers = headers
                )
            } else {
                val message = InputMessage(
                    source = inputName,
                    data = msg.payload.copyOf(),
                    headers = headers
                )
                LogManager.logDebug("MQTT", "Message received on topic=$topic for $inputName (${msg.payload.size} bytes)")
                if (messageListener != null) {
                    messageListener!!.invoke(message)
                } else {
                    LogManager.logWarn("MQTT", "No message listener for $inputName, message dropped (topic=$topic)")
                }
            }
        }

        replay?.start()

        if (!link.isConnected()) {
            link.connect()
        }

        topicsToSubscribe.forEach { topic ->
            link.subscribe(topic, qos)
        }
        LogManager.logDebug("MQTT", "MQTT input started: $inputName (topics: $topicsToSubscribe, qos: $qos)")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            replaySupport?.stop()
        }
        LogManager.logDebug("MQTT", "MQTT input stopped: $inputName")
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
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
                    LogManager.logWarn("MQTT", "No message listener for $inputName, replayed message dropped")
                }
            }
        }
        return replaySupport
    }
}

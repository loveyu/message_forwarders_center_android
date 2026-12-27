package info.loveyu.mfca.input.mqtt

import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.input.GotifyReplaySupport
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.link.MqttLink
import info.loveyu.mfca.link.mqttTopicMatches
import info.loveyu.mfca.util.LogManager

/**
 * MQTT 消费者输入
 */
class MqttInput(
    private val config: LinkInputConfig,
    private val linkProvider: (String) -> MqttLink? = { LinkManager.getLink(it) as? MqttLink },
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.mqtt

    private val lifecycleLock = Any()
    @Volatile private var running = false
    @Volatile private var lifecycleGen = 0L
    private var registeredLink: MqttLink? = null
    private var messageListener: ((InputMessage) -> Unit)? = null
    @Volatile private var replaySupport: GotifyReplaySupport? = null

    private val mqttLink: MqttLink?
        get() = linkProvider(config.linkId)

    // 获取要订阅的主题列表
    private fun getTopicsToSubscribe(): List<String> {
        val topics = config.topics ?: config.topic?.let { listOf(it) } ?: emptyList()
        return topics.filter { topic ->
            config.excludeTopics?.contains(topic) != true
        }
    }

    override fun start() {
        val link: MqttLink
        val topicsToSubscribe: List<String>
        val qos: Int
        val replay: GotifyReplaySupport?
        val myGen: Long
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
            // 在锁内按 inputName 注册多播监听并递增代次，杜绝 start() 锁外注册与并发 stop() 竞态
            replay = getReplaySupportLocked()
            running = true
            myGen = ++lifecycleGen
            registeredLink = link
            link.addOnMqttMessageListener(inputName) { topic, msg ->
                if (!running || lifecycleGen != myGen) return@addOnMqttMessageListener
                if (topicsToSubscribe.none { pattern -> mqttTopicMatches(pattern, topic) }) {
                    return@addOnMqttMessageListener
                }
                if (config.excludeTopics?.any { pattern -> mqttTopicMatches(pattern, topic) } == true) {
                    LogManager.logDebug("MQTT", "Excluded topic: $topic for $inputName")
                    return@addOnMqttMessageListener
                }

                val headers = mapOf(
                    "mqtt_topic" to topic,
                    "mqtt_qos" to msg.qos.toString(),
                    "mqtt_retained" to msg.isRetained.toString(),
                )
                if (replay != null) {
                    replay.handleRealtimeMessage(
                        data = msg.payload.copyOf(),
                        headers = headers,
                    )
                } else {
                    val message = InputMessage(
                        source = inputName,
                        data = msg.payload.copyOf(),
                        headers = headers,
                    )
                    LogManager.logDebug("MQTT", "Message received on topic=$topic for $inputName (${msg.payload.size} bytes)")
                    val listener = messageListener
                    if (listener != null) {
                        listener.invoke(message)
                    } else {
                        LogManager.logWarn("MQTT", "No message listener for $inputName, message dropped (topic=$topic)")
                    }
                }
            }
        }

        if (!running || lifecycleGen != myGen) return
        replay?.start()

        if (!running || lifecycleGen != myGen) return
        // 先登记订阅表，建连统一交由 LinkManager 异步连接池执行，避免阻塞 appScheduler 导致配置加载超时
        topicsToSubscribe.forEach { topic ->
            link.subscribe(topic, qos)
        }
        if (!link.isConnected()) {
            LinkManager.requestConnectAsync(link)
        }
        LogManager.logDebug("MQTT", "MQTT input started: $inputName (topics: $topicsToSubscribe, qos: $qos)")
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            running = false
            lifecycleGen++
            val linkToUnregister = registeredLink ?: mqttLink
            registeredLink = null
            linkToUnregister?.removeOnMqttMessageListener(inputName)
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
                val listener = messageListener
                if (listener != null) {
                    listener.invoke(message)
                } else {
                    LogManager.logWarn("MQTT", "No message listener for $inputName, replayed message dropped")
                }
            }
        }
        return replaySupport
    }
}

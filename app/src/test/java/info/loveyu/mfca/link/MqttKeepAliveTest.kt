package info.loveyu.mfca.link

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.LinkRole
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.mqtt.MqttInput
import java.util.concurrent.atomic.AtomicInteger
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.MqttToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttKeepAliveTest {

    @Test
    fun `resolveKeepAliveSeconds parses and bounds dsn parameter`() {
        assertEquals(60, MqttLink.resolveKeepAliveSeconds(null))
        assertEquals(60, MqttLink.resolveKeepAliveSeconds("abc"))
        assertEquals(30, MqttLink.resolveKeepAliveSeconds("30"))
        assertEquals(10, MqttLink.resolveKeepAliveSeconds("3"))
        assertEquals(600, MqttLink.resolveKeepAliveSeconds("3600"))
    }

    @Test
    fun `tick ping sender tracks remaining delay against elapsed clock`() {
        var nowNanos = 100_000_000_000L // 100_000 ms
        val timer = ElapsedRealtimeHighResolutionTimer { nowNanos }
        val sender = TickDrivenMqttPingSender(timer::currentTimeMillis)

        assertNull(sender.getDelayUntilNextCheck())

        sender.start()
        sender.schedule(60_000L)
        assertEquals(60_000L, sender.getDelayUntilNextCheck())

        // 模拟设备休眠期间时钟推进 45 秒
        nowNanos += 45_000_000_000L
        assertEquals(15_000L, sender.getDelayUntilNextCheck())

        // 再推进 20 秒后已到期，延迟归零
        nowNanos += 20_000_000_000L
        assertEquals(0L, sender.getDelayUntilNextCheck())

        sender.stop()
        assertNull(sender.getDelayUntilNextCheck())
    }

    @Test
    fun `tick ping sender clears expired dueAt when checkForActivity returns null without rescheduling`() {
        var nowMs = 10_000L
        val sender =
            TickDrivenMqttPingSender(
                clockMs = { nowMs },
                checkActivityAction = { _, _ -> null },
            )
        sender.start()
        sender.schedule(5_000L)
        nowMs += 5_000L
        assertEquals(0L, sender.getDelayUntilNextCheck())

        // checkForActivity 返回 null 且未重新 schedule() 时，应清空 nextCheckAtMs 避免 0ms 空转
        assertFalse(sender.onTick(nowMs))
        assertFalse(sender.hasPendingPing())
        assertNull(sender.getDelayUntilNextCheck(nowMs))
    }

    @Test
    fun `tick ping sender tracks in-flight ping and notifies idle on completion`() {
        var nowMs = 20_000L
        var capturedListener: IMqttActionListener? = null
        val idleCount = AtomicInteger(0)
        lateinit var sender: TickDrivenMqttPingSender
        sender =
            TickDrivenMqttPingSender(
                clockMs = { nowMs },
                checkActivityAction = { _, cb ->
                    capturedListener = cb
                    sender.schedule(60_000L)
                    MqttToken()
                },
                onPingIdle = { idleCount.incrementAndGet() },
            )

        sender.start()
        sender.forceCheckSoon()
        assertTrue(sender.onTick(nowMs))
        assertTrue(sender.hasPendingPing())
        assertEquals(60_000L, sender.getDelayUntilNextCheck(nowMs))
        assertEquals(0, idleCount.get())

        capturedListener!!.onSuccess(null)
        assertFalse(sender.hasPendingPing())
        assertEquals(1, idleCount.get())
    }

    @Test
    fun `multiple MqttInputs sharing one MqttLink dispatch by wildcard topic and isolate lifecycle`() {
        val link = MqttLink(LinkConfig(id = "mqtt_shared", dsn = "mqtt://127.0.0.1:1883"), ContextWrapper(null))
        // 设置退避时间戳，使 start() 中非连接态的 link.connect() 直接跳过网络 I/O
        link.lastConnectAttempt = System.currentTimeMillis()

        val sensorMsgs = mutableListOf<InputMessage>()
        val alertMsgs = mutableListOf<InputMessage>()
        val allMsgs = mutableListOf<InputMessage>()

        val sensorInput =
            MqttInput(
                config =
                    LinkInputConfig(
                        name = "in_sensor",
                        linkIds = listOf("mqtt_shared"),
                        role = LinkRole.consumer,
                        topic = "home/+/temp",
                        excludeTopics = listOf("home/garage/temp"),
                    ),
                linkProvider = { link },
            ).apply { setOnMessageListener { sensorMsgs.add(it) } }

        val alertInput =
            MqttInput(
                config =
                    LinkInputConfig(
                        name = "in_alerts",
                        linkIds = listOf("mqtt_shared"),
                        role = LinkRole.consumer,
                        topics = listOf("alerts/#"),
                    ),
                linkProvider = { link },
            ).apply { setOnMessageListener { alertMsgs.add(it) } }

        val wildcardInput =
            MqttInput(
                config =
                    LinkInputConfig(
                        name = "in_all",
                        linkIds = listOf("mqtt_shared"),
                        role = LinkRole.consumer,
                        topic = "#",
                    ),
                linkProvider = { link },
            ).apply { setOnMessageListener { allMsgs.add(it) } }

        sensorInput.start()
        alertInput.start()
        wildcardInput.start()

        link.dispatchMqttMessage("home/living/temp", MqttMessage("24".toByteArray()))
        link.dispatchMqttMessage("home/garage/temp", MqttMessage("12".toByteArray()))
        link.dispatchMqttMessage("alerts", MqttMessage("root".toByteArray()))
        link.dispatchMqttMessage("alerts/door/open", MqttMessage("open".toByteArray()))
        link.dispatchMqttMessage("\$SYS/broker/load", MqttMessage("1".toByteArray()))

        assertEquals(1, sensorMsgs.size)
        assertEquals("in_sensor", sensorMsgs[0].source)
        assertEquals("home/living/temp", sensorMsgs[0].headers["mqtt_topic"])

        assertEquals(2, alertMsgs.size)
        assertTrue(alertMsgs.all { it.source == "in_alerts" })

        // '#' 通配符按 MQTT 3.1.1 规范不匹配 '$' 系统主题
        assertEquals(4, allMsgs.size)
        assertTrue(allMsgs.none { it.headers["mqtt_topic"]?.startsWith("$") == true })

        // 停止 sensorInput 后不再收到消息，且不影响同 link 上其他 input
        sensorInput.stop()
        link.dispatchMqttMessage("home/kitchen/temp", MqttMessage("26".toByteArray()))
        link.dispatchMqttMessage("alerts/fire", MqttMessage("hot".toByteArray()))
        assertEquals(1, sensorMsgs.size)
        assertEquals(3, alertMsgs.size)

        alertInput.stop()
        wildcardInput.stop()
    }

    @Test
    fun `resetFailureCount clears lastConnectAttempt for MqttLink TcpLink and WebSocketLink`() {
        val ctx = ContextWrapper(null)
        val mqtt = MqttLink(LinkConfig(id = "mqtt_1", dsn = "mqtt://127.0.0.1:1883"), ctx)
        val tcp = TcpLink(LinkConfig(id = "tcp_1", dsn = "tcp://127.0.0.1:6000"), ctx)
        val ws = WebSocketLink(LinkConfig(id = "ws_1", dsn = "ws://127.0.0.1:8080/ws"))

        mqtt.lastConnectAttempt = 100_000L
        tcp.lastConnectAttempt = 200_000L
        ws.lastConnectAttempt = 300_000L

        mqtt.resetFailureCount()
        tcp.resetFailureCount()
        ws.resetFailureCount()

        assertEquals(0L, mqtt.lastConnectAttempt)
        assertEquals(0L, tcp.lastConnectAttempt)
        assertEquals(0L, ws.lastConnectAttempt)
    }
}

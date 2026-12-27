package info.loveyu.mfca.link

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.LinkRole
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.mqtt.MqttInput
import java.io.EOFException
import java.util.concurrent.atomic.AtomicInteger
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.MqttException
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
        assertEquals(90, MqttLink.resolveKeepAliveSeconds(null))
        assertEquals(90, MqttLink.resolveKeepAliveSeconds("abc"))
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

    @Test
    fun `formatMqttExceptionDetail preserves reasonCode and root cause`() {
        val eofLost = MqttException(MqttException.REASON_CODE_CONNECTION_LOST.toInt(), EOFException("peer closed"))
        val detail = formatMqttExceptionDetail(eofLost)
        assertTrue(detail.contains("reasonCode=32109"))
        assertTrue(detail.contains("cause=EOFException: peer closed"))

        assertEquals("unknown", formatMqttExceptionDetail(null))
        assertEquals("IllegalStateException: boom", formatMqttExceptionDetail(IllegalStateException("boom")))
    }

    @Test
    fun `coalesced ping aligns staggered links within half keepAlive window`() {
        var nowMs = 100_000L
        var capturedListener: IMqttActionListener? = null
        val earlyPingCount = AtomicInteger(0)
        val idleCount = AtomicInteger(0)

        val sender =
            TickDrivenMqttPingSender(
                clockMs = { nowMs },
                sendEarlyPingAction = { _, cb ->
                    capturedListener = cb
                    earlyPingCount.incrementAndGet()
                    true
                },
                keepAliveProvider = { 90_000L },
                onPingIdle = { idleCount.incrementAndGet() },
            )

        sender.start()
        sender.schedule(90_000L) // dueAt = 190_000

        // 仅过 30s，剩余 60s > 45s 窗口，不应提前发 ping
        nowMs += 30_000L
        assertFalse(sender.sendCoalescedPingIfWithinWindow(nowMs))
        assertEquals(0, earlyPingCount.get())
        assertEquals(60_000L, sender.getDelayUntilNextCheck(nowMs))

        // 再过 20s，剩余 40s <= 45s 窗口，应顺手合批发送并将下次检查重置为 nowMs + 90s
        nowMs += 20_000L
        assertTrue(sender.sendCoalescedPingIfWithinWindow(nowMs))
        assertEquals(1, earlyPingCount.get())
        assertTrue(sender.hasPendingPing())
        assertEquals(90_000L, sender.getDelayUntilNextCheck(nowMs))

        // 在途 ping 未结束时不重复触发
        assertFalse(sender.sendCoalescedPingIfWithinWindow(nowMs))
        assertEquals(1, earlyPingCount.get())

        // 收到 PINGRESP 后清除在途状态并触发 onPingIdle
        capturedListener!!.onSuccess(null)
        assertFalse(sender.hasPendingPing())
        assertEquals(1, idleCount.get())
    }

    @Test
    fun `immediate ping sends probe regardless of keepAlive elapsed and prevents duplicate in-flight overwrite`() {
        var nowMs = 50_000L
        var capturedListener: IMqttActionListener? = null
        var timeoutFallbackListener: IMqttActionListener? = null
        val earlyPingCount = AtomicInteger(0)
        val checkActivityCount = AtomicInteger(0)
        val idleCount = AtomicInteger(0)

        val sender =
            TickDrivenMqttPingSender(
                clockMs = { nowMs },
                checkActivityAction = { _, cb ->
                    timeoutFallbackListener = cb
                    checkActivityCount.incrementAndGet()
                    MqttToken()
                },
                sendEarlyPingAction = { _, cb ->
                    capturedListener = cb
                    earlyPingCount.incrementAndGet()
                    true
                },
                keepAliveProvider = { 90_000L },
                onPingIdle = { idleCount.incrementAndGet() },
            )

        sender.start()
        sender.schedule(90_000L) // 刚发过包，距 keepAlive 还有 90s

        // 即使刚发过包，sendImmediatePing 仍应立即发探活包并重置下次检查
        assertTrue(sender.sendImmediatePing(nowMs))
        assertEquals(1, earlyPingCount.get())
        assertTrue(sender.hasPendingPing())
        assertEquals(90_000L, sender.getDelayUntilNextCheck(nowMs))

        // 在途 ping 未完成时，重复立即探活与未超期的 onTick 都不应覆盖 CommsTokenStore["Ping"]，
        // 且 forceCheckSoon() 后 onTick 会把下次检查重新对齐到超时期，避免 1ms 忙轮询。
        assertFalse(sender.sendImmediatePing(nowMs))
        sender.forceCheckSoon()
        assertEquals(90_000L, sender.getDelayUntilNextCheck(nowMs))
        assertFalse(sender.onTick(nowMs))
        assertEquals(90_000L, sender.getDelayUntilNextCheck(nowMs))
        assertEquals(0, checkActivityCount.get())

        // 满一个 keepAlive 周期仍无 PINGRESP 时，onTick 放行至 checkForActivity；
        // 若 Paho 覆写 CommsTokenStore["Ping"] 返回新 token，新回包完成后 pendingPingCount 必须归零不泄漏。
        nowMs += 90_000L
        assertTrue(sender.onTick(nowMs))
        assertEquals(1, checkActivityCount.get())
        assertNull(sender.getDelayUntilNextCheck(nowMs))
        assertEquals(0, idleCount.get())

        timeoutFallbackListener!!.onSuccess(null)
        assertFalse(sender.hasPendingPing())
        assertEquals(1, idleCount.get())

        // 归零后探活与常规回包均恢复可用
        assertTrue(sender.sendImmediatePing(nowMs + 1_000L))
        assertEquals(2, earlyPingCount.get())
        capturedListener!!.onSuccess(null)
        assertFalse(sender.hasPendingPing())
        assertEquals(2, idleCount.get())
    }

    @Test
    fun `mqtt and websocket links parse automaticReconnect in init and tcp defaults readTimeout to zero`() {
        val ctx = ContextWrapper(null)
        val mqttNoAuto =
            MqttLink(
                LinkConfig(id = "m1", dsn = "mqtt://127.0.0.1:1883?automaticReconnect=false"),
                ctx,
            )
        val wsNoAuto =
            WebSocketLink(
                LinkConfig(id = "w1", dsn = "ws://127.0.0.1:8080/ws?automaticReconnect=false&pingInterval=45"),
            )
        val tcpNegTimeout =
            TcpLink(
                LinkConfig(id = "t1", dsn = "tcp://127.0.0.1:6000?readTimeout=-5"),
                ctx,
            )

        assertFalse(mqttNoAuto.shouldAutoReconnect())
        assertFalse(wsNoAuto.shouldAutoReconnect())
        assertTrue(tcpNegTimeout.shouldAutoReconnect())
    }
}

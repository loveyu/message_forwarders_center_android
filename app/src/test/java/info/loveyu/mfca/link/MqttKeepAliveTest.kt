package info.loveyu.mfca.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}

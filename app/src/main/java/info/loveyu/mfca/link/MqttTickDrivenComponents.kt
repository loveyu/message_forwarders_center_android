package info.loveyu.mfca.link

import android.os.SystemClock
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttPingSender
import org.eclipse.paho.client.mqttv3.internal.ClientComms
import org.eclipse.paho.client.mqttv3.internal.HighResolutionTimer
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence

/**
 * 基于 `CLOCK_BOOTTIME`（含休眠时长）的 Paho 高精度计时器。
 *
 * Paho 默认使用 `System.nanoTime()`（Linux `CLOCK_MONOTONIC`），在 Android 深度休眠期间暂停计数，
 * 会导致休眠醒来后 Paho 误判尚未到达 keepAlive 间隔而拒绝发送 PINGREQ。
 */
internal class ElapsedRealtimeHighResolutionTimer(
    private val clockNanos: () -> Long = ::defaultElapsedRealtimeNanos,
) : HighResolutionTimer {
    override fun nanoTime(): Long = clockNanos()

    fun currentTimeMillis(): Long = clockNanos() / 1_000_000L
}

private fun defaultElapsedRealtimeNanos(): Long {
    return try {
        SystemClock.elapsedRealtimeNanos()
    } catch (_: Throwable) {
        // 纯 JVM 单元测试环境中 Android SystemClock 不可用时回退
        System.nanoTime()
    }
}

/** Tick-driven MQTT async client that delegates keep-alive to a tick-driven ping sender */
internal class TickDrivenMqttAsyncClient(
    serverUri: String,
    clientId: String,
    persistence: MemoryPersistence,
    private val tickPingSender: TickDrivenMqttPingSender,
    private val timer: ElapsedRealtimeHighResolutionTimer = ElapsedRealtimeHighResolutionTimer(),
) : MqttAsyncClient(serverUri, clientId, persistence, tickPingSender, null, timer) {
    fun onTick(nowMs: Long = timer.currentTimeMillis()) {
        tickPingSender.onTick(nowMs)
    }

    fun getDelayUntilNextCheck(nowMs: Long = timer.currentTimeMillis()): Long? =
        tickPingSender.getDelayUntilNextCheck(nowMs)

    fun applyKeepAliveSeconds(seconds: Int) {
        comms.getClientState().setKeepAliveInterval(seconds * 1000L)
        tickPingSender.forceCheckSoon()
    }

    fun triggerImmediateProbe() {
        tickPingSender.forceCheckSoon()
        onTick(timer.currentTimeMillis())
    }
}

/** Tick-driven MQTT ping sender that replaces the default scheduler thread */
internal class TickDrivenMqttPingSender(
    private val clockMs: () -> Long = { defaultElapsedRealtimeNanos() / 1_000_000L },
) : MqttPingSender {
    private var comms: ClientComms? = null

    @Volatile private var started = false

    @Volatile private var nextCheckAtMs: Long? = null

    override fun init(comms: ClientComms) {
        this.comms = comms
    }

    override fun start() {
        started = true
        schedule(comms?.keepAlive ?: 0L)
    }

    override fun stop() {
        started = false
        nextCheckAtMs = null
    }

    override fun schedule(delayInMilliseconds: Long) {
        if (!started) return
        nextCheckAtMs = clockMs() + delayInMilliseconds.coerceAtLeast(1L)
    }

    fun forceCheckSoon() {
        if (!started) return
        nextCheckAtMs = clockMs()
    }

    fun onTick(nowMs: Long = clockMs()) {
        val dueAt = nextCheckAtMs ?: return
        if (!started || nowMs < dueAt) return
        comms?.checkForActivity()
    }

    fun getDelayUntilNextCheck(nowMs: Long = clockMs()): Long? {
        val dueAt = nextCheckAtMs ?: return null
        return (dueAt - nowMs).coerceAtLeast(0L)
    }
}

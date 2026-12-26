package info.loveyu.mfca.link

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttToken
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
    fun onTick(nowMs: Long = timer.currentTimeMillis()): Boolean = tickPingSender.onTick(nowMs)

    fun hasPendingPing(): Boolean = tickPingSender.hasPendingPing()

    fun getDelayUntilNextCheck(nowMs: Long = timer.currentTimeMillis()): Long? =
        tickPingSender.getDelayUntilNextCheck(nowMs)

    fun applyKeepAliveSeconds(seconds: Int) {
        comms.getClientState().setKeepAliveInterval(seconds * 1000L)
        tickPingSender.forceCheckSoon()
    }

    fun triggerImmediateProbe(): Boolean {
        tickPingSender.forceCheckSoon()
        return onTick(timer.currentTimeMillis())
    }
}

/** Tick-driven MQTT ping sender that replaces the default scheduler thread */
internal class TickDrivenMqttPingSender(
    private val clockMs: () -> Long = { defaultElapsedRealtimeNanos() / 1_000_000L },
    private val checkActivityAction: (ClientComms?, IMqttActionListener) -> IMqttToken? = { c, cb ->
        c?.checkForActivity(cb)
    },
    private val onPingIdle: (() -> Unit)? = null,
) : MqttPingSender {
    private var comms: ClientComms? = null

    @Volatile private var started = false

    @Volatile private var nextCheckAtMs: Long? = null

    private val pendingPingCount = AtomicInteger(0)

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
        if (pendingPingCount.getAndSet(0) > 0) {
            onPingIdle?.invoke()
        }
    }

    override fun schedule(delayInMilliseconds: Long) {
        if (!started) return
        nextCheckAtMs = clockMs() + delayInMilliseconds.coerceAtLeast(1L)
    }

    fun forceCheckSoon() {
        if (!started) return
        nextCheckAtMs = clockMs()
    }

    fun hasPendingPing(): Boolean = pendingPingCount.get() > 0

    /**
     * 执行一次保活检查。
     *
     * 返回 true 表示本次已发出在途 PINGREQ，调用方可据此保持唤醒锁直到收到 PINGRESP 或达到超时宽限。
     */
    fun onTick(nowMs: Long = clockMs()): Boolean {
        val dueAt = nextCheckAtMs ?: return false
        if (!started || nowMs < dueAt) return false

        val tracked = AtomicBoolean(true)
        pendingPingCount.incrementAndGet()
        val listener =
            object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) = onPingCompleted()

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) = onPingCompleted()

                private fun onPingCompleted() {
                    if (tracked.compareAndSet(true, false)) {
                        if (pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) {
                            onPingIdle?.invoke()
                        }
                    }
                }
            }

        val token =
            try {
                checkActivityAction(comms, listener)
            } catch (t: Throwable) {
                if (nextCheckAtMs == dueAt) {
                    nextCheckAtMs = null
                }
                if (tracked.compareAndSet(true, false)) {
                    pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
                throw t
            }

        // 若 Paho 未重新调用 schedule()（例如 quiescing 返回 null），清空过期 dueAt 防止 0ms 空转
        if (nextCheckAtMs == dueAt) {
            nextCheckAtMs = null
        }

        if (token == null) {
            if (tracked.compareAndSet(true, false)) {
                pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            return false
        }
        return true
    }

    fun getDelayUntilNextCheck(nowMs: Long = clockMs()): Long? {
        val dueAt = nextCheckAtMs ?: return null
        return (dueAt - nowMs).coerceAtLeast(0L)
    }
}

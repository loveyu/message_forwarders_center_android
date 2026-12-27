package info.loveyu.mfca.link

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttPingSender
import org.eclipse.paho.client.mqttv3.MqttToken
import org.eclipse.paho.client.mqttv3.internal.ClientComms
import org.eclipse.paho.client.mqttv3.internal.HighResolutionTimer
import org.eclipse.paho.client.mqttv3.internal.wire.MqttPingReq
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
        val keepAliveMs = seconds * 1000L
        comms.getClientState().setKeepAliveInterval(keepAliveMs)
        tickPingSender.schedule(keepAliveMs)
    }

    fun triggerImmediateProbe(): Boolean {
        tickPingSender.forceCheckSoon()
        return onTick(timer.currentTimeMillis())
    }

    /**
     * 当同次唤醒已有其他链路发出心跳且本链路距离下次心跳不足半个 keepAlive 时，
     * 提前合批发送 PINGREQ 以将多条链路的唤醒相位收敛对齐，减少 CPU 唤醒次数。
     */
    fun sendCoalescedPingIfWithinWindow(nowMs: Long = timer.currentTimeMillis()): Boolean =
        tickPingSender.sendCoalescedPingIfWithinWindow(nowMs)
}

/** Tick-driven MQTT ping sender that replaces the default scheduler thread */
internal class TickDrivenMqttPingSender(
    private val clockMs: () -> Long = { defaultElapsedRealtimeNanos() / 1_000_000L },
    private val checkActivityAction: (ClientComms?, IMqttActionListener) -> IMqttToken? = { c, cb ->
        c?.checkForActivity(cb)
    },
    private val sendEarlyPingAction: (ClientComms?, IMqttActionListener) -> Boolean = { c, cb ->
        if (c == null || !c.isConnected) {
            false
        } else {
            val token = MqttToken(c.client?.clientId).apply { actionCallback = cb }
            c.sendNoWait(MqttPingReq(), token)
            true
        }
    },
    private val keepAliveProvider: (ClientComms?) -> Long = { c -> c?.keepAlive ?: 0L },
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

    private fun createPingCompletionListener(tracked: AtomicBoolean): IMqttActionListener =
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

    private fun rollbackPendingPing(tracked: AtomicBoolean) {
        if (tracked.compareAndSet(true, false)) {
            if (pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) {
                onPingIdle?.invoke()
            }
        }
    }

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
        val listener = createPingCompletionListener(tracked)

        val token =
            try {
                checkActivityAction(comms, listener)
            } catch (t: Throwable) {
                if (nextCheckAtMs == dueAt) {
                    nextCheckAtMs = null
                }
                rollbackPendingPing(tracked)
                throw t
            }

        // 若 Paho 未重新调用 schedule()（例如 quiescing 返回 null），清空过期 dueAt 防止 0ms 空转
        if (nextCheckAtMs == dueAt) {
            nextCheckAtMs = null
        }

        if (token == null) {
            rollbackPendingPing(tracked)
            return false
        }
        return true
    }

    /**
     * 当同次唤醒已有其他链路触发心跳且本链路剩余时间处于半个 keepAlive 对齐窗口内时，
     * 主动提前发一次 PINGREQ 并将下次检查对齐到 `nowMs + keepAliveMs`，收敛多链路唤醒相位。
     */
    fun sendCoalescedPingIfWithinWindow(nowMs: Long = clockMs()): Boolean {
        if (!started || pendingPingCount.get() > 0) return false
        val dueAt = nextCheckAtMs ?: return false
        val remainingMs = dueAt - nowMs
        val keepAliveMs = keepAliveProvider(comms)
        if (keepAliveMs <= 0L) return false
        val windowMs = keepAliveMs / 2L
        if (remainingMs <= 0L || remainingMs > windowMs) return false

        val tracked = AtomicBoolean(true)
        pendingPingCount.incrementAndGet()
        val listener = createPingCompletionListener(tracked)
        val sent =
            try {
                sendEarlyPingAction(comms, listener)
            } catch (t: Throwable) {
                rollbackPendingPing(tracked)
                throw t
            }
        if (!sent) {
            rollbackPendingPing(tracked)
            return false
        }
        nextCheckAtMs = nowMs + keepAliveMs.coerceAtLeast(1L)
        return true
    }

    fun getDelayUntilNextCheck(nowMs: Long = clockMs()): Long? {
        val dueAt = nextCheckAtMs ?: return null
        return (dueAt - nowMs).coerceAtLeast(0L)
    }
}

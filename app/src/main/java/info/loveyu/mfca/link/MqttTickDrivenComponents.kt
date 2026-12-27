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

private val JVM_FALLBACK_BASE_NANOS: Long = System.nanoTime()
private const val JVM_FALLBACK_OFFSET_NANOS: Long = 1_000_000_000L

private fun defaultElapsedRealtimeNanos(): Long {
    val androidNanos =
        try {
            SystemClock.elapsedRealtimeNanos()
        } catch (_: Throwable) {
            0L
        }
    if (androidNanos > 0L) return androidNanos
    // 纯 JVM 单元测试（含 isReturnDefaultValues=true 返回 0L）时回退正单调纳秒时钟
    return (System.nanoTime() - JVM_FALLBACK_BASE_NANOS).coerceAtLeast(0L) + JVM_FALLBACK_OFFSET_NANOS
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

    /** 立即发送一次探活 PINGREQ（绕过 checkForActivity 的 keepAlive 间隔阈值，适用于 ACK 超时与切网探活）。 */
    fun triggerImmediateProbe(nowMs: Long = timer.currentTimeMillis()): Boolean =
        tickPingSender.sendImmediatePing(nowMs)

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
    private val pingLock = Any()
    private var comms: ClientComms? = null

    @Volatile private var started = false

    @Volatile private var nextCheckAtMs: Long? = null

    @Volatile private var lastPingSentAtMs: Long = 0L

    private var activePingTracked: AtomicBoolean? = null

    private val pendingPingCount = AtomicInteger(0)

    override fun init(comms: ClientComms) {
        this.comms = comms
    }

    override fun start() {
        synchronized(pingLock) {
            started = true
            scheduleLocked(keepAliveProvider(comms))
        }
    }

    override fun stop() {
        val shouldNotifyIdle =
            synchronized(pingLock) {
                started = false
                nextCheckAtMs = null
                lastPingSentAtMs = 0L
                activePingTracked?.set(false)
                activePingTracked = null
                pendingPingCount.getAndSet(0) > 0
            }
        if (shouldNotifyIdle) {
            onPingIdle?.invoke()
        }
    }

    override fun schedule(delayInMilliseconds: Long) {
        synchronized(pingLock) {
            scheduleLocked(delayInMilliseconds)
        }
    }

    private fun scheduleLocked(delayInMilliseconds: Long) {
        if (!started) return
        nextCheckAtMs = clockMs() + delayInMilliseconds.coerceAtLeast(1L)
    }

    fun forceCheckSoon() {
        synchronized(pingLock) {
            if (!started) return
            nextCheckAtMs = clockMs()
        }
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

    private fun rollbackUnsentPing(tracked: AtomicBoolean) {
        if (tracked.compareAndSet(true, false)) {
            pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    /** 登记新在途 ping 槽位；若 Paho 覆盖了旧 `CommsTokenStore["Ping"]`，同步作废旧槽位防计数泄漏。 */
    private fun registerActivePingLocked(tracked: AtomicBoolean, nowMs: Long) {
        val previous = activePingTracked
        if (previous != null && previous !== tracked && previous.compareAndSet(true, false)) {
            pendingPingCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        activePingTracked = tracked
        lastPingSentAtMs = nowMs
    }

    /**
     * 执行一次保活检查（串行互斥，防止并发覆盖 Paho `CommsTokenStore["Ping"]` 导致计数泄漏）。
     *
     * 返回 true 表示本次已发出在途 PINGREQ，调用方可据此保持唤醒锁直到收到 PINGRESP 或达到超时宽限。
     */
    fun onTick(nowMs: Long = clockMs()): Boolean {
        synchronized(pingLock) {
            val dueAt = nextCheckAtMs ?: return false
            if (!started || nowMs < dueAt) return false
            // 若已有在途 ping：在满一个 keepAlive 超时期前仅对齐下次检查时间不重复发包，防覆盖 CommsTokenStore["Ping"] 与 1ms 空转；
            // 一旦满一个 keepAlive 仍无 PINGRESP，正常放行至 checkForActivity() 触发超时断连。
            if (pendingPingCount.get() > 0 && lastPingSentAtMs > 0L) {
                val keepAliveMs = keepAliveProvider(comms).coerceAtLeast(1_000L)
                val timeoutAt = lastPingSentAtMs + keepAliveMs
                if (nowMs < timeoutAt) {
                    nextCheckAtMs = timeoutAt
                    return false
                }
            }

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
                    rollbackUnsentPing(tracked)
                    throw t
                }

            // 若 Paho 未重新调用 schedule()（例如 quiescing 返回 null），清空过期 dueAt 防止 0ms 空转
            if (nextCheckAtMs == dueAt) {
                nextCheckAtMs = null
            }

            if (token == null || !started) {
                rollbackUnsentPing(tracked)
                return false
            }
            registerActivePingLocked(tracked, nowMs)
            return true
        }
    }

    /** 立即主动发出一次探活 PINGREQ（跳过 keepAlive 间隔检查，已有在途 ping 时直接跳过防覆盖）。 */
    fun sendImmediatePing(nowMs: Long = clockMs()): Boolean =
        synchronized(pingLock) {
            if (!started || pendingPingCount.get() > 0) return false
            val keepAliveMs = keepAliveProvider(comms)
            if (keepAliveMs <= 0L) return false
            sendEarlyPingLocked(nowMs, keepAliveMs)
        }

    /**
     * 当同次唤醒已有其他链路触发心跳且本链路剩余时间处于半个 keepAlive 对齐窗口内时，
     * 主动提前发一次 PINGREQ 并将下次检查对齐到 `nowMs + keepAliveMs`，收敛多链路唤醒相位。
     */
    fun sendCoalescedPingIfWithinWindow(nowMs: Long = clockMs()): Boolean =
        synchronized(pingLock) {
            if (!started || pendingPingCount.get() > 0) return false
            val dueAt = nextCheckAtMs ?: return false
            val remainingMs = dueAt - nowMs
            val keepAliveMs = keepAliveProvider(comms)
            if (keepAliveMs <= 0L) return false
            val windowMs = keepAliveMs / 2L
            if (remainingMs <= 0L || remainingMs > windowMs) return false
            sendEarlyPingLocked(nowMs, keepAliveMs)
        }

    private fun sendEarlyPingLocked(nowMs: Long, keepAliveMs: Long): Boolean {
        val tracked = AtomicBoolean(true)
        pendingPingCount.incrementAndGet()
        val listener = createPingCompletionListener(tracked)
        val sent =
            try {
                sendEarlyPingAction(comms, listener)
            } catch (t: Throwable) {
                rollbackUnsentPing(tracked)
                throw t
            }
        if (!sent || !started) {
            rollbackUnsentPing(tracked)
            return false
        }
        registerActivePingLocked(tracked, nowMs)
        nextCheckAtMs = nowMs + keepAliveMs.coerceAtLeast(1L)
        return true
    }

    fun getDelayUntilNextCheck(nowMs: Long = clockMs()): Long? {
        val dueAt = nextCheckAtMs ?: return null
        val effectiveDueAt =
            if (pendingPingCount.get() > 0 && lastPingSentAtMs > 0L) {
                val keepAliveMs = keepAliveProvider(comms).coerceAtLeast(1_000L)
                maxOf(dueAt, lastPingSentAtMs + keepAliveMs)
            } else {
                dueAt
            }
        return (effectiveDueAt - nowMs).coerceAtLeast(0L)
    }
}

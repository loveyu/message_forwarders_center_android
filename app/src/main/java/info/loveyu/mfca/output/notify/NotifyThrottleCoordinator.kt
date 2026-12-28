package info.loveyu.mfca.output.notify

import info.loveyu.mfca.util.MonotonicClock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 通知速率节流与同组 Summary 去抖合并器。
 *
 * Android `NotificationManagerService` 对单包限制约 5 条/秒，
 * 串行节流并合并同组 summary 通知可防止突发回放撞爆系统限流导致静默丢通知。
 */
internal class NotifyThrottleCoordinator(
    private val minIntervalMs: Long = MIN_NOTIFY_INTERVAL_MS,
    private val summaryDebounceMs: Long = SUMMARY_DEBOUNCE_MS,
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() },
) {
    private val rateMutex = Mutex()
    private var lastNotifyAtMs: Long = 0L
    private val lastSummaryByGroup = ConcurrentHashMap<String, Long>()

    /** 在持有串行互斥锁的前提下执行节流后的通知投递，确保两次主通知之间至少间隔 [minIntervalMs]。 */
    suspend fun <T> withRateLimit(block: suspend () -> T): T =
        rateMutex.withLock {
            val now = clockMs()
            val waitMs =
                if (lastNotifyAtMs > 0L) {
                    (minIntervalMs - (now - lastNotifyAtMs)).coerceAtLeast(0L)
                } else {
                    0L
                }
            if (waitMs > 0L) {
                delay(waitMs)
            }
            try {
                block()
            } finally {
                lastNotifyAtMs = clockMs()
            }
        }

    /** 判断该 group 是否应当立刻发送 group summary 通知（短时间突发内去抖合并，避免每条双发 `nm.notify()`）。 */
    fun shouldEmitSummary(group: String): Boolean {
        val now = clockMs()
        val prev = lastSummaryByGroup[group]
        if (prev != null && now - prev in 0 until summaryDebounceMs) {
            return false
        }
        lastSummaryByGroup[group] = now
        if (lastSummaryByGroup.size > 128) {
            val cutoff = now - summaryDebounceMs * 4
            lastSummaryByGroup.entries.removeIf { it.value < cutoff }
        }
        return true
    }

    companion object {
        const val MIN_NOTIFY_INTERVAL_MS = 220L
        const val SUMMARY_DEBOUNCE_MS = 1_500L
    }
}

package info.loveyu.mfca.util

import android.os.SystemClock

/**
 * 基于 `CLOCK_BOOTTIME`（含休眠时长、不受 NTP/手动校时回拨影响）的单调毫秒时钟。
 *
 * 在纯 JVM 单元测试环境中（含 `unitTests.isReturnDefaultValues = true` 导致 `elapsedRealtime()` 恒返回 0L）
 * 自动回退到基于 `System.nanoTime()` 的正单调时间，避免时钟冻结或破坏 `> 0L` 哨兵判断。
 */
internal object MonotonicClock {
    private val jvmBaseNanos: Long = System.nanoTime()
    private const val JVM_FALLBACK_OFFSET_MS = 1_000L

    fun elapsedRealtimeMs(): Long {
        val androidElapsed =
            try {
                SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
                0L
            }
        if (androidElapsed > 0L) return androidElapsed
        return ((System.nanoTime() - jvmBaseNanos) / 1_000_000L).coerceAtLeast(0L) + JVM_FALLBACK_OFFSET_MS
    }
}

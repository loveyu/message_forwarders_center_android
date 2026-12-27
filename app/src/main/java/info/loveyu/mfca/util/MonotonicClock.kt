package info.loveyu.mfca.util

import android.os.SystemClock

/**
 * 基于 `CLOCK_BOOTTIME`（含休眠时长、不受 NTP/手动校时回拨影响）的单调毫秒时钟。
 *
 * 在纯 JVM 单元测试环境中 `SystemClock` 不可用时自动回退到 `System.nanoTime()`。
 */
internal object MonotonicClock {
    fun elapsedRealtimeMs(): Long =
        try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
}

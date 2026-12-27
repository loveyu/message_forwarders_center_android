package info.loveyu.mfca.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class ForwardServiceLockController(
    private val service: ForwardService,
    private val scheduler: ScheduledExecutorService,
) {
    companion object {
        // 给 PowerManager 超时留出余量，确保调度器回调先于系统自释放执行，避免漏发 onWakeAutoRelease
        private const val POWER_MANAGER_GRACE_MS = 5_000L
    }

    private val lockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLockTimeoutFuture: ScheduledFuture<*>? = null
    private var wifiLockTimeoutFuture: ScheduledFuture<*>? = null
    private var wakeLockEpoch: Long = 0L
    private var wifiLockEpoch: Long = 0L
    private var wifiLockDeadlineElapsedMs: Long = 0L
    private var wifiAutoReleaseCallback: (() -> Unit)? = null

    fun acquireLocks(
        wakeEnabled: Boolean,
        wifiEnabled: Boolean,
        wakeTimeoutMs: Long,
        wifiTimeoutMs: Long,
        onWakeAutoRelease: () -> Unit,
        onWifiAutoRelease: () -> Unit,
    ) {
        if (wakeEnabled) acquireWakeLock(wakeTimeoutMs, onWakeAutoRelease)
        if (wifiEnabled) acquireWifiLock(wifiTimeoutMs, onWifiAutoRelease)
    }

    fun acquireWakeLock(wakeTimeoutMs: Long, onWakeAutoRelease: () -> Unit) {
        synchronized(lockGuard) {
            val epoch = ++wakeLockEpoch
            val powerManager = service.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl =
                wakeLock
                    ?: powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "mfca::forward_service",
                    ).apply {
                        setReferenceCounted(false)
                        wakeLock = this
                    }
            if (wakeTimeoutMs > 0) {
                wl.acquire(wakeTimeoutMs + POWER_MANAGER_GRACE_MS)
            } else {
                wl.acquire()
            }
            LogManager.logInfo(
                "SERVICE",
                "WakeLock acquired (timeout=${if (wakeTimeoutMs > 0) "${wakeTimeoutMs / 1000}s" else "permanent"})",
            )
            scheduleWakeLockTimeoutLocked(epoch, wakeTimeoutMs, onWakeAutoRelease)
        }
    }

    fun acquireWifiLock(wifiTimeoutMs: Long, onWifiAutoRelease: () -> Unit) {
        synchronized(lockGuard) {
            val epoch = ++wifiLockEpoch
            if (wifiLock == null) {
                val wifiManager = service.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val wifiMode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                wifiLock =
                    wifiManager.createWifiLock(wifiMode, "mfca::forward_service").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                LogManager.logInfo(
                    "SERVICE",
                    "WifiLock acquired (timeout=${if (wifiTimeoutMs > 0) "${wifiTimeoutMs / 1000}s" else "permanent"})",
                )
            }
            wifiLockDeadlineElapsedMs =
                if (wifiTimeoutMs > 0) MonotonicClock.elapsedRealtimeMs() + wifiTimeoutMs else 0L
            wifiAutoReleaseCallback = if (wifiTimeoutMs > 0) onWifiAutoRelease else null
            scheduleWifiLockTimeoutLocked(epoch, wifiTimeoutMs, onWifiAutoRelease)
        }
    }

    fun releaseWakeLock() {
        synchronized(lockGuard) {
            wakeLockEpoch++
            releaseWakeLockLocked()
        }
    }

    private fun releaseWakeLockLocked() {
        wakeLockTimeoutFuture?.cancel(false)
        wakeLockTimeoutFuture = null
        wakeLock?.let {
            try {
                if (it.isHeld) {
                    it.release()
                    LogManager.logInfo("SERVICE", "WakeLock released")
                }
            } catch (e: Exception) {
                LogManager.logWarn("SERVICE", "WakeLock release warning: ${e.message}")
            }
        }
        wakeLock = null
    }

    fun releaseWifiLock() {
        synchronized(lockGuard) {
            wifiLockEpoch++
            releaseWifiLockLocked()
        }
    }

    private fun releaseWifiLockLocked() {
        wifiLockTimeoutFuture?.cancel(false)
        wifiLockTimeoutFuture = null
        wifiLockDeadlineElapsedMs = 0L
        wifiAutoReleaseCallback = null
        wifiLock?.let {
            try {
                if (it.isHeld) {
                    it.release()
                    LogManager.logInfo("SERVICE", "WifiLock released")
                }
            } catch (e: Exception) {
                LogManager.logWarn("SERVICE", "WifiLock release warning: ${e.message}")
            }
        }
        wifiLock = null
    }

    fun releaseAll() {
        releaseWakeLock()
        releaseWifiLock()
    }

    /** 供周期 tick 在 Doze 醒来时核查 WifiLock 是否已到单调超时截止时间，弥补调度器休眠暂停计数。 */
    fun checkWifiLockTimeoutIfNeeded(nowElapsedMs: Long = MonotonicClock.elapsedRealtimeMs()) {
        val callbackToInvoke: (() -> Unit)? =
            synchronized(lockGuard) {
                val deadline = wifiLockDeadlineElapsedMs
                if (wifiLock != null && deadline > 0L && nowElapsedMs >= deadline) {
                    val cb = wifiAutoReleaseCallback
                    wifiLockEpoch++
                    releaseWifiLockLocked()
                    cb
                } else {
                    null
                }
            }
        callbackToInvoke?.invoke()
    }

    private fun scheduleWakeLockTimeoutLocked(
        expectedEpoch: Long,
        wakeTimeoutMs: Long,
        onWakeAutoRelease: () -> Unit,
    ) {
        wakeLockTimeoutFuture?.cancel(false)
        wakeLockTimeoutFuture = null
        if (wakeTimeoutMs <= 0) return
        try {
            wakeLockTimeoutFuture =
                scheduler.schedule(
                    {
                        val shouldNotify =
                            synchronized(lockGuard) {
                                // 即使 PowerManager 已先释放底层锁，只要同代次 wakeLock 仍未清理即统一收口并回调上层
                                if (wakeLockEpoch == expectedEpoch && wakeLock != null) {
                                    wakeLockEpoch++
                                    releaseWakeLockLocked()
                                    true
                                } else {
                                    false
                                }
                            }
                        if (shouldNotify) {
                            onWakeAutoRelease()
                        }
                    },
                    wakeTimeoutMs,
                    TimeUnit.MILLISECONDS,
                )
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun scheduleWifiLockTimeoutLocked(
        expectedEpoch: Long,
        wifiTimeoutMs: Long,
        onWifiAutoRelease: () -> Unit,
    ) {
        wifiLockTimeoutFuture?.cancel(false)
        wifiLockTimeoutFuture = null
        if (wifiTimeoutMs <= 0) return
        try {
            wifiLockTimeoutFuture =
                scheduler.schedule(
                    {
                        val shouldNotify =
                            synchronized(lockGuard) {
                                if (wifiLockEpoch == expectedEpoch && wifiLock != null) {
                                    wifiLockEpoch++
                                    releaseWifiLockLocked()
                                    true
                                } else {
                                    false
                                }
                            }
                        if (shouldNotify) {
                            onWifiAutoRelease()
                        }
                    },
                    wifiTimeoutMs,
                    TimeUnit.MILLISECONDS,
                )
        } catch (_: RejectedExecutionException) {
        }
    }
}

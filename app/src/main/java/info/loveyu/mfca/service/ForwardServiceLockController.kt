package info.loveyu.mfca.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class ForwardServiceLockController(
    private val service: ForwardService,
    private val scheduler: ScheduledExecutorService,
) {
    private val lockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLockTimeoutFuture: ScheduledFuture<*>? = null
    private var wifiLockTimeoutFuture: ScheduledFuture<*>? = null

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
            if (wakeLock == null) {
                val powerManager = service.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock =
                    powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "mfca::forward_service",
                    ).apply {
                        setReferenceCounted(false)
                        if (wakeTimeoutMs > 0) {
                            acquire(wakeTimeoutMs)
                        } else {
                            acquire()
                        }
                    }
                LogManager.logInfo(
                    "SERVICE",
                    "WakeLock acquired (timeout=${if (wakeTimeoutMs > 0) "${wakeTimeoutMs / 1000}s" else "permanent"})",
                )
            }
            scheduleWakeLockTimeoutLocked(wakeTimeoutMs, onWakeAutoRelease)
        }
    }

    fun acquireWifiLock(wifiTimeoutMs: Long, onWifiAutoRelease: () -> Unit) {
        synchronized(lockGuard) {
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
            scheduleWifiLockTimeoutLocked(wifiTimeoutMs, onWifiAutoRelease)
        }
    }

    fun releaseWakeLock() {
        synchronized(lockGuard) {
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
    }

    fun releaseWifiLock() {
        synchronized(lockGuard) {
            wifiLockTimeoutFuture?.cancel(false)
            wifiLockTimeoutFuture = null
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
    }

    fun releaseAll() {
        releaseWakeLock()
        releaseWifiLock()
    }

    private fun scheduleWakeLockTimeoutLocked(wakeTimeoutMs: Long, onWakeAutoRelease: () -> Unit) {
        wakeLockTimeoutFuture?.cancel(false)
        wakeLockTimeoutFuture = null
        if (wakeTimeoutMs <= 0) return
        try {
            wakeLockTimeoutFuture =
                scheduler.schedule(
                    {
                        val released =
                            synchronized(lockGuard) {
                                if (wakeLock?.isHeld == true) {
                                    releaseWakeLock()
                                    true
                                } else {
                                    false
                                }
                            }
                        if (released) {
                            onWakeAutoRelease()
                        }
                    },
                    wakeTimeoutMs,
                    TimeUnit.MILLISECONDS,
                )
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun scheduleWifiLockTimeoutLocked(wifiTimeoutMs: Long, onWifiAutoRelease: () -> Unit) {
        wifiLockTimeoutFuture?.cancel(false)
        wifiLockTimeoutFuture = null
        if (wifiTimeoutMs <= 0) return
        try {
            wifiLockTimeoutFuture =
                scheduler.schedule(
                    {
                        val released =
                            synchronized(lockGuard) {
                                if (wifiLock?.isHeld == true) {
                                    releaseWifiLock()
                                    true
                                } else {
                                    false
                                }
                            }
                        if (released) {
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

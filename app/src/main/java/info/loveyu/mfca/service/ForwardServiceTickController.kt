package info.loveyu.mfca.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.notification.NotifyHistoryCleanup
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class ForwardServiceTickController(
    private val service: ForwardService,
    private val appScheduler: ScheduledExecutorService
) {
    companion object {
        const val FAILURE_RESET_TICK_INTERVAL = 20
        const val MIN_TICK_INTERVAL_MS = 5_000L
        private const val NOTIFICATION_PRESENCE_CHECK_INTERVAL_MS = 10 * 60 * 1000L
        private const val NOTIFY_HISTORY_CLEANUP_INTERVAL_MS = 60 * 60 * 1000L
        private const val TICK_WAKEUP_WAKELOCK_TIMEOUT_MS = 5_000L
        private const val TICK_WAKEUP_RELEASE_GRACE_MS = 500L
        private const val TICK_WAKEUP_REQUEST_CODE = 10042
    }

    private val wakeupAction: String = "${service.packageName}.ACTION_TICK_WAKEUP"
    private val tickScheduler = CoalescingTicker(
        scheduler = appScheduler,
        onTick = { onTick() },
        onError = { e -> LogManager.logError("SERVICE", "Tick execution error: ${e.message}") }
    )
    private var earlyTickFuture: ScheduledFuture<*>? = null
    private var m2mDebounceFuture: ScheduledFuture<*>? = null
    private var wakeLockReleaseFuture: ScheduledFuture<*>? = null
    private var wakeupReceiver: BroadcastReceiver? = null
    private var wakeupPendingIntent: PendingIntent? = null
    private val wakeLockGuard = Any()
    private var wakeupWakeLock: PowerManager.WakeLock? = null
    var tickCount = 0

    @Volatile
    var tickIntervalMs: Long = 40_000L

    @Volatile
    var lastTickTime: Long = 0L

    @Volatile
    var lastNotificationPresenceCheckMs: Long = 0L

    @Volatile
    private var lastNotifyHistoryCleanupMs: Long = 0L

    @Volatile
    var isCharging = false

    @Volatile
    var normalTickIntervalMs: Long = 40_000L

    @Volatile
    var chargingTickIntervalMs: Long = 40_000L

    fun start() {
        registerWakeupReceiverIfNeeded()
        cancelEarlyTick()
        tickScheduler.start(tickIntervalMs)
    }

    fun stop() {
        tickScheduler.stop()
        cancelEarlyTick()
        cancelM2mDebounceRecheck()
        unregisterWakeupReceiver()
        releaseWakeupWakeLock()
    }

    private fun cancelM2mDebounceRecheck() {
        m2mDebounceFuture?.cancel(false)
        m2mDebounceFuture = null
    }

    private fun scheduleM2mDebounceRecheck(appCtx: Context, delayMs: Long) {
        cancelM2mDebounceRecheck()
        if (!ForwardService.isRunning) return
        try {
            m2mDebounceFuture = appScheduler.schedule({
                if (ForwardService.isRunning && M2mManager.state.value.isEnabled) {
                    val recheckTarget = M2mManager.state.value.activeCandidateName
                    if (M2mManager.checkSwitchDebounceRemainingMs(recheckTarget) <= 0L) {
                        MfcaM2mService.sync(appCtx)
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    fun cancelEarlyTick() {
        earlyTickFuture?.cancel(false)
        earlyTickFuture = null
        cancelWakeupAlarm()
    }

    private fun scheduleEarlyTick(delayMs: Long?) {
        cancelEarlyTick()
        if (!ForwardService.isRunning || delayMs == null) return
        val boundedDelayMs = delayMs.coerceAtLeast(1L)
        if (boundedDelayMs < tickIntervalMs) {
            try {
                earlyTickFuture = appScheduler.schedule({
                    tickScheduler.request()
                }, boundedDelayMs, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
        }
        // ScheduledExecutorService 在设备休眠时不会唤醒 CPU，使用 AlarmManager 兜底准时唤醒 MQTT 心跳
        scheduleWakeupAlarm(boundedDelayMs)
    }

    private fun registerWakeupReceiverIfNeeded() {
        if (wakeupReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != wakeupAction || !ForwardService.isRunning) return
                acquireWakeupWakeLock()
                tickScheduler.request()
            }
        }
        try {
            service.registerReceiver(receiver, IntentFilter(wakeupAction), Context.RECEIVER_NOT_EXPORTED)
            wakeupReceiver = receiver
            val intent = Intent(wakeupAction).setPackage(service.packageName)
            wakeupPendingIntent = PendingIntent.getBroadcast(
                service,
                TICK_WAKEUP_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } catch (e: Exception) {
            LogManager.logWarn("SERVICE", "Failed to register tick wakeup receiver: ${e.message}")
        }
    }

    private fun unregisterWakeupReceiver() {
        val receiver = wakeupReceiver ?: return
        wakeupReceiver = null
        try {
            service.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        wakeupPendingIntent?.cancel()
        wakeupPendingIntent = null
    }

    private fun scheduleWakeupAlarm(delayMs: Long) {
        val pendingIntent = wakeupPendingIntent ?: return
        val alarmManager = service.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAtMs = SystemClock.elapsedRealtime() + delayMs
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent,
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent,
                )
            }
        } catch (e: Exception) {
            LogManager.logDebug("SERVICE", "Failed to schedule tick wakeup alarm: ${e.message}")
        }
    }

    private fun cancelWakeupAlarm() {
        val pendingIntent = wakeupPendingIntent ?: return
        val alarmManager = service.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            alarmManager.cancel(pendingIntent)
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeupWakeLock() {
        synchronized(wakeLockGuard) {
            wakeLockReleaseFuture?.cancel(false)
            wakeLockReleaseFuture = null
            val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeupWakeLock
                ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mfca:tick-wakeup").apply {
                    setReferenceCounted(false)
                    wakeupWakeLock = this
                }
            if (!wl.isHeld) {
                wl.acquire(TICK_WAKEUP_WAKELOCK_TIMEOUT_MS)
            }
        }
    }

    private fun scheduleWakeupWakeLockRelease() {
        synchronized(wakeLockGuard) {
            if (wakeupWakeLock?.isHeld != true) return
            wakeLockReleaseFuture?.cancel(false)
            // 留出短暂宽限窗口，确保 Paho CommsSender 线程将 PINGREQ 写入底层 Socket
            try {
                wakeLockReleaseFuture = appScheduler.schedule(
                    { releaseWakeupWakeLock() },
                    TICK_WAKEUP_RELEASE_GRACE_MS,
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                releaseWakeupWakeLock()
            }
        }
    }

    private fun releaseWakeupWakeLock() {
        synchronized(wakeLockGuard) {
            wakeLockReleaseFuture?.cancel(false)
            wakeLockReleaseFuture = null
            try {
                if (wakeupWakeLock?.isHeld == true) {
                    wakeupWakeLock?.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private val vpnTickRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    fun onTick() {
        cancelEarlyTick()
        if (!ForwardService.isRunning) {
            releaseWakeupWakeLock()
            return
        }
        try {
            val now = System.currentTimeMillis()
            lastTickTime = now
            tickCount++
            LogManager.logDebug("SERVICE", "Tick #$tickCount start")

            val nextLinkTickDelayMs = LinkManager.onTick()
            // VPN 订阅配置刷新可能发生慢网络下载，移至后台单飞线程，避免阻塞单线程 Tick 与 WakeLock
            if (vpnTickRunning.compareAndSet(false, true)) {
                val appCtx = service.applicationContext
                try {
                    Thread({
                        try {
                            val vpnConfigChanged = M2mManager.onTick(appCtx)
                            M2mManager.refresh()
                            if (M2mManager.state.value.isEnabled) {
                                if (vpnConfigChanged) {
                                    cancelM2mDebounceRecheck()
                                    ContextCompat.startForegroundService(
                                        appCtx,
                                        MfcaM2mService.refreshIntent(appCtx, forceRestart = true),
                                    )
                                } else {
                                    val target = M2mManager.state.value.activeCandidateName
                                    val remainingMs = M2mManager.checkSwitchDebounceRemainingMs(target)
                                    if (remainingMs <= 0L) {
                                        cancelM2mDebounceRecheck()
                                        MfcaM2mService.sync(appCtx)
                                    } else {
                                        // 5 秒防抖到期后再触发一次同步确认，避免网络抖动反复重建 TUN
                                        scheduleM2mDebounceRecheck(appCtx, remainingMs + 100L)
                                    }
                                }
                                MfcaM2mService.tryApplyPendingLogLevel()
                            } else {
                                cancelM2mDebounceRecheck()
                            }
                        } catch (e: Exception) {
                            LogManager.logWarn("SERVICE", "Async M2M tick error: ${e.message}")
                        } finally {
                            vpnTickRunning.set(false)
                        }
                    }, "m2m-tick-sync").apply {
                        isDaemon = true
                        start()
                    }
                } catch (t: Throwable) {
                    vpnTickRunning.set(false)
                    LogManager.logWarn("SERVICE", "Failed to start M2M tick thread: ${t.message}")
                }
            }
            if (LogManager.isDebugEnabled() && M2mManager.state.value.runtimeStatus == M2mRuntimeStatus.running) {
                M2mManager.logTrafficStats()
            }

            InputManager.onTick()
            QueueManager.onTick()

            if (tickCount % FAILURE_RESET_TICK_INTERVAL == 0) {
                LinkManager.onFailureResetTick()
            }

            if (now - lastNotificationPresenceCheckMs >= NOTIFICATION_PRESENCE_CHECK_INTERVAL_MS) {
                service.checkNotificationPresenceNow("periodic_10m")
                service.invalidateNotificationStatsCache()
                service.updateNotification()
            }

            if (now - lastNotifyHistoryCleanupMs >= NOTIFY_HISTORY_CLEANUP_INTERVAL_MS) {
                lastNotifyHistoryCleanupMs = now
                NotifyHistoryCleanup.onTick(service.applicationContext)
            }

            LogManager.logDebug("SERVICE", "Tick #$tickCount end, flushing logs")
            LogManager.flush()
            OutputManager.flushAllFileOutputs()

            scheduleEarlyTick(nextLinkTickDelayMs)
        } finally {
            scheduleWakeupWakeLockRelease()
        }
    }

    fun doTriggerTick() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastTickTime
        if (elapsed < MIN_TICK_INTERVAL_MS) {
            LogManager.logDebug("SERVICE", "TriggerTick debounced: ${elapsed}ms < ${MIN_TICK_INTERVAL_MS}ms")
            return
        }
        LogManager.logDebug("SERVICE", "TriggerTick: event-driven early tick (last was ${elapsed}ms ago)")
        tickScheduler.request()
    }

    fun updateChargingState(charging: Boolean) {
        val oldInterval = tickIntervalMs
        isCharging = charging
        tickIntervalMs = if (charging) chargingTickIntervalMs else normalTickIntervalMs
        if (tickIntervalMs != oldInterval) {
            LogManager.logDebug("SERVICE", "Tick interval changed: ${oldInterval}ms → ${tickIntervalMs}ms (charging=$charging)")
            start()
        }
        doTriggerTick()
    }

    fun updateConfigIntervals(
        normalIntervalMs: Long,
        chargingIntervalMs: Long
    ) {
        normalTickIntervalMs = normalIntervalMs
        chargingTickIntervalMs = chargingIntervalMs
        val newInterval = if (isCharging) chargingTickIntervalMs else normalTickIntervalMs
        if (newInterval != tickIntervalMs) {
            tickIntervalMs = newInterval
            start()
            LogManager.logDebug("CONFIG", "Tick interval updated to ${newInterval}ms (charging=$isCharging)")
        }
    }
}

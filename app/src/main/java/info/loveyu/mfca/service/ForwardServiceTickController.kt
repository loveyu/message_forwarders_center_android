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
    private var deferredTriggerTickFuture: ScheduledFuture<*>? = null
    private var m2mDebounceFuture: ScheduledFuture<*>? = null
    private val triggerTickGuard = Any()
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
        cancelDeferredTriggerTick()
        cancelM2mDebounceRecheck()
        unregisterWakeupReceiver()
        releaseWakeupWakeLock()
    }

    private fun cancelDeferredTriggerTick() {
        synchronized(triggerTickGuard) {
            deferredTriggerTickFuture?.cancel(false)
            deferredTriggerTickFuture = null
        }
    }

    private fun cancelM2mDebounceRecheck() {
        synchronized(triggerTickGuard) {
            m2mDebounceFuture?.cancel(false)
            m2mDebounceFuture = null
        }
    }

    private fun scheduleM2mDebounceRecheck(appCtx: Context, delayMs: Long) {
        synchronized(triggerTickGuard) {
            m2mDebounceFuture?.cancel(false)
            m2mDebounceFuture = null
            if (!ForwardService.isRunning) return
            try {
                m2mDebounceFuture =
                    appScheduler.schedule(
                        {
                            if (!ForwardService.isRunning) return@schedule
                            // 防抖到期前重新采样最新网络状态，防止 5s 内网络恢复后凭过期快照误切
                            M2mManager.refresh()
                            val state = M2mManager.state.value
                            if (state.isEnabled) {
                                val recheckTarget = state.activeCandidateName
                                if (recheckTarget == null && !state.hasActiveNetwork && state.runningCandidateName != null) {
                                    return@schedule
                                }
                                if (M2mManager.checkSwitchDebounceRemainingMs(recheckTarget) <= 0L) {
                                    MfcaM2mService.sync(appCtx)
                                }
                            }
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS,
                    )
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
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

    private val vpnSyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val vpnConfigRefreshRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val syncthingSyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    fun onTick() {
        cancelEarlyTick()
        cancelDeferredTriggerTick()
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
            val appCtx = service.applicationContext
            // 通道 1（快路径）：独立执行网络条件刷新与候选切换同步，绝不被慢订阅 HTTP 下载阻塞
            if (vpnSyncRunning.compareAndSet(false, true)) {
                try {
                    Thread({
                        try {
                            M2mManager.refresh()
                            val state = M2mManager.state.value
                            if (state.isEnabled) {
                                val target = state.activeCandidateName
                                if (target == null && !state.hasActiveNetwork && state.runningCandidateName != null) {
                                    // 地铁等短暂无网期间保持原运行态不拆 TUN，取消待切换定时
                                    cancelM2mDebounceRecheck()
                                } else {
                                    val remainingMs = M2mManager.checkSwitchDebounceRemainingMs(target)
                                    if (remainingMs <= 0L) {
                                        cancelM2mDebounceRecheck()
                                        val alreadyHealthyRunning =
                                            target != null &&
                                                target == state.runningCandidateName &&
                                                state.runtimeStatus == M2mRuntimeStatus.running &&
                                                !state.needsRestart
                                        val alreadyIdleNoMatch =
                                            target == null &&
                                                state.runningCandidateName == null &&
                                                state.runtimeStatus == M2mRuntimeStatus.idle &&
                                                state.candidates.none { it.config.enabled && it.networkMatched && !it.configCacheState.isCached }
                                        if (!alreadyHealthyRunning && !alreadyIdleNoMatch) {
                                            MfcaM2mService.sync(appCtx)
                                        }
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
                            LogManager.logWarn("SERVICE", "Async M2M sync tick error: ${e.message}")
                        } finally {
                            vpnSyncRunning.set(false)
                        }
                    }, "m2m-tick-sync").apply {
                        isDaemon = true
                        start()
                    }
                } catch (t: Throwable) {
                    vpnSyncRunning.set(false)
                    LogManager.logWarn("SERVICE", "Failed to start M2M sync thread: ${t.message}")
                }
            }

            // 通道 2（慢路径）：独立后台执行订阅定时刷新与未缓存候选预下载（弱网超时不影响切网）
            if (vpnConfigRefreshRunning.compareAndSet(false, true)) {
                try {
                    Thread({
                        try {
                            val vpnConfigChanged = M2mManager.onTick(appCtx)
                            if (vpnConfigChanged && M2mManager.state.value.isEnabled) {
                                cancelM2mDebounceRecheck()
                                ContextCompat.startForegroundService(
                                    appCtx,
                                    MfcaM2mService.refreshIntent(appCtx, forceRestart = true),
                                )
                            }
                        } catch (e: Exception) {
                            LogManager.logWarn("SERVICE", "Async M2M config refresh error: ${e.message}")
                        } finally {
                            vpnConfigRefreshRunning.set(false)
                        }
                    }, "m2m-tick-refresh").apply {
                        isDaemon = true
                        start()
                    }
                } catch (t: Throwable) {
                    vpnConfigRefreshRunning.set(false)
                    LogManager.logWarn("SERVICE", "Failed to start M2M config refresh thread: ${t.message}")
                }
            }
            if (LogManager.isDebugEnabled() && M2mManager.state.value.runtimeStatus == M2mRuntimeStatus.running) {
                M2mManager.logTrafficStats()
            }

            InputManager.onTick()
            QueueManager.onTick()

            if (syncthingSyncRunning.compareAndSet(false, true)) {
                try {
                    Thread({
                        try {
                            info.loveyu.mfca.syncthing.SyncthingPluginManager.onTick(appCtx)
                        } catch (e: Exception) {
                            LogManager.logWarn("SERVICE", "Async Syncthing sync tick error: ${e.message}")
                        } finally {
                            syncthingSyncRunning.set(false)
                        }
                    }, "syncthing-tick-sync").apply {
                        isDaemon = true
                        start()
                    }
                } catch (t: Throwable) {
                    syncthingSyncRunning.set(false)
                    LogManager.logWarn("SERVICE", "Failed to start Syncthing sync thread: ${t.message}")
                }
            }

            if (tickCount % FAILURE_RESET_TICK_INTERVAL == 0) {
                LinkManager.onFailureResetTick()
            }

            if (now - lastNotificationPresenceCheckMs >= NOTIFICATION_PRESENCE_CHECK_INTERVAL_MS) {
                service.invalidateNotificationStatsCache()
                service.checkNotificationPresenceNow("periodic_10m")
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
            val remainingMs = (MIN_TICK_INTERVAL_MS - elapsed).coerceAtLeast(100L)
            // 节流窗口内合并预约延迟 tick 而非直接丢弃，避免 WiFi onLost → 1s 后 4G onAvailable 被吞掉
            synchronized(triggerTickGuard) {
                val existing = deferredTriggerTickFuture
                if (existing == null || existing.isDone) {
                    LogManager.logDebug("SERVICE", "TriggerTick throttled (${elapsed}ms < ${MIN_TICK_INTERVAL_MS}ms), coalescing in ${remainingMs}ms")
                    try {
                        deferredTriggerTickFuture =
                            appScheduler.schedule(
                                {
                                    synchronized(triggerTickGuard) { deferredTriggerTickFuture = null }
                                    if (ForwardService.isRunning) {
                                        tickScheduler.request()
                                    }
                                },
                                remainingMs,
                                TimeUnit.MILLISECONDS,
                            )
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                    }
                }
            }
            return
        }
        cancelDeferredTriggerTick()
        LogManager.logDebug("SERVICE", "TriggerTick: event-driven early tick (last was ${elapsed}ms ago)")
        tickScheduler.request()
    }

    private val intervalLock = Any()

    fun updateChargingState(charging: Boolean) {
        val changed =
            synchronized(intervalLock) {
                val oldInterval = tickIntervalMs
                isCharging = charging
                tickIntervalMs = if (charging) chargingTickIntervalMs else normalTickIntervalMs
                if (tickIntervalMs != oldInterval) {
                    LogManager.logDebug("SERVICE", "Tick interval changed: ${oldInterval}ms → ${tickIntervalMs}ms (charging=$charging)")
                    true
                } else {
                    false
                }
            }
        if (changed) start()
        doTriggerTick()
    }

    fun updateConfigIntervals(
        normalIntervalMs: Long,
        chargingIntervalMs: Long
    ) {
        val newIntervalToStart =
            synchronized(intervalLock) {
                normalTickIntervalMs = normalIntervalMs
                chargingTickIntervalMs = chargingIntervalMs
                val newInterval = if (isCharging) chargingTickIntervalMs else normalTickIntervalMs
                if (newInterval != tickIntervalMs) {
                    tickIntervalMs = newInterval
                    newInterval
                } else {
                    null
                }
            }
        if (newIntervalToStart != null) {
            start()
            LogManager.logDebug("CONFIG", "Tick interval updated to ${newIntervalToStart}ms (charging=$isCharging)")
        }
    }
}

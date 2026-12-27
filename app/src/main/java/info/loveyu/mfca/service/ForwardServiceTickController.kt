package info.loveyu.mfca.service

import android.content.Context
import androidx.core.content.ContextCompat
import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.notification.NotifyHistoryCleanup
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class ForwardServiceTickController(
    private val service: ForwardService,
    private val appScheduler: ScheduledExecutorService
) {
    companion object {
        const val FAILURE_RESET_TICK_INTERVAL = 20
        const val MIN_TICK_INTERVAL_MS = 5_000L
        private const val NOTIFICATION_PRESENCE_CHECK_INTERVAL_MS = 10 * 60 * 1000L
        private const val NOTIFY_HISTORY_CLEANUP_INTERVAL_MS = 60 * 60 * 1000L
    }

    private val wakeupHelper = TickWakeupHelper(service, appScheduler)
    private val tickScheduler = CoalescingTicker(
        scheduler = appScheduler,
        onTick = { onTick() },
        onError = { e -> LogManager.logError("SERVICE", "Tick execution error: ${e.message}") }
    )
    private var earlyTickFuture: ScheduledFuture<*>? = null
    private var deferredTriggerTickFuture: ScheduledFuture<*>? = null
    private var m2mDebounceFuture: ScheduledFuture<*>? = null
    private val triggerTickGuard = Any()
    private val earlyTickLock = Any()
    private val pendingRefreshWakeups = AtomicInteger(0)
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
        wakeupHelper.registerReceiverIfNeeded { tickScheduler.request() }
        LinkManager.setOnMqttPingIdleListener {
            wakeupHelper.onMqttPingIdle(
                hasPendingPing = { LinkManager.hasPendingMqttPing() },
                hasPendingWakeup = { hasPendingWakeupWork() },
            )
        }
        cancelEarlyTick()
        tickScheduler.start(tickIntervalMs)
    }

    /** 仅重排周期 ticker 间隔，不取消已登记的 MQTT/WS Doze 精确唤醒闹钟。 */
    private fun restartPeriodicTicker() {
        tickScheduler.start(tickIntervalMs)
    }

    private fun hasPendingWakeupWork(): Boolean {
        if (wakeupHelper.wakeupPending || pendingRefreshWakeups.get() > 0) return true
        return synchronized(triggerTickGuard) {
            val f = deferredTriggerTickFuture
            f != null && !f.isDone
        }
    }

    fun stop() {
        LinkManager.setOnMqttPingIdleListener(null)
        tickScheduler.stop()
        cancelEarlyTick()
        cancelDeferredTriggerTick()
        cancelM2mDebounceRecheck()
        wakeupHelper.wakeupPending = false
        wakeupHelper.unregisterReceiver()
        wakeupHelper.releaseWakeLock()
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
        synchronized(earlyTickLock) {
            earlyTickFuture?.cancel(false)
            earlyTickFuture = null
            wakeupHelper.cancelAlarm()
        }
    }

    /** 按所有已连接 MQTT/WS 链路的最短剩余保活时间刷新唤醒闹钟（用于异步建连完成后立即登记保活）。 */
    fun refreshLinkWakeup() {
        if (!ForwardService.isRunning) return
        pendingRefreshWakeups.incrementAndGet()
        wakeupHelper.acquireWakeLock()
        try {
            appScheduler.execute {
                try {
                    if (!ForwardService.isRunning || wakeupHelper.tickInProgress) return@execute
                    val nextDelayMs = LinkManager.getNextMqttTickDelayMs()
                    if (nextDelayMs != null) {
                        scheduleEarlyTick(nextDelayMs)
                    }
                } finally {
                    pendingRefreshWakeups.updateAndGet { (it - 1).coerceAtLeast(0) }
                    if (!wakeupHelper.tickInProgress) {
                        wakeupHelper.scheduleWakeLockRelease(
                            hasPendingPing = LinkManager.hasPendingMqttPing(),
                            hasPendingWakeup = hasPendingWakeupWork(),
                        )
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            pendingRefreshWakeups.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (!wakeupHelper.tickInProgress && !hasPendingWakeupWork()) {
                wakeupHelper.releaseWakeLock()
            }
        }
    }

    private fun scheduleEarlyTick(delayMs: Long?) {
        synchronized(earlyTickLock) {
            earlyTickFuture?.cancel(false)
            earlyTickFuture = null
            wakeupHelper.cancelAlarm()
            if (!ForwardService.isRunning || delayMs == null) return
            val boundedDelayMs = delayMs.coerceAtLeast(1L)
            if (boundedDelayMs < tickIntervalMs) {
                try {
                    earlyTickFuture =
                        appScheduler.schedule(
                            { tickScheduler.request() },
                            boundedDelayMs,
                            TimeUnit.MILLISECONDS,
                        )
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                }
            }
            // ScheduledExecutorService 在设备休眠时不会唤醒 CPU，使用 AlarmManager 兜底准时唤醒心跳
            wakeupHelper.scheduleAlarm(boundedDelayMs)
        }
    }

    private val vpnSyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val vpnConfigRefreshRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val syncthingSyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    fun onTick() {
        cancelEarlyTick()
        cancelDeferredTriggerTick()
        if (!ForwardService.isRunning) {
            wakeupHelper.wakeupPending = false
            wakeupHelper.releaseWakeLock()
            return
        }
        wakeupHelper.tickInProgress = true
        wakeupHelper.wakeupPending = false
        try {
            val now = MonotonicClock.elapsedRealtimeMs()
            lastTickTime = now
            tickCount++
            LogManager.logDebug("SERVICE", "Tick #$tickCount start")

            // Doze 期顺带核查单调时钟到期状态（调试 API 自动关闭与 WifiLock 超时释放）
            DebugApiManager.expireIfNeeded(now)
            service.lockController.checkWifiLockTimeoutIfNeeded(now)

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
                                        // needsRestart=true 表示等待显式重启；同候选已健康运行时不发无意义的 forceRestart=false sync
                                        val alreadyHealthyRunning =
                                            target != null &&
                                                target == state.runningCandidateName &&
                                                state.runtimeStatus == M2mRuntimeStatus.running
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

            if (lastNotificationPresenceCheckMs == 0L || now - lastNotificationPresenceCheckMs >= NOTIFICATION_PRESENCE_CHECK_INTERVAL_MS) {
                service.invalidateNotificationStatsCache()
                service.checkNotificationPresenceNow("periodic_10m")
            }

            if (lastNotifyHistoryCleanupMs == 0L || now - lastNotifyHistoryCleanupMs >= NOTIFY_HISTORY_CLEANUP_INTERVAL_MS) {
                lastNotifyHistoryCleanupMs = now
                NotifyHistoryCleanup.onTick(service.applicationContext)
            }

            LogManager.logDebug("SERVICE", "Tick #$tickCount end, flushing logs")
            LogManager.flush()
            OutputManager.flushAllFileOutputs()

            scheduleEarlyTick(nextLinkTickDelayMs)
        } finally {
            wakeupHelper.tickInProgress = false
            wakeupHelper.scheduleWakeLockRelease(
                hasPendingPing = LinkManager.hasPendingMqttPing(),
                hasPendingWakeup = hasPendingWakeupWork(),
            )
        }
    }

    fun doTriggerTick() {
        if (!ForwardService.isRunning) return
        val now = MonotonicClock.elapsedRealtimeMs()
        val elapsed = now - lastTickTime
        if (lastTickTime > 0L && elapsed in 0 until MIN_TICK_INTERVAL_MS) {
            val remainingMs = (MIN_TICK_INTERVAL_MS - elapsed).coerceAtLeast(100L)
            // 节流窗口内合并预约延迟 tick 而非直接丢弃，避免 WiFi onLost → 1s 后 4G onAvailable 被吞掉
            synchronized(triggerTickGuard) {
                val existing = deferredTriggerTickFuture
                if (existing == null || existing.isDone) {
                    LogManager.logDebug("SERVICE", "TriggerTick throttled (${elapsed}ms < ${MIN_TICK_INTERVAL_MS}ms), coalescing in ${remainingMs}ms")
                    try {
                        // 持短时 WakeLock 护航节流等待，防止熄屏期 CPU 在 5s 窗口内休眠导致延迟 tick 冻结
                        wakeupHelper.acquireWakeLock()
                        deferredTriggerTickFuture =
                            appScheduler.schedule(
                                {
                                    synchronized(triggerTickGuard) { deferredTriggerTickFuture = null }
                                    if (ForwardService.isRunning) {
                                        // 先标 wakeupPending 并刷新 8s WakeLock，堵住投递到 onTick() 启动间的提前释放间隙
                                        wakeupHelper.wakeupPending = true
                                        wakeupHelper.acquireWakeLock()
                                        tickScheduler.request()
                                    } else {
                                        wakeupHelper.wakeupPending = false
                                        wakeupHelper.releaseWakeLock()
                                    }
                                },
                                remainingMs,
                                TimeUnit.MILLISECONDS,
                            )
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        if (!wakeupHelper.tickInProgress && !hasPendingWakeupWork()) {
                            wakeupHelper.releaseWakeLock()
                        }
                    }
                }
            }
            return
        }
        cancelDeferredTriggerTick()
        LogManager.logDebug("SERVICE", "TriggerTick: event-driven early tick (last was ${elapsed}ms ago)")
        wakeupHelper.wakeupPending = true
        wakeupHelper.acquireWakeLock()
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
        if (changed) restartPeriodicTicker()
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
            restartPeriodicTicker()
            LogManager.logDebug("CONFIG", "Tick interval updated to ${newIntervalToStart}ms (charging=$isCharging)")
        }
    }
}

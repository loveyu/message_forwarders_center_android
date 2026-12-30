package info.loveyu.mfca.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 负责 Doze 唤醒闹钟与短时 WakeLock 生命周期管理。
 *
 * 在途存在 MQTT PINGREQ 时自动延长释放宽限至 [TICK_WAKEUP_PING_GRACE_MS]，
 * 收到 PINGRESP 后通过 [onMqttPingIdle] 提前释放唤醒锁。
 */
internal class TickWakeupHelper(
    private val service: ForwardService,
    private val appScheduler: ScheduledExecutorService,
) {
    companion object {
        private const val TICK_WAKEUP_WAKELOCK_TIMEOUT_MS = 8_000L
        private const val TICK_WAKEUP_RELEASE_GRACE_MS = 500L
        private const val TICK_WAKEUP_PING_GRACE_MS = 3_500L
        private const val TICK_WAKEUP_REQUEST_CODE = 10042

        /** 判定休眠唤醒闹钟是否存在权限/白名单降级风险；返回 null 表示配置完整。 */
        internal fun resolveAlarmDegradationWarning(
            canScheduleExactAlarms: Boolean,
            batteryOptimizationIgnored: Boolean,
        ): String? =
            when {
                !canScheduleExactAlarms && !batteryOptimizationIgnored ->
                    "精确闹钟未授权且未加入系统原生电池优化白名单，MQTT 休眠保活已降级为非精确闹钟（易被系统对齐推迟导致断连）"
                !canScheduleExactAlarms ->
                    "精确闹钟未授权，MQTT 休眠保活已降级为非精确闹钟（易被系统对齐推迟导致断连）"
                !batteryOptimizationIgnored ->
                    "未加入系统原生电池优化白名单，Doze 休眠期精确闹钟仍会被系统节流（约 9 分钟/次），易导致夜间 MQTT 心跳超时断连，请在「设置 → 开机自启动」放行"
                else -> null
            }
    }

    private val wakeupAction: String = "${service.packageName}.ACTION_TICK_WAKEUP"
    private val wakeLockGuard = Any()
    private val inexactAlarmWarned = AtomicBoolean(false)
    private val batteryOptWarned = AtomicBoolean(false)
    private var wakeLockReleaseFuture: ScheduledFuture<*>? = null
    private var wakeupReceiver: BroadcastReceiver? = null
    private var wakeupPendingIntent: PendingIntent? = null
    private var wakeupWakeLock: PowerManager.WakeLock? = null

    @Volatile
    var tickInProgress: Boolean = false

    @Volatile
    var wakeupPending: Boolean = false

    fun registerReceiverIfNeeded(onWakeup: () -> Unit) {
        if (wakeupReceiver != null) return
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != wakeupAction || !ForwardService.isRunning) return
                    wakeupPending = true
                    acquireWakeLock()
                    onWakeup()
                }
            }
        try {
            service.registerReceiver(receiver, IntentFilter(wakeupAction), Context.RECEIVER_NOT_EXPORTED)
            wakeupReceiver = receiver
            val intent = Intent(wakeupAction).setPackage(service.packageName)
            wakeupPendingIntent =
                PendingIntent.getBroadcast(
                    service,
                    TICK_WAKEUP_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
        } catch (e: Exception) {
            LogManager.logWarn("SERVICE", "Failed to register tick wakeup receiver: ${e.message}")
        }
    }

    fun unregisterReceiver() {
        val receiver = wakeupReceiver ?: return
        wakeupReceiver = null
        try {
            service.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        wakeupPendingIntent?.cancel()
        wakeupPendingIntent = null
    }

    fun scheduleAlarm(delayMs: Long) {
        val pendingIntent = wakeupPendingIntent ?: return
        val alarmManager = service.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAtMs = SystemClock.elapsedRealtime() + delayMs
        try {
            val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val batteryIgnored = pm?.isIgnoringBatteryOptimizations(service.packageName) == true
            val canExact = alarmManager.canScheduleExactAlarms()
            if (canExact) {
                val hadInexactWarn = inexactAlarmWarned.getAndSet(false)
                if (batteryIgnored) {
                    val hadBatteryWarn = batteryOptWarned.getAndSet(false)
                    if (hadInexactWarn || hadBatteryWarn) {
                        LogManager.logInfo("SERVICE", "精确闹钟与系统电池优化白名单均已就绪，Doze 休眠保活恢复正常")
                    }
                } else if (batteryOptWarned.compareAndSet(false, true)) {
                    resolveAlarmDegradationWarning(canExact, batteryIgnored)?.let {
                        LogManager.logWarn("SERVICE", it)
                    }
                }
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtMs,
                        pendingIntent,
                    )
                } catch (e: SecurityException) {
                    LogManager.logWarn(
                        "SERVICE",
                        "setExactAndAllowWhileIdle 被系统拒绝，自动降级为非精确闹钟: ${e.message}",
                    )
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtMs,
                        pendingIntent,
                    )
                }
            } else {
                batteryOptWarned.set(false)
                if (inexactAlarmWarned.compareAndSet(false, true)) {
                    resolveAlarmDegradationWarning(canExact, batteryIgnored)?.let {
                        LogManager.logWarn("SERVICE", it)
                    }
                }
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

    fun cancelAlarm() {
        val pendingIntent = wakeupPendingIntent ?: return
        val alarmManager = service.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            alarmManager.cancel(pendingIntent)
        } catch (_: Exception) {
        }
    }

    fun acquireWakeLock() {
        synchronized(wakeLockGuard) {
            wakeLockReleaseFuture?.cancel(false)
            wakeLockReleaseFuture = null
            val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl =
                wakeupWakeLock
                    ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mfca:tick-wakeup").apply {
                        setReferenceCounted(false)
                        wakeupWakeLock = this
                    }
            // setReferenceCounted(false) 下重复 acquire() 会安全刷新 PowerManager 超时截止时间，避免连贯节流+心跳超过 8s 被强释
            wl.acquire(TICK_WAKEUP_WAKELOCK_TIMEOUT_MS)
        }
    }

    fun scheduleWakeLockRelease(hasPendingPing: Boolean, hasPendingWakeup: Boolean = false) {
        synchronized(wakeLockGuard) {
            if (wakeupWakeLock?.isHeld != true) return
            if (wakeupPending || hasPendingWakeup) return
            wakeLockReleaseFuture?.cancel(false)
            // 在途存在 PINGREQ 时给予足够宽限等待 PINGRESP，避免夜间基带/WiFi PSM 提前休眠
            val graceMs = if (hasPendingPing) TICK_WAKEUP_PING_GRACE_MS else TICK_WAKEUP_RELEASE_GRACE_MS
            try {
                wakeLockReleaseFuture =
                    appScheduler.schedule(
                        { releaseWakeLock() },
                        graceMs,
                        TimeUnit.MILLISECONDS,
                    )
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                releaseWakeLock()
            }
        }
    }

    fun onMqttPingIdle(
        hasPendingPing: () -> Boolean,
        hasPendingWakeup: () -> Boolean = { false },
    ) {
        if (tickInProgress || wakeupPending || hasPendingPing() || hasPendingWakeup()) return
        releaseWakeLock()
    }

    fun releaseWakeLock() {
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
}

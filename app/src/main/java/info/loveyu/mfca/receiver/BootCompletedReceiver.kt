package info.loveyu.mfca.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.AppStatusManager
import info.loveyu.mfca.util.LogManager

class BootCompletedReceiver : BroadcastReceiver() {
    companion object {
        internal const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val BOOT_START_DEDUP_MS = 5_000L
        private val lastStartDispatchAtMs = java.util.concurrent.atomic.AtomicLong(0L)

        internal fun shouldStartOnBootBroadcast(
            autoStart: Boolean,
            serviceAlive: Boolean,
            serviceRunning: Boolean,
            serviceStarting: Boolean,
        ): Boolean {
            if (!autoStart) return false
            if (serviceAlive && (serviceRunning || serviceStarting)) return false
            return true
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val status = AppStatusManager.loadStatus(context)

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            ACTION_QUICKBOOT_POWERON -> {
                if (!status.autoStart) {
                    LogManager.logInfo("BOOT", "Boot event ($action) ignored: autoStart=false")
                    return
                }
                if (
                    !shouldStartOnBootBroadcast(
                        autoStart = status.autoStart,
                        serviceAlive = ForwardService.isServiceAlive(),
                        serviceRunning = ForwardService.isRunning,
                        serviceStarting = ForwardService.isStarting,
                    )
                ) {
                    LogManager.logInfo(
                        "BOOT",
                        "Boot event ($action): service already alive/starting, skipping duplicate start",
                    )
                    return
                }
                // 确保周期看门狗已调度，即使当前启动被拦截也能形成持续保底
                ServiceWatchdogJob.schedule(context)
                LogManager.logInfo("BOOT", "Boot completed ($action), auto-starting service")
                startServiceWithFallback(context, action)
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!status.isRunning) {
                    LogManager.logDebug("BOOT", "Package replaced, previous service was not running")
                    return
                }
                if (ForwardService.isServiceAlive() && (ForwardService.isRunning || ForwardService.isStarting)) {
                    LogManager.logInfo("BOOT", "Package replaced: service already alive/starting, skipping")
                    return
                }
                LogManager.logInfo("BOOT", "Package replaced, restoring running service")
                startServiceWithFallback(context, action)
            }
        }
    }

    private fun startServiceWithFallback(context: Context, action: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastStartDispatchAtMs.get()
        if (prev != 0L && now - prev in 0 until BOOT_START_DEDUP_MS) {
            LogManager.logDebug("BOOT", "Boot start ($action) deduplicated within ${BOOT_START_DEDUP_MS}ms")
            return
        }
        if (!lastStartDispatchAtMs.compareAndSet(prev, now)) return
        val serviceIntent =
            Intent(context, ForwardService::class.java).apply {
                this.action = ForwardService.ACTION_START
            }
        try {
            context.startForegroundService(serviceIntent)
        } catch (e: Exception) {
            LogManager.logError(
                "BOOT",
                "Failed to start ForwardService on $action (${e::class.java.simpleName}): ${e.message}",
            )
            LogManager.writeExitEventSync(
                ctx = context,
                event = "boot-start-service-failed",
                reason = e.message ?: e::class.java.simpleName,
                throwable = e,
                extras = mapOf("action" to action),
            )
            // 利用 JobService 豁免上下文进行短延迟兜底拉起
            ServiceWatchdogJob.scheduleBootRetry(context)
        }
    }
}

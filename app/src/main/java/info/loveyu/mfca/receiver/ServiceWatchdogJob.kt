package info.loveyu.mfca.receiver

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.AppStatusManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences

/**
 * JobScheduler 看门狗：负责运行期崩溃保活，并作为开机自启的二道防线。
 *
 * JobService.onStartJob() 属于 Android 12+ 明确豁免启动前台服务的上下文，
 * 当开机广播被系统/OEM 临时限制或延迟时，可通过持久化 Job 与一次性短延迟重试拉起服务。
 */
class ServiceWatchdogJob : JobService() {

    companion object {
        private const val JOB_ID = 1001
        private const val BOOT_RETRY_JOB_ID = 1002
        private const val WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L
        private const val BOOT_RETRY_MIN_LATENCY_MS = 5_000L
        private const val BOOT_RETRY_MAX_DELAY_MS = 30_000L

        fun schedule(context: Context) {
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val jobInfo =
                JobInfo.Builder(JOB_ID, ComponentName(context, ServiceWatchdogJob::class.java))
                    .setPeriodic(WATCHDOG_INTERVAL_MS)
                    .setPersisted(true)
                    .build()
            val result = scheduler.schedule(jobInfo)
            if (result == JobScheduler.RESULT_SUCCESS) {
                LogManager.logDebug(
                    "WATCHDOG",
                    "Watchdog job scheduled (interval=${WATCHDOG_INTERVAL_MS / 1000}s)",
                )
            } else {
                LogManager.logWarn("WATCHDOG", "Failed to schedule watchdog job")
            }
        }

        /** 在开机广播拉起前台服务被拒绝时，调度短延迟一次性重试任务（利用 JobService 豁免上下文）。 */
        fun scheduleBootRetry(context: Context) {
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val jobInfo =
                JobInfo.Builder(
                    BOOT_RETRY_JOB_ID,
                    ComponentName(context, ServiceWatchdogJob::class.java),
                )
                    .setMinimumLatency(BOOT_RETRY_MIN_LATENCY_MS)
                    .setOverrideDeadline(BOOT_RETRY_MAX_DELAY_MS)
                    .setPersisted(true)
                    .build()
            val result = scheduler.schedule(jobInfo)
            if (result == JobScheduler.RESULT_SUCCESS) {
                LogManager.logInfo(
                    "WATCHDOG",
                    "Scheduled boot retry job (${BOOT_RETRY_MIN_LATENCY_MS / 1000}s..${BOOT_RETRY_MAX_DELAY_MS / 1000}s)",
                )
            } else {
                LogManager.logWarn("WATCHDOG", "Failed to schedule boot retry job")
            }
        }

        fun cancel(context: Context) {
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.cancel(JOB_ID)
            scheduler.cancel(BOOT_RETRY_JOB_ID)
            LogManager.logDebug("WATCHDOG", "Watchdog job cancelled (user-initiated stop)")
        }

        fun cancelBootRetry(context: Context) {
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.cancel(BOOT_RETRY_JOB_ID)
        }

        fun currentBootCount(context: Context): Int {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1)
        }

        internal fun shouldStartServiceOnWatchdog(
            isServiceAlive: Boolean,
            isBootRetryJob: Boolean,
            isRunning: Boolean,
            autoStart: Boolean,
            currentBootCount: Int,
            userStoppedBootCount: Int,
        ): Boolean {
            if (isServiceAlive) return false
            if (isRunning) return true
            if (!autoStart) return false
            if (isBootRetryJob) return true
            // 仅当设备经历了新一次重启（boot_count 与用户手动停服时不同）才按 autoStart 自动拉起
            return currentBootCount >= 0 && currentBootCount != userStoppedBootCount
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobId = params?.jobId ?: JOB_ID
        val isBootRetry = jobId == BOOT_RETRY_JOB_ID
        if (ForwardService.isServiceAlive()) {
            LogManager.logDebug("WATCHDOG", "Service is alive (jobId=$jobId), no restart needed")
            return false
        }
        val status = AppStatusManager.loadStatus(this)
        val prefs = Preferences(this)
        val bootCount = currentBootCount(this)
        val shouldStart =
            shouldStartServiceOnWatchdog(
                isServiceAlive = false,
                isBootRetryJob = isBootRetry,
                isRunning = status.isRunning,
                autoStart = status.autoStart,
                currentBootCount = bootCount,
                userStoppedBootCount = prefs.userStoppedBootCount,
            )
        if (shouldStart) {
            LogManager.logInfo(
                "WATCHDOG",
                "Starting ForwardService from watchdog (jobId=$jobId, wasRunning=${status.isRunning}, autoStart=${status.autoStart}, bootCount=$bootCount)",
            )
            try {
                val intent =
                    Intent(this, ForwardService::class.java).apply {
                        action = ForwardService.ACTION_START
                    }
                startForegroundService(intent)
            } catch (e: Exception) {
                LogManager.logWarn("WATCHDOG", "Failed to start service from watchdog: ${e.message}")
            }
        } else {
            LogManager.logDebug(
                "WATCHDOG",
                "Watchdog skipped start (jobId=$jobId, wasRunning=${status.isRunning}, autoStart=${status.autoStart}, bootCount=$bootCount, stoppedBoot=${prefs.userStoppedBootCount})",
            )
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

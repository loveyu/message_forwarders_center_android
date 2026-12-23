package info.loveyu.mfca.tools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import info.loveyu.mfca.input.appmonitor.AppMonitorRegistry
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.Executors

/** 处理程序运行状态通知栏按钮动作（禁用失效项 / 立即重检）。 */
class AppCheckActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_DISABLE_LOCAL = "info.loveyu.mfca.action.APP_CHECK_DISABLE_LOCAL"
        const val ACTION_RECHECK_LOCAL = "info.loveyu.mfca.action.APP_CHECK_RECHECK_LOCAL"
        const val ACTION_RECHECK_MONITOR = "info.loveyu.mfca.action.APP_CHECK_RECHECK_MONITOR"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_MONITOR_INPUT = "monitor_input"
        private const val TAG = "APP_CHECK_ACTION"

        private val executor =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "app-check-notif-action").apply { isDaemon = true }
            }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val targetId = intent.getStringExtra(EXTRA_TARGET_ID)?.trim().orEmpty()
        if (targetId.isEmpty()) return
        val monitorInput = intent.getStringExtra(EXTRA_MONITOR_INPUT)?.trim().orEmpty()
        val appCtx = context.applicationContext
        val pending = goAsync()

        executor.execute {
            try {
                when (action) {
                    ACTION_DISABLE_LOCAL -> {
                        val disabled = AppRuntimeCheckTool.setTargetEnabled(appCtx, targetId, enabled = false)
                        LogManager.logInfo(TAG, "通知栏操作：禁用本地检查项 id=$targetId ok=$disabled")
                    }
                    ACTION_RECHECK_LOCAL -> {
                        AppRuntimeCheckTool.runChecks(appCtx, includeDisabled = false)
                        LogManager.logInfo(TAG, "通知栏操作：立即重检本地检查清单 targetId=$targetId")
                    }
                    ACTION_RECHECK_MONITOR -> {
                        if (monitorInput.isNotEmpty()) {
                            AppMonitorRegistry.findInput(monitorInput)?.triggerManualRecheck(targetId)
                            LogManager.logInfo(TAG, "通知栏操作：立即重检监控项 $monitorInput/$targetId")
                        }
                    }
                }
            } catch (e: Exception) {
                LogManager.logWarn(TAG, "执行通知栏动作失败 action=$action target=$targetId: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}

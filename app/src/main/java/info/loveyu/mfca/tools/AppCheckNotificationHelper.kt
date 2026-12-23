package info.loveyu.mfca.tools

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.ui.tools.ToolsActivity
import info.loveyu.mfca.util.LogManager

/**
 * 程序运行状态检查统一状态栏通知助手（本地检查清单与 `inputs.appMonitor` 共用）：
 * - 区分「检查项已失效（未安装/已禁用）」「探针权限异常」「程序运行异常」三类语义与快捷动作；
 * - 按稳定 tag/id 覆盖更新，恢复健康或禁用/删除后自动撤回通知。
 */
internal object AppCheckNotificationHelper {
    private const val TAG = "APP_CHECK_NOTIFY"
    private const val CHANNEL_ID = "flowgate_app_check_alerts"
    private const val CHANNEL_NAME = "程序运行状态提醒"
    private const val NOTIF_ID_BASE = 4100

    /** 生成通知去重签名，相同签名且已通知过时不重复打扰。 */
    internal fun buildAlertSignature(result: AppCheckTargetResult): String =
        "${result.status}|${result.invalidTarget}|${result.probeWarning.orEmpty()}|${result.summary}"

    /** 判定是否需要向用户发送/更新异常通知（失效项状态不变仅提醒一次，不反复刷屏）。 */
    internal fun shouldNotifyAlert(
        previousSignature: String?,
        currentResult: AppCheckTargetResult,
    ): Boolean {
        if (currentResult.status == "healthy") return false
        return previousSignature != buildAlertSignature(currentResult)
    }

    /** 发送或更新单条程序状态告警通知；返回是否成功投递。 */
    fun showAlert(
        context: Context,
        notifKey: String,
        result: AppCheckTargetResult,
        isLocalTarget: Boolean,
        monitorInputName: String? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        if (!canPostNotifications(appCtx)) return false
        ensureChannel(appCtx)

        val target = result.target
        val notifTag = notificationTag(notifKey)
        val notifId = notificationId(notifKey)
        val isProbeOnlyIssue = !result.invalidTarget && !result.probeWarning.isNullOrBlank() && result.status == "warning"

        val title =
            when {
                result.invalidTarget -> "检查项已失效：${target.name}"
                isProbeOnlyIssue -> "检查权限异常：${target.name}"
                else -> "程序运行异常：${target.name}"
            }
        val content =
            when {
                result.invalidTarget -> "${result.summary}（应用已卸载或禁用，点击可查看或禁用此项）"
                else -> result.summary
            }

        val openPageIntent =
            Intent(appCtx, ToolsActivity::class.java).apply {
                putExtra(ToolsActivity.EXTRA_INITIAL_ROUTE, ToolsActivity.ROUTE_APP_CHECK)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        val contentPending =
            PendingIntent.getActivity(
                appCtx,
                notifId,
                openPageIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val builder =
            NotificationCompat
                .Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(result.invalidTarget)
                .setOnlyAlertOnce(false)
                .setContentIntent(contentPending)

        if (result.invalidTarget) {
            if (isLocalTarget) {
                builder.addAction(
                    0,
                    "禁用此项",
                    buildReceiverActionIntent(
                        appCtx,
                        notifId * 10 + 1,
                        AppCheckActionReceiver.ACTION_DISABLE_LOCAL,
                        notifKey,
                        target.id,
                        monitorInputName,
                    ),
                )
            }
        } else if (!isProbeOnlyIssue && result.installed && target.packageName.isNotBlank()) {
            val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(target.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val openAppPending =
                    PendingIntent.getActivity(
                        appCtx,
                        notifId * 10 + 2,
                        launchIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder.addAction(0, "打开应用", openAppPending)
            }
        }

        val recheckAction =
            if (isLocalTarget) {
                AppCheckActionReceiver.ACTION_RECHECK_LOCAL
            } else {
                AppCheckActionReceiver.ACTION_RECHECK_MONITOR
            }
        builder.addAction(
            0,
            "立即重检",
            buildReceiverActionIntent(appCtx, notifId * 10 + 3, recheckAction, notifKey, target.id, monitorInputName),
        )

        return runCatching {
            NotificationManagerCompat.from(appCtx).notify(notifTag, notifId, builder.build())
            LogManager.logInfo(TAG, "已发送程序状态通知 [$notifKey] $title - ${result.summary}")
            true
        }.getOrElse { e ->
            LogManager.logWarn(TAG, "发送程序状态通知失败 [$notifKey]: ${e.message}")
            false
        }
    }

    /** 恢复健康后撤回告警通知，可选展示短暂的恢复提示。 */
    fun showRecoveredOrCancel(
        context: Context,
        notifKey: String,
        targetName: String,
        summary: String,
        notifyOnRecover: Boolean,
    ) {
        val appCtx = context.applicationContext
        if (!notifyOnRecover || !canPostNotifications(appCtx)) {
            cancel(appCtx, notifKey)
            return
        }
        ensureChannel(appCtx)
        val notifTag = notificationTag(notifKey)
        val notifId = notificationId(notifKey)
        val notification =
            NotificationCompat
                .Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("程序已恢复正常：$targetName")
                .setContentText(summary)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setTimeoutAfter(8_000L)
                .build()
        runCatching { NotificationManagerCompat.from(appCtx).notify(notifTag, notifId, notification) }
    }

    /** 撤回指定监控目标的状态栏告警通知。 */
    fun cancel(context: Context, notifKey: String) {
        val appCtx = context.applicationContext
        runCatching {
            NotificationManagerCompat.from(appCtx).cancel(notificationTag(notifKey), notificationId(notifKey))
        }
    }

    /** 为广播动作生成唯一 Uri，确保即使 hashCode 槽位碰撞也不会跨目标覆写 PendingIntent。 */
    internal fun buildActionDataUri(action: String, notifKey: String): Uri =
        Uri.parse("flowgate://app-check/${Uri.encode(action)}/${Uri.encode(notifKey)}")

    private fun buildReceiverActionIntent(
        context: Context,
        requestCode: Int,
        action: String,
        notifKey: String,
        targetId: String,
        monitorInputName: String?,
    ): PendingIntent {
        val intent =
            Intent(context, AppCheckActionReceiver::class.java).apply {
                this.action = action
                data = buildActionDataUri(action, notifKey)
                putExtra(AppCheckActionReceiver.EXTRA_TARGET_ID, targetId)
                if (!monitorInputName.isNullOrBlank()) {
                    putExtra(AppCheckActionReceiver.EXTRA_MONITOR_INPUT, monitorInputName)
                }
            }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                description = "被监控程序异常、失效或恢复时的状态栏提醒"
                setLockscreenVisibility(Notification.VISIBILITY_PUBLIC)
            }
        manager.createNotificationChannel(channel)
    }

    private fun notificationTag(notifKey: String): String = "app_check_$notifKey"

    private fun notificationId(notifKey: String): Int = NOTIF_ID_BASE + ((notifKey.hashCode() and 0x7fffffff) % 900)
}

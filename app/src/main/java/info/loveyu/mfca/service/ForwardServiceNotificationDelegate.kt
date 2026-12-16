package info.loveyu.mfca.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.service.buildNotificationText
import info.loveyu.mfca.ui.floating.ClipboardCaptureActivity
import info.loveyu.mfca.ui.floating.InputMethodFloatingActivity
import info.loveyu.mfca.ui.floating.StatusFloatingActivity
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.util.LogManager

internal class ForwardServiceNotificationDelegate(
    private val service: ForwardService
) {
    private var lastNotificationStats: String? = null

    fun invalidateStatsCache() {
        lastNotificationStats = null
    }

    fun createNotificationChannels() {
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(
            ForwardService.CHANNEL_ID,
            service.getString(R.string.service_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "前台服务状态通知"
            enableVibration(false)
            setSound(null, null)
            setLockscreenVisibility(Notification.VISIBILITY_PUBLIC)
        }
        manager.createNotificationChannel(channel)

        val linkErrorChannel = NotificationChannel(
            ForwardService.LINK_ERROR_CHANNEL_ID,
            service.getString(R.string.link_error_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            group = ForwardService.LINK_ERROR_GROUP_ID
            setLockscreenVisibility(Notification.VISIBILITY_PUBLIC)
        }
        manager.createNotificationChannelGroup(
            NotificationChannelGroup(
                ForwardService.LINK_ERROR_GROUP_ID,
                service.getString(R.string.link_error_channel_name)
            )
        )
        manager.createNotificationChannel(linkErrorChannel)
    }

    fun createNotification(): Notification {
        val contentIntent = Intent(service, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            service, 0, contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(service, ForwardService.CHANNEL_ID)
            .setContentTitle(buildStatsText())
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        val qs = ForwardService.currentConfig?.quickSettings
        val showSendClipboard = qs?.sendClipboard ?: true
        val showSendImage = qs?.sendImage ?: true
        val showStatus = qs?.status ?: false
        val showInputMethod = qs?.inputMethodSwitcher ?: false

        var addedActions = 0
        if (ForwardService.isRunning && showSendClipboard && addedActions < 3) {
            val clipIntent =
                Intent(service, ClipboardCaptureActivity::class.java).apply {
                    action = ClipboardCaptureActivity.ACTION_SEND_CLIPBOARD
                    putExtra(ClipboardCaptureActivity.EXTRA_MODE, ClipboardCaptureActivity.MODE_CLIPBOARD)
                    flags =
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                }
            val clipPendingIntent =
                PendingIntent.getActivity(
                    service,
                    10,
                    clipIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, android.R.drawable.ic_menu_send),
                    service.getString(R.string.notification_action_send_clipboard),
                    clipPendingIntent,
                ).build(),
            )
            addedActions++
        }

        if (ForwardService.isRunning && showSendImage && addedActions < 3) {
            val imgIntent =
                Intent(service, ClipboardCaptureActivity::class.java).apply {
                    action = ClipboardCaptureActivity.ACTION_SEND_IMAGE
                    putExtra(ClipboardCaptureActivity.EXTRA_MODE, ClipboardCaptureActivity.MODE_LATEST_IMAGE)
                    flags =
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                }
            val imgPendingIntent =
                PendingIntent.getActivity(
                    service,
                    11,
                    imgIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, android.R.drawable.ic_menu_gallery),
                    service.getString(R.string.notification_action_send_image),
                    imgPendingIntent,
                ).build(),
            )
            addedActions++
        }

        if (ForwardService.isRunning && showStatus && addedActions < 3) {
            val statusIntent = Intent(service, StatusFloatingActivity::class.java)
            val statusPendingIntent = PendingIntent.getActivity(
                service, 1, statusIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, R.drawable.ic_notification_receive),
                    service.getString(R.string.notification_action_status),
                    statusPendingIntent
                ).build()
            )
            addedActions++
        }

        if (showInputMethod && addedActions < 3) {
            val inputMethodIntent = Intent(service, InputMethodFloatingActivity::class.java)
            val inputMethodPendingIntent = PendingIntent.getActivity(
                service, 3, inputMethodIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, R.drawable.ic_tile_input_method),
                    service.getString(R.string.notification_action_input_method),
                    inputMethodPendingIntent
                ).build()
            )
        }

        return builder.build()
    }

    fun startForegroundWithFallback(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasFineLocation =
                ContextCompat.checkSelfPermission(service, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            val fgsType =
                if (hasFineLocation) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                }
            try {
                service.startForeground(ForwardService.NOTIFICATION_ID, notification, fgsType)
            } catch (se: SecurityException) {
                LogManager.logWarn("SERVICE", "Location FGS rejected, falling back to remoteMessaging: ${se.message}")
                service.startForeground(
                    ForwardService.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
                )
            }
        } else {
            service.startForeground(ForwardService.NOTIFICATION_ID, notification)
        }
    }

    fun updateNotification() {
        val statsText = buildStatsText()
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isNotificationPresent = manager.activeNotifications.any { statusBarNotification ->
            statusBarNotification.id == ForwardService.NOTIFICATION_ID && statusBarNotification.tag == null
        }
        if (statsText == lastNotificationStats && isNotificationPresent) return
        lastNotificationStats = statsText
        manager.notify(ForwardService.NOTIFICATION_ID, createNotification())
    }

    private fun buildStatsText(): String {
        return ForwardService.buildNotificationText()
    }
}

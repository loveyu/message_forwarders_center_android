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
    // 缓存包含统计文本、运行态与快捷按钮开关，避免按钮变化被误去重
    @Volatile
    private var lastNotificationSignature: String? = null

    fun invalidateStatsCache() {
        lastNotificationSignature = null
    }

    fun createNotificationChannels() {
        ensureServiceChannel(service)
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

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

    companion object {
        /** 确保前台服务共用的状态通知渠道已注册（供 ForwardService 与独立启动的 MfcaM2mService 共用）。 */
        fun ensureServiceChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                ForwardService.CHANNEL_ID,
                context.getString(R.string.service_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "前台服务状态通知"
                enableVibration(false)
                setSound(null, null)
                setLockscreenVisibility(Notification.VISIBILITY_PUBLIC)
            }
            manager.createNotificationChannel(channel)
        }

        /** 生成当前前台通知状态签名（统计文本 + 运行态 + 快捷按钮开关），用于去重刷新。 */
        fun buildSignature(): String {
            val statsText = ForwardService.buildNotificationText()
            val qs = ForwardService.currentConfig?.quickSettings
            return "$statsText|${ForwardService.isRunning}|${qs?.sendClipboard ?: true}|" +
                "${qs?.sendImage ?: true}|${qs?.status ?: false}|${qs?.inputMethodSwitcher ?: false}"
        }

        /** 构建「发剪贴板」快捷入口 Intent（供通知栏与首页快捷菜单共用）。 */
        fun createSendClipboardIntent(context: Context): Intent =
            Intent(context, ClipboardCaptureActivity::class.java).apply {
                action = ClipboardCaptureActivity.ACTION_SEND_CLIPBOARD
                putExtra(ClipboardCaptureActivity.EXTRA_MODE, ClipboardCaptureActivity.MODE_CLIPBOARD)
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            }

        /** 构建「发图片」快捷入口 Intent（供通知栏与首页快捷菜单共用）。 */
        fun createSendImageIntent(context: Context): Intent =
            Intent(context, ClipboardCaptureActivity::class.java).apply {
                action = ClipboardCaptureActivity.ACTION_SEND_IMAGE
                putExtra(ClipboardCaptureActivity.EXTRA_MODE, ClipboardCaptureActivity.MODE_LATEST_IMAGE)
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            }

        /** 构建「状态」快捷入口 Intent（供通知栏与首页快捷菜单共用）。 */
        fun createStatusIntent(context: Context): Intent =
            Intent(context, StatusFloatingActivity::class.java)

        /** 构建「输入法切换」快捷入口 Intent（供通知栏与首页快捷菜单共用）。 */
        fun createInputMethodIntent(context: Context): Intent =
            Intent(context, InputMethodFloatingActivity::class.java)

        /** 统一构建 ForwardService 与 MfcaM2mService 共用的前台通知（NOTIFICATION_ID = 1）。 */
        fun buildNotification(context: Context): Notification {
            val contentIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                contentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = Notification.Builder(context, ForwardService.CHANNEL_ID)
                .setContentTitle(ForwardService.buildNotificationText())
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
                val clipPendingIntent =
                    PendingIntent.getActivity(
                        context,
                        10,
                        createSendClipboardIntent(context),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(context, android.R.drawable.ic_menu_send),
                        context.getString(R.string.notification_action_send_clipboard),
                        clipPendingIntent,
                    ).build(),
                )
                addedActions++
            }

            if (ForwardService.isRunning && showSendImage && addedActions < 3) {
                val imgPendingIntent =
                    PendingIntent.getActivity(
                        context,
                        11,
                        createSendImageIntent(context),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(context, android.R.drawable.ic_menu_gallery),
                        context.getString(R.string.notification_action_send_image),
                        imgPendingIntent,
                    ).build(),
                )
                addedActions++
            }

            if (ForwardService.isRunning && showStatus && addedActions < 3) {
                val statusPendingIntent = PendingIntent.getActivity(
                    context,
                    1,
                    createStatusIntent(context),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(context, R.drawable.ic_notification_receive),
                        context.getString(R.string.notification_action_status),
                        statusPendingIntent
                    ).build()
                )
                addedActions++
            }

            if (showInputMethod && addedActions < 3) {
                val inputMethodPendingIntent = PendingIntent.getActivity(
                    context,
                    3,
                    createInputMethodIntent(context),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(context, R.drawable.ic_tile_input_method),
                        context.getString(R.string.notification_action_input_method),
                        inputMethodPendingIntent
                    ).build()
                )
            }

            return builder.build()
        }

        internal fun resolveForegroundServiceType(
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean,
        ): Int {
            return if (hasFineLocation && hasBackgroundLocation) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            }
        }

        /**
         * 启动前台服务并在受限场景下安全降级。
         * Android 14/15+ 在 BOOT_COMPLETED 或无后台定位授权时，附加 location FGS 类型会抛出
         * SecurityException 或 ForegroundServiceStartNotAllowedException（IllegalStateException 子类），
         * 需统一降级为纯 remoteMessaging 重试，避免服务开机瞬间自杀。
         */
        internal fun startForegroundWithFallbackInternal(
            preferredType: Int,
            fallbackType: Int,
            onFallback: (Throwable) -> Unit,
            starter: (Int) -> Unit,
        ) {
            try {
                starter(preferredType)
            } catch (e: SecurityException) {
                if (preferredType == fallbackType) throw e
                onFallback(e)
                starter(fallbackType)
            } catch (e: IllegalStateException) {
                if (preferredType == fallbackType) throw e
                onFallback(e)
                starter(fallbackType)
            }
        }
    }

    fun createNotification(): Notification {
        return buildNotification(service)
    }

    fun startForegroundWithFallback(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasFineLocation =
                ContextCompat.checkSelfPermission(service, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            val hasBackgroundLocation =
                ContextCompat.checkSelfPermission(service, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            val preferredType = resolveForegroundServiceType(hasFineLocation, hasBackgroundLocation)
            val fallbackType = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            startForegroundWithFallbackInternal(
                preferredType = preferredType,
                fallbackType = fallbackType,
                onFallback = { error ->
                    LogManager.logWarn(
                        "SERVICE",
                        "Location FGS rejected (${error::class.java.simpleName}), falling back to remoteMessaging: ${error.message}",
                    )
                },
            ) { fgsType ->
                service.startForeground(ForwardService.NOTIFICATION_ID, notification, fgsType)
            }
        } else {
            service.startForeground(ForwardService.NOTIFICATION_ID, notification)
        }
        lastNotificationSignature = buildSignature()
    }

    fun updateNotification() {
        val signature = buildSignature()
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isNotificationPresent = manager.activeNotifications.any { statusBarNotification ->
            statusBarNotification.id == ForwardService.NOTIFICATION_ID && statusBarNotification.tag == null
        }
        if (signature == lastNotificationSignature && isNotificationPresent) return
        lastNotificationSignature = signature
        manager.notify(ForwardService.NOTIFICATION_ID, buildNotification(service))
    }
}

package info.loveyu.mfca.ui.notification

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import info.loveyu.mfca.input.notification.NotificationCaptureService

/**
 * 系统通知设置跳转工具，覆盖应用级、单渠道级与通知使用权设置。
 */
internal object NotificationSettingsNavigator {

    /**
     * 打开指定应用的系统通知设置页（默认当前应用）；不支持时降级到应用详情页。
     */
    fun openAppNotificationSettings(context: Context, packageName: String = context.packageName) {
        val intent =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (tryStartActivity(context, intent)) return

        val fallback =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (!tryStartActivity(context, fallback)) {
            Toast.makeText(context, "无法打开系统通知设置", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 打开本应用指定通知渠道的系统设置页，便于单独静音或屏蔽该渠道。
     */
    fun openChannelNotificationSettings(
        context: Context,
        channelName: String,
        isPopup: Boolean = false,
    ) {
        val baseId = if (channelName.startsWith("channel_")) channelName else "channel_$channelName"
        val channelId = if (isPopup && !baseId.endsWith("_popup")) "${baseId}_popup" else baseId
        val intent =
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (!tryStartActivity(context, intent)) {
            openAppNotificationSettings(context)
        }
    }

    /**
     * 打开本应用的系统「通知使用权」详情页（可配置允许读取的通知类型与系统级应用屏蔽），
     * 若当前系统不支持直达详情页，则降级到通知使用权总列表。
     */
    fun openNotificationListenerSettings(context: Context) {
        val componentName =
            ComponentName(context, NotificationCaptureService::class.java).flattenToString()
        val detailIntent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, componentName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (tryStartActivity(context, detailIntent)) return

        val listIntent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (!tryStartActivity(context, listIntent)) {
            Toast.makeText(context, "无法打开通知使用权设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}

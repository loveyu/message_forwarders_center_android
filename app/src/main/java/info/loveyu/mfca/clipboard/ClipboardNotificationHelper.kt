package info.loveyu.mfca.clipboard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.LogManager

object ClipboardNotificationHelper {
    private const val CHANNEL_ID = "clipboard_pin"
    private const val NOTIFICATION_TAG_PREFIX = "clipboard_pin_"
    private const val MAX_CONTENT_TEXT_CHARS = 500
    private const val MAX_BIG_TEXT_CHARS = 2048
    const val NOTIFICATION_ID_BASE = 10000

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "剪贴板置顶",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "置顶的剪贴板内容"
            setShowBadge(false)
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    fun pinToNotification(
        context: Context,
        record: ClipboardRecord,
        pendingIntent: PendingIntent
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            LogManager.logWarn("CLIPBOARD", "POST_NOTIFICATIONS not granted, cannot pin clipboard")
            return false
        }
        ensureChannel(context)
        val notificationId = getNotificationId(record.id)
        val summary = record.content.take(MAX_CONTENT_TEXT_CHARS)
        val bigText = record.content.take(MAX_BIG_TEXT_CHARS)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("剪贴板: ${record.content.take(30).replace('\n', ' ')}")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(tagFor(notificationId), notificationId, notification)
        }
            .onFailure { e -> LogManager.logWarn("CLIPBOARD", "Pin notification failed: ${e.message}") }
            .isSuccess
    }

    fun unpinNotification(context: Context, notificationId: Int) {
        val nm = NotificationManagerCompat.from(context)
        runCatching { nm.cancel(tagFor(notificationId), notificationId) }
        // 兼容清理旧版本无 tag 置顶通知
        runCatching { nm.cancel(notificationId) }
    }

    fun getNotificationId(recordId: Long): Int = NOTIFICATION_ID_BASE + ((recordId and 0x7fffffff).toInt() % 10_000)

    private fun tagFor(notificationId: Int): String = "$NOTIFICATION_TAG_PREFIX$notificationId"
}

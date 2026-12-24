package info.loveyu.mfca.input.notification

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import info.loveyu.mfca.util.LogManager
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 捕获到的原始系统通知负载。
 */
data class CapturedNotificationEvent(
    val notifyId: Int,
    val packageName: String,
    val appName: String,
    val title: String,
    val content: String,
    val uniqueId: String,
    val postTime: Long,
    val iconMd5: String?,
    val iconBase64: String?,
    val isSelfOutputNotify: Boolean = false,
)

/**
 * 通用通知过滤/去重扩展接口（预留能力，后续迁移 NotiHub 规则时可直接挂接）。
 */
fun interface NotificationPreFilter {
    /** 返回非空原因字符串（如 "ignored" / "deduped"）表示拦截，返回 null 表示放行。 */
    fun shouldDrop(event: CapturedNotificationEvent): String?
}

/**
 * 系统通知监听服务（整合原 notify_forwarders_android 的 NotificationListenerService）。
 */
class NotificationCaptureService : NotificationListenerService() {

    companion object {
        /** 标记由 FlowGate NotifyOutput 主动弹出的业务通知，供监听侧按配置直接丢弃。 */
        const val EXTRA_SELF_OUTPUT_NOTIFY = "mfca_self_output_notify"

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        private var instanceRef: java.lang.ref.WeakReference<NotificationCaptureService>? = null

        /** 获取当前系统通知栏活跃通知快照（未连接通知监听服务时返回空列表）。 */
        fun getActiveStatusBarNotifications(): List<StatusBarNotification> {
            val service = instanceRef?.get() ?: return emptyList()
            if (!isConnected) return emptyList()
            return try {
                service.activeNotifications?.toList().orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        }

        private val listeners = CopyOnWriteArrayList<(CapturedNotificationEvent, Boolean, Int) -> Unit>()
        private val appIconCache = ConcurrentHashMap<String, Pair<String, String>>()

        fun addListener(listener: (CapturedNotificationEvent, Boolean, Int) -> Unit) {
            listeners.addIfAbsent(listener)
        }

        fun removeListener(listener: (CapturedNotificationEvent, Boolean, Int) -> Unit) {
            listeners.remove(listener)
        }

        fun clearAppIconCache() {
            appIconCache.clear()
        }

        /** 检查系统是否已授予本应用通知使用权。 */
        fun isNotificationAccessEnabled(context: Context): Boolean {
            val enabled =
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                    ?: return false
            val expected = ComponentName(context, NotificationCaptureService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.contains(context.packageName) }
        }

        /**
         * 已授权但监听服务未连接时，主动请求系统重新绑定。
         * 覆盖安装升级或系统回收后，Android/MIUI 可能不会自动拉起监听服务。
         */
        fun requestRebindIfNeeded(context: Context): Boolean {
            if (isConnected || !isNotificationAccessEnabled(context)) return false
            return try {
                val component = ComponentName(context.applicationContext, NotificationCaptureService::class.java)
                requestRebind(component)
                LogManager.logInfo("NOTI_INPUT", "Requested NotificationCaptureService rebind")
                true
            } catch (e: Exception) {
                LogManager.logWarn("NOTI_INPUT", "Failed to request NotificationCaptureService rebind: ${e.message}")
                false
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = java.lang.ref.WeakReference(this)
        isConnected = true
        LogManager.logInfo("NOTI_INPUT", "NotificationCaptureService connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
        instanceRef = null
        LogManager.logWarn("NOTI_INPUT", "NotificationCaptureService disconnected")
        requestRebindIfNeeded(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || listeners.isEmpty()) return
        val notification = sbn.notification ?: return
        // 跳过系统分组摘要外壳通知，避免与真实子通知重复触发
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = notification.extras ?: return

        val packageName = sbn.packageName ?: return
        val isSelf = packageName == applicationContext.packageName
        // 自身前台/常驻服务通知直接丢弃，不进入捕获列表也不转发
        val selfOngoingMask = Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT
        if (isSelf && (notification.flags and selfOngoingMask) != 0) return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return

        val appName = resolveAppName(packageName)
        val uniqueId = "$packageName:${sbn.id}"
        val isSelfOutputNotify = isSelf && extras.getBoolean(EXTRA_SELF_OUTPUT_NOTIFY, false)

        // 按需提取图标（仅在至少一个 listener 开启 extractIcon 时提取，复用同一次解析）
        val iconPair = extractIconPair(notification, packageName, cornerRadiusPercent = 20)
        val event =
            CapturedNotificationEvent(
                notifyId = sbn.id,
                packageName = packageName,
                appName = appName,
                title = title,
                content = text,
                uniqueId = uniqueId,
                postTime = sbn.postTime,
                iconMd5 = iconPair?.first,
                iconBase64 = iconPair?.second,
                isSelfOutputNotify = isSelfOutputNotify,
            )

        for (listener in listeners) {
            try {
                listener.invoke(event, isSelf, 20)
            } catch (e: Exception) {
                LogManager.logWarn("NOTI_INPUT", "Listener dispatch error: ${e.message}")
            }
        }
    }

    private fun resolveAppName(packageName: String): String {
        return try {
            val pm = applicationContext.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName
        }
    }

    private fun extractIconPair(
        notification: Notification,
        packageName: String,
        cornerRadiusPercent: Int,
    ): Pair<String, String>? {
        return try {
            val largeBitmap =
                notification.getLargeIcon()?.loadDrawable(this)?.let { drawableToBitmap(it) }
            if (largeBitmap != null) {
                val rounded = applyRoundedCorners(largeBitmap, cornerRadiusPercent)
                val b64 = bitmapToBase64(rounded)
                md5Hex(b64) to b64
            } else {
                appIconCache.computeIfAbsent(packageName) {
                    val drawable = applicationContext.packageManager.getApplicationIcon(packageName)
                    val bmp = drawableToBitmap(drawable)
                    val b64 = bitmapToBase64(bmp)
                    md5Hex(b64) to b64
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = drawable.intrinsicWidth.coerceIn(1, 192)
        val height = drawable.intrinsicHeight.coerceIn(1, 192)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }

    private fun applyRoundedCorners(bitmap: Bitmap, cornerRadiusPercent: Int): Bitmap {
        if (cornerRadiusPercent <= 0) return bitmap
        val size = minOf(bitmap.width, bitmap.height)
        val radius = size * cornerRadiusPercent / 100f
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff424242.toInt() }
        canvas.drawRoundRect(RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        return output
    }

    private fun bitmapToBase64(bitmap: Bitmap): String {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 90, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun md5Hex(text: String): String {
        val bytes = Base64.decode(text, Base64.NO_WRAP)
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

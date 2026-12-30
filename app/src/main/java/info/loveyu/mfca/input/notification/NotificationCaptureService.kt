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
import android.graphics.drawable.Icon
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.LruCache
import info.loveyu.mfca.util.LogManager
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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

    private data class PendingNotificationWork(
        val notifyId: Int,
        val tag: String?,
        val packageName: String,
        val title: String,
        val content: String,
        val postTime: Long,
        val isSelf: Boolean,
        val isSelfOutputNotify: Boolean,
        val isGroupSummary: Boolean,
        val groupKey: String?,
        val largeIcon: Icon?,
    )

    companion object {
        /** 标记由 FlowGate NotifyOutput 主动弹出的业务通知，供监听侧按配置直接丢弃。 */
        const val EXTRA_SELF_OUTPUT_NOTIFY = "mfca_self_output_notify"
        private const val MAX_ICON_PX = 192
        private const val MAX_PENDING_QUEUE = 128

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
        private val appNameCache = LruCache<String, String>(256)
        private val appIconCache = LruCache<String, Pair<String, String>>(128)
        private val workerExecutor =
            ThreadPoolExecutor(
                1,
                1,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_PENDING_QUEUE),
                { r -> Thread(r, "noti-capture-worker").apply { isDaemon = true } },
                ThreadPoolExecutor.DiscardOldestPolicy(),
            ).apply { allowCoreThreadTimeOut(true) }

        fun addListener(listener: (CapturedNotificationEvent, Boolean, Int) -> Unit) {
            listeners.addIfAbsent(listener)
        }

        fun removeListener(listener: (CapturedNotificationEvent, Boolean, Int) -> Unit) {
            listeners.remove(listener)
        }

        fun clearAppIconCache() {
            appIconCache.evictAll()
            appNameCache.evictAll()
        }

        /** 检查系统是否已授予本应用通知使用权（精确比对包名与组件名，避免 debug/release 互相误判）。 */
        fun isNotificationAccessEnabled(context: Context): Boolean {
            val enabled =
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                    ?: return false
            val targetPkg = context.packageName
            val targetCls = NotificationCaptureService::class.java.name
            return enabled.split(':').any { raw ->
                val cn = ComponentName.unflattenFromString(raw.trim()) ?: return@any false
                cn.packageName == targetPkg && cn.className == targetCls
            }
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

        /** 按最大边长限制安全缩放 BitmapDrawable/Drawable，返回 (bitmap, shouldRecycle)。 */
        internal fun scaleDrawableToBitmap(drawable: Drawable, maxPx: Int = MAX_ICON_PX): Pair<Bitmap, Boolean> {
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                val src = drawable.bitmap
                val maxSide = maxOf(src.width, src.height)
                if (maxSide <= maxPx) return src to false
                val ratio = maxPx.toFloat() / maxSide.toFloat()
                val dstW = (src.width * ratio).toInt().coerceAtLeast(1)
                val dstH = (src.height * ratio).toInt().coerceAtLeast(1)
                return Bitmap.createScaledBitmap(src, dstW, dstH, true) to true
            }
            val width = drawable.intrinsicWidth.coerceIn(1, maxPx)
            val height = drawable.intrinsicHeight.coerceIn(1, maxPx)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            return bmp to true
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
        val packageName = sbn.packageName ?: return
        val isSelf = packageName == applicationContext.packageName

        // 自身前台服务常驻通知直接丢弃，不进入捕获列表也不转发（保留普通 ongoing 告警）
        if (isSelf && ((notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 || (sbn.id == 1 && sbn.tag == null))) {
            return
        }
        // 自身分组摘要直接跳过；第三方分组摘要的 activeNotifications IPC 查询卸载至后台 worker，避免阻塞主线程
        val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        if (isGroupSummary && isSelf) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return

        val work =
            PendingNotificationWork(
                notifyId = sbn.id,
                tag = sbn.tag,
                packageName = packageName,
                title = title,
                content = text,
                postTime = sbn.postTime,
                isSelf = isSelf,
                isSelfOutputNotify = isSelf && extras.getBoolean(EXTRA_SELF_OUTPUT_NOTIFY, false),
                isGroupSummary = isGroupSummary,
                groupKey = sbn.groupKey,
                largeIcon = notification.getLargeIcon(),
            )
        workerExecutor.execute { processPendingWork(work) }
    }

    private fun hasNonSummarySibling(groupKey: String?): Boolean {
        if (groupKey == null) return false
        val actives =
            try {
                activeNotifications
            } catch (_: Exception) {
                null
            } ?: return false
        return actives.any { other ->
            other.groupKey == groupKey &&
                (other.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        }
    }

    private fun processPendingWork(work: PendingNotificationWork) {
        val currentListeners = listeners.toList()
        if (currentListeners.isEmpty()) return
        if (work.isGroupSummary && !work.isSelf && hasNonSummarySibling(work.groupKey)) return

        val appName = resolveAppName(work.packageName)
        val uniqueId =
            if (work.tag.isNullOrEmpty()) {
                "${work.packageName}:${work.notifyId}"
            } else {
                "${work.packageName}:${work.tag}:${work.notifyId}"
            }
        val iconPair =
            if (info.loveyu.mfca.input.InputManager.shouldExtractNotificationIcon()) {
                extractIconPair(work.largeIcon, work.packageName, cornerRadiusPercent = 20)
            } else {
                null
            }
        val event =
            CapturedNotificationEvent(
                notifyId = work.notifyId,
                packageName = work.packageName,
                appName = appName,
                title = work.title,
                content = work.content,
                uniqueId = uniqueId,
                postTime = work.postTime,
                iconMd5 = iconPair?.first,
                iconBase64 = iconPair?.second,
                isSelfOutputNotify = work.isSelfOutputNotify,
            )

        for (listener in currentListeners) {
            try {
                listener.invoke(event, work.isSelf, 20)
            } catch (e: Exception) {
                LogManager.logWarn("NOTI_INPUT", "Listener dispatch error: ${e.message}")
            }
        }
    }

    private fun resolveAppName(packageName: String): String {
        appNameCache.get(packageName)?.let { return it }
        val resolved =
            try {
                val pm = applicationContext.packageManager
                val appInfo = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(appInfo).toString()
            } catch (_: Exception) {
                packageName
            }
        appNameCache.put(packageName, resolved)
        return resolved
    }

    private fun extractIconPair(
        largeIcon: Icon?,
        packageName: String,
        cornerRadiusPercent: Int,
    ): Pair<String, String>? {
        return try {
            val largeDrawable = largeIcon?.loadDrawable(applicationContext)
            if (largeDrawable != null) {
                val (scaled, ownsScaled) = scaleDrawableToBitmap(largeDrawable, MAX_ICON_PX)
                var rounded: Bitmap? = null
                try {
                    rounded = applyRoundedCorners(scaled, cornerRadiusPercent)
                    encodeBitmapPair(rounded)
                } finally {
                    if (rounded != null && rounded !== scaled) rounded.recycle()
                    if (ownsScaled) scaled.recycle()
                }
            } else {
                appIconCache.get(packageName)
                    ?: run {
                        val drawable = applicationContext.packageManager.getApplicationIcon(packageName)
                        val (bmp, ownsBmp) = scaleDrawableToBitmap(drawable, MAX_ICON_PX)
                        try {
                            encodeBitmapPair(bmp).also { appIconCache.put(packageName, it) }
                        } finally {
                            if (ownsBmp) bmp.recycle()
                        }
                    }
            }
        } catch (_: Throwable) {
            null
        }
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

    private fun encodeBitmapPair(bitmap: Bitmap): Pair<String, String> {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 90, baos)
        val pngBytes = baos.toByteArray()
        val md5 = MessageDigest.getInstance("MD5").digest(pngBytes).joinToString("") { "%02x".format(it) }
        val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
        return md5 to b64
    }
}

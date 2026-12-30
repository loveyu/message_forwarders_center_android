package info.loveyu.mfca.ui.popup

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.util.LogManager

/**
 * 通用弹窗统一管理器。
 *
 * - 常规请求走主进程 [PopupActivity]；
 * - 携带 `networkHandle` 的网页请求走独立 `:popup` 进程 [PortalPopupActivity]；
 * - 当设备锁屏、后台启动受限或无通知兜底时，同步发送高优先级通知供用户点击打开。
 */
internal object PopupManager {
    private const val CHANNEL_ID = "flowgate_popup_alerts"
    private const val CHANNEL_NAME = "脚本与弹窗提醒"
    private const val FALLBACK_NOTIF_ID_BASE = 5000
    private const val DIRECT_NOTIFY_ID_BASE = 5900
    private const val NOTIF_ID_SPAN = 900

    internal fun fallbackNotifTag(key: String): String = "popup_fallback_$key"

    internal fun fallbackNotifId(key: String): Int =
        FALLBACK_NOTIF_ID_BASE + ((key.hashCode() and 0x7fffffff) % NOTIF_ID_SPAN)

    internal fun directNotifTag(key: String): String = "popup_notify_$key"

    internal fun directNotifId(key: String): Int =
        DIRECT_NOTIFY_ID_BASE + ((key.hashCode() and 0x7fffffff) % NOTIF_ID_SPAN)

    fun show(
        context: Context,
        request: PopupRequest,
        allowFallbackNotification: Boolean = true,
    ): PopupResult {
        val appCtx = context.applicationContext
        PopupResultBus.ensureReceiverRegistered(appCtx)

        val keyguard = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLocked = keyguard?.isKeyguardLocked == true
        val canOverlay = PopupPermissionHelper.canDrawOverlays(appCtx)
        val hasCustomBgRestriction = PopupPermissionHelper.hasCustomBackgroundPopupSetting()

        // 锁屏状态下不会直接拉起弹窗，直接发兜底通知（如允许）并立即返回，避免占用后台线程干等 5 分钟
        val shouldAwaitResult = request.waitForResult && !isLocked
        val future =
            if (shouldAwaitResult) {
                PopupResultBus.register(request.requestId)
            } else {
                null
            }

        val intent = buildIntent(appCtx, request)

        var launchedDirectly = false
        if (!isLocked) {
            launchedDirectly =
                runCatching {
                    appCtx.startActivity(intent)
                    true
                }.getOrElse { e ->
                    LogManager.logWarn("POPUP", "startActivity failed, fallback to notification: ${e.message}")
                    false
                }
        }

        // 锁屏、直接拉起失败、无悬浮窗权限，或带独立「后台弹出界面」开关的国产 ROM（startActivity 可能静默被拦）均发通知兜底；
        // 若弹窗成功展示，PopupActivity.onCreate/onNewIntent 会自动取消该兜底通知避免重复。
        var fallbackPosted = false
        if (allowFallbackNotification && (!launchedDirectly || !canOverlay || hasCustomBgRestriction)) {
            fallbackPosted = postFallbackNotification(appCtx, request, intent)
        }

        if (future != null && !launchedDirectly && !fallbackPosted) {
            // 既未能直接拉起又未能发兜底通知时立即收口，避免脚本线程干等 60s 超时
            PopupResultBus.complete(PopupResult(requestId = request.requestId, dismissed = true, shown = false))
        }

        return if (future != null) {
            PopupResultBus.awaitResult(request.requestId, future, request.timeoutMs)
        } else {
            PopupResult(requestId = request.requestId, shown = launchedDirectly)
        }
    }

    /** 发送独立的高优先级系统通知（供 `ui.notify` 调用）。 */
    fun notify(
        context: Context,
        title: String,
        message: String,
        url: String? = null,
        tag: String? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel(appCtx)
        val pendingIntent =
            url
                ?.let { info.loveyu.mfca.ui.component.sanitizeHttpUrl(it) }
                ?.let { safeUrl ->
                    PendingIntent.getActivity(
                        appCtx,
                        (tag ?: safeUrl).hashCode(),
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(safeUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                }

        val notification =
            NotificationCompat
                .Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title.ifBlank { "FlowGate 提醒" })
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .apply {
                    if (pendingIntent != null) setContentIntent(pendingIntent)
                }.build()

        val key = tag ?: "$title:$message"
        return runCatching {
            NotificationManagerCompat.from(appCtx).notify(directNotifTag(key), directNotifId(key), notification)
            true
        }.getOrDefault(false)
    }

    /** 弹窗界面真正展示后取消对应的兜底通知，避免成功弹窗后通知栏残留重复项。 */
    fun cancelFallbackNotification(context: Context, request: PopupRequest) {
        val key = request.tag ?: request.requestId
        runCatching {
            NotificationManagerCompat.from(context.applicationContext)
                .cancel(fallbackNotifTag(key), fallbackNotifId(key))
        }
    }

    // ── Helpers ──

    private const val MAX_INLINE_REQUEST_BYTES = 256 * 1024
    private const val MAX_FILE_REQUEST_BYTES = 4L * 1024 * 1024

    /** 从 Intent（内联 JSON 或 cacheDir 临时文件）解析弹窗请求，并清理已消费的大请求临时文件。 */
    internal fun readRequestFromIntent(
        context: Context,
        intent: Intent?,
        consumeFile: Boolean = false,
    ): PopupRequest? {
        if (intent == null) return null
        val filePath = intent.getStringExtra(PopupActivity.EXTRA_REQUEST_FILE)
        if (!filePath.isNullOrBlank()) {
            return runCatching {
                val allowedDir = java.io.File(context.cacheDir, "popup_requests").canonicalFile
                val file = java.io.File(filePath).canonicalFile
                if (!file.path.startsWith(allowedDir.path + java.io.File.separator) || !file.isFile) {
                    return null
                }
                if (file.length() > MAX_FILE_REQUEST_BYTES) return null
                val json = file.readText(Charsets.UTF_8)
                if (consumeFile) runCatching { file.delete() }
                PopupRequest.fromJsonString(json)
            }.getOrNull()
        }
        val json = intent.getStringExtra(PopupActivity.EXTRA_REQUEST_JSON) ?: return null
        return runCatching { PopupRequest.fromJsonString(json) }.getOrNull()
    }

    /** 清理位于受限缓存目录下的大请求临时文件（在弹窗真正退出或被新请求替换时调用）。 */
    internal fun deleteRequestFile(context: Context, filePath: String?) {
        if (filePath.isNullOrBlank()) return
        runCatching {
            val allowedDir = java.io.File(context.cacheDir, "popup_requests").canonicalFile
            val file = java.io.File(filePath).canonicalFile
            if (file.path.startsWith(allowedDir.path + java.io.File.separator) && file.isFile) {
                file.delete()
            }
        }
    }

    private fun buildIntent(
        context: Context,
        request: PopupRequest,
    ): Intent {
        val targetClass =
            if (request.networkHandle != null && request.mode == PopupMode.URL) {
                PortalPopupActivity::class.java
            } else {
                PopupActivity::class.java
            }
        val requestJson = request.toJsonString()
        return Intent(context, targetClass).apply {
            // 唯一 URI 隔离各请求 PendingIntent，避免 PendingIntent.filterEquals 覆盖彼此 Extra
            data = android.net.Uri.parse("flowgate://popup/${request.requestId}")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            )
            if (requestJson.toByteArray(Charsets.UTF_8).size > MAX_INLINE_REQUEST_BYTES) {
                val reqDir = java.io.File(context.cacheDir, "popup_requests").apply { mkdirs() }
                val reqFile = java.io.File(reqDir, "${request.requestId}.json")
                runCatching {
                    reqFile.writeText(requestJson, Charsets.UTF_8)
                    putExtra(PopupActivity.EXTRA_REQUEST_FILE, reqFile.absolutePath)
                }.onFailure {
                    putExtra(PopupActivity.EXTRA_REQUEST_JSON, requestJson.take(128 * 1024))
                }
            } else {
                putExtra(PopupActivity.EXTRA_REQUEST_JSON, requestJson)
            }
        }
    }

    private fun postFallbackNotification(
        context: Context,
        request: PopupRequest,
        activityIntent: Intent,
    ): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel(context)
        val key = request.tag ?: request.requestId
        val notifTag = fallbackNotifTag(key)
        val notifId = fallbackNotifId(key)
        val pendingIntent =
            PendingIntent.getActivity(
                context,
                notifId,
                activityIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val title = request.title.ifBlank { "FlowGate 弹窗提醒" }
        val text =
            request.message.ifBlank {
                when (request.mode) {
                    PopupMode.URL -> request.url ?: "点击查看网页"
                    PopupMode.HTML -> "点击查看详情"
                    PopupMode.CARD -> "点击处理"
                }
            }

        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

        return runCatching {
            NotificationManagerCompat.from(context).notify(notifTag, notifId, notification)
            true
        }.getOrDefault(false)
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                description = "脚本触发的弹窗提醒与后台兜底通知"
            }
        manager.createNotificationChannel(channel)
    }
}

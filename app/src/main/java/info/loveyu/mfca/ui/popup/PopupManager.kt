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

    fun show(
        context: Context,
        request: PopupRequest,
    ): PopupResult {
        val appCtx = context.applicationContext
        PopupResultBus.ensureReceiverRegistered(appCtx)

        val future =
            if (request.waitForResult) {
                PopupResultBus.register(request.requestId)
            } else {
                null
            }

        val intent = buildIntent(appCtx, request)
        val keyguard = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLocked = keyguard?.isKeyguardLocked == true
        val canOverlay = PopupPermissionHelper.canDrawOverlays(appCtx)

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

        // 锁屏、直接拉起失败、或无悬浮窗豁免权限时发通知兜底（避免后台弹出被系统静默拦截）
        if (!launchedDirectly || !canOverlay) {
            postFallbackNotification(appCtx, request, intent)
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
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    PendingIntent.getActivity(
                        appCtx,
                        (tag ?: it).hashCode(),
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(it)).apply {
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

        val id = (tag ?: "$title:$message").hashCode()
        return runCatching {
            NotificationManagerCompat.from(appCtx).notify(id, notification)
            true
        }.getOrDefault(false)
    }

    // ── Helpers ──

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
        return Intent(context, targetClass).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            )
            putExtra(PopupActivity.EXTRA_REQUEST_JSON, request.toJsonString())
        }
    }

    private fun postFallbackNotification(
        context: Context,
        request: PopupRequest,
        activityIntent: Intent,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val notifId = (request.tag ?: request.requestId).hashCode()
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

        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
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

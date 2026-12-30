package info.loveyu.mfca.output.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.config.models.NotifyOptions
import info.loveyu.mfca.notification.NotifyHistoryDbHelper
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.cache.IconCacheManager
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 通知输出
 */
class NotifyOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config

    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val iconCacheManager = IconCacheManager.getInstance(context)
    private val historyDbHelper = NotifyHistoryDbHelper.getInstance(context)

    // 每个 output name 对应最后通知的内容和时间（用于去重）
    private val lastNotify = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    companion object {
        private const val DEDUP_INTERVAL_MS = 30_000L // 30秒
        private const val NOTIFY_ID_MIN = 30_000
        private const val NOTIFY_ID_SPAN = 1_900_000_000
        private const val SUMMARY_ID_BASE = 25_000
        private const val SUMMARY_ID_SPAN = 5_000
        private const val MAX_TITLE_CHARS = 200
        private const val MAX_CONTENT_TEXT_CHARS = 500
        private const val MAX_BIG_TEXT_CHARS = 4096
        private const val ACTION_OPEN_NOTIFY_HISTORY = "info.loveyu.mfca.ACTION_OPEN_NOTIFY_HISTORY"

        // 全局序列号生成器 (0-999 循环)
        private val sequence = AtomicInteger(0)
        // Android 通知限流按包级共享（~5/s），跨 NotifyOutput 实例共用同一限流与摘要去抖协调器
        private val sharedThrottle = NotifyThrottleCoordinator()
    }

    init {
        createNotificationChannel()
    }

    private fun fullChannelId(channelId: String, popup: Boolean = false): String =
        if (popup) "channel_${channelId}_popup" else "channel_$channelId"

    /**
     * 创建通知渠道（普通与弹窗渠道分离，确保 Android 8+ popup=true 可正常抬头弹窗）
     */
    private fun createNotificationChannel() {
        val channelId = config.channel ?: "default"
        val channelName = config.channel ?: "默认通知"
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val defaultChannel = NotificationChannel(fullChannelId(channelId, false), channelName, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "FlowGate通知: $channelName"
            enableLights(true)
            enableVibration(true)
            setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC)
            setSound(null, null)
        }
        val popupChannel = NotificationChannel(fullChannelId(channelId, true), "$channelName (弹窗)", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "FlowGate弹窗通知: $channelName"
            enableLights(true)
            enableVibration(true)
            setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC)
        }
        notificationManager.createNotificationChannel(defaultChannel)
        notificationManager.createNotificationChannel(popupChannel)
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        sendAsync(item, callback)
    }

    internal fun sendAsync(item: QueueItem, callback: ((Boolean) -> Unit)?): kotlinx.coroutines.Job? {
        if (!isAvailable()) {
            LogManager.logDebug("NOTIFY", "[$name] Skipping: network conditions not met")
            callback?.invoke(false)
            return null
        }
        try {
            val channelId = config.channel ?: "default"
            val text = item.text
            val now = System.currentTimeMillis()

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("NOTIFY", "send() - name=$name, channel=$channelId, itemId=${item.id}, dataLen=${item.data.size}")
            }

            // 解析通知选项
            val notifyOptions = NotifyOutputParser.parseNotifyOptions(item, config.options)
            val title = notifyOptions.title ?: "新消息"
            val content = notifyOptions.message ?: text
            val iconUrl = notifyOptions.icon
            val fixedIconId = notifyOptions.fixedIcon
            val popup = notifyOptions.popup
            val persistent = notifyOptions.persistent

            // 计算 tag: 支持模板，默认值为输出名称
            val tag = notifyOptions.tag?.let { expandTemplate(it, item, channelId) }
                ?: generateDefaultTag()

            // 计算 group: 支持模板，默认值与 tag 相同（按 tag 自动分组）
            val group = notifyOptions.group?.let { expandTemplate(it, item, channelId) }
                ?: tag

            // 计算 id: 支持模板，映射到独立正整数区间避开 0/-1 与预留系统 ID 段
            val rawId = notifyOptions.id?.let { expandTemplate(it, item, channelId) }?.toIntOrNull()
            val id = normalizeNotifyId(rawId ?: generateDefaultId())

            // 去重检查并立即原子占位，防止异步拉取图标窗口内并发相同消息穿透去重
            val dedupEntry = text to now
            var isDup = false
            lastNotify.compute(name) { _, prev ->
                if (prev != null && prev.first == text && now - prev.second < DEDUP_INTERVAL_MS) {
                    isDup = true
                    prev
                } else {
                    dedupEntry
                }
            }
            if (isDup) {
                LogManager.logWarn("INTERNAL", "Notify skipped (duplicated): $name")
                callback?.invoke(true)
                return null
            }

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("NOTIFY", "[$name] sending - tag=$tag, group=$group, id=$id, title=$title, hasIcon=${iconUrl != null}, popup=$popup")
            }

            // 异步获取图标并发送通知；失败/取消时回滚去重占位，确保队列重试不被误吞
            val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
            fun deliverOnce(ok: Boolean) {
                if (!ok) lastNotify.remove(name, dedupEntry)
                if (delivered.compareAndSet(false, true)) callback?.invoke(ok)
            }
            val job =
                scope.launch {
                    try {
                        val iconBitmap = iconCacheManager.getIcon(iconUrl, fixedIconId)
                        val sent =
                            sharedThrottle.withRateLimit {
                                showNotification(channelId, tag, group, id, title, content, iconBitmap, popup, persistent)
                            }
                        if (!sent) {
                            deliverOnce(false)
                            return@launch
                        }
                        // 记录通知到历史数据库
                        saveNotifyHistory(
                            notifyId = id, title = title, content = content,
                            rawData = item.text, channelId = channelId,
                            tag = tag, group = group, iconUrl = iconUrl,
                            sourceRule = item.metadata["rule"],
                            sourceInput = item.metadata["source"],
                            popup = popup, persistent = persistent
                        )
                        deliverOnce(true)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogManager.logError("INTERNAL", "Notify failed: $name - ${e.message}")
                        deliverOnce(false)
                    }
                }
            job.invokeOnCompletion { cause -> if (cause != null) deliverOnce(false) }
            return job
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Notify error: $name - ${e.message}")
            callback?.invoke(false)
            return null
        }
    }

    override fun shutdown() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /**
     * 生成默认 tag: 直接使用输出名称
     */
    private fun generateDefaultTag(): String {
        return name
    }

    /**
     * 生成默认 id（落入独立正整数区间）
     */
    private fun generateDefaultId(): Int {
        val timestamp = System.currentTimeMillis() / 1000
        val seq = sequence.incrementAndGet() % 1000
        return normalizeNotifyId((timestamp * 1000 + seq).toInt())
    }

    private fun normalizeNotifyId(raw: Int): Int {
        if (raw >= NOTIFY_ID_MIN) return raw
        return NOTIFY_ID_MIN + ((raw and 0x7fffffff) % NOTIFY_ID_SPAN)
    }

    /**
     * 保存通知记录到历史数据库
     */
    private fun saveNotifyHistory(
        notifyId: Int,
        title: String,
        content: String,
        rawData: String,
        channelId: String,
        tag: String?,
        group: String?,
        iconUrl: String?,
        sourceRule: String?,
        sourceInput: String?,
        popup: Boolean?,
        persistent: Boolean?
    ) {
        try {
            val record = NotifyRecord(
                notifyId = notifyId,
                title = title,
                content = content,
                rawData = rawData,
                outputName = name,
                channel = channelId,
                tag = tag,
                group = group,
                iconUrl = iconUrl,
                sourceRule = sourceRule,
                sourceInput = sourceInput,
                popup = popup == true,
                persistent = persistent == true,
                createdAt = System.currentTimeMillis()
            )
            historyDbHelper.insert(record)
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Failed to save notify history via $name: ${e.message}")
        }
    }

    /** 展开模板字符串，保持既有公开签名兼容。 */
    fun expandTemplate(template: String, item: QueueItem, channelId: String): String =
        NotifyOutputParser.expandTemplate(
            template = template,
            item = item,
            channelId = channelId,
            outputName = name,
            nextSeq = { sequence.incrementAndGet() },
        )

    /**
     * 显示通知，返回主通知是否发送成功。
     */
    private fun showNotification(
        channelId: String,
        tag: String,
        group: String,
        id: Int,
        title: String,
        content: String,
        iconBitmap: Bitmap?,
        popup: Boolean?,
        persistent: Boolean?
    ): Boolean {
        // 检查通知权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                LogManager.logWarn("INTERNAL", "Notification permission not granted, skipped: $name")
                return false
            }
        }

        val displayTitle = title.take(MAX_TITLE_CHARS)
        val displaySummary = content.take(MAX_CONTENT_TEXT_CHARS)
        val displayBigText = content.take(MAX_BIG_TEXT_CHARS)

        // 创建独立隔离的点击意图 - 打开通知历史页面并定位到该通知
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_NOTIFY_HISTORY
            data = Uri.parse("mfca://notify/${Uri.encode(tag)}/$id")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("notify_id", id)
            putExtra("highlight", true)
        }
        val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(context, id, intent, pendingIntentFlags)

        // 构建通知（必须与 createNotificationChannel 注册的渠道 ID 完全一致）
        val effectiveChannelId = fullChannelId(channelId, popup == true)
        val selfExtras =
            Bundle().apply {
                putBoolean(NotificationCaptureService.EXTRA_SELF_OUTPUT_NOTIFY, true)
            }
        val builder = NotificationCompat.Builder(context, effectiveChannelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(displayTitle)
            .setContentText(displaySummary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(displayBigText))
            .setPriority(if (popup == true) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(group)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addExtras(selfExtras)

        iconBitmap?.let { builder.setLargeIcon(it) }
        if (popup == true) {
            builder.setCategory(NotificationCompat.CATEGORY_MESSAGE)
        }
        if (persistent == true) {
            builder.setOngoing(true)
            builder.setPriority(NotificationCompat.PRIORITY_LOW)
        }

        val nm = NotificationManagerCompat.from(context)
        val mainSent =
            runCatching { nm.notify(tag, id, builder.build()) }
                .onFailure { e -> LogManager.logError("INTERNAL", "Main notify failed ($name): ${e.message}") }
                .isSuccess
        if (!mainSent) return false

        // 分组摘要通知使用去抖合并，避免突发场景每条双发 nm.notify() 触发 Android 5/s 限流静默丢弃
        if (!sharedThrottle.shouldEmitSummary(group)) return true

        // 分组摘要通知使用独立 tag/ID 并附带 selfExtras，失败不影响主通知结果
        val summaryId = SUMMARY_ID_BASE + ((group.hashCode() and 0x7fffffff) % SUMMARY_ID_SPAN)
        val summaryTag = "summary:$group"
        val summaryBuilder = NotificationCompat.Builder(context, effectiveChannelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(displayTitle)
            .setContentText(displaySummary)
            .setStyle(NotificationCompat.InboxStyle().setSummaryText(name))
            .setGroup(group)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addExtras(selfExtras)
        if (popup == true) {
            summaryBuilder.setPriority(NotificationCompat.PRIORITY_HIGH)
        }
        runCatching { nm.notify(summaryTag, summaryId, summaryBuilder.build()) }
            .onFailure { e -> LogManager.logWarn("INTERNAL", "Summary notify failed ($name): ${e.message}") }

        LogManager.logDebug("INTERNAL", "Notification sent via $name: $displayTitle (tag=$tag, group=$group, id=$id)")
        return true
    }
}

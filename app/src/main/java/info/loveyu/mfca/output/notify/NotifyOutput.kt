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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

        // 模板变量正则: {variable} 或 {date:format}（预编译）
        private val TEMPLATE_REGEX = Regex("\\{(\\w+(?:\\.[\\w.]+)?|date:[^}]+)\\}")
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
        try {
            val channelId = config.channel ?: "default"
            val text = item.text
            val now = System.currentTimeMillis()

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("NOTIFY", "send() - name=$name, channel=$channelId, itemId=${item.id}, dataLen=${item.data.size}")
            }

            // 解析通知选项
            val notifyOptions = parseNotifyOptions(item, channelId)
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
                return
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
                        val sent = showNotification(channelId, tag, group, id, title, content, iconBitmap, popup, persistent)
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
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Notify error: $name - ${e.message}")
            callback?.invoke(false)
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

    /**
     * 展开模板字符串
     *
     * 支持的变量:
     * - {channel} - 输出配置的 channel
     * - {name} - 输出配置的 name
     * - {seq} - 递增序列号 (0-999 循环)
     * - {timestamp} - 秒级时间戳 (10位)
     * - {unix} - 毫秒级时间戳 (13位)
     * - {date:format} - 格式化日期，如 {date:yyyyMMddHHmmss}
     * - {data} - 原始数据内容 (UTF-8 解码)
     * - {data.path} - JSON 路径提取 (当 data 为 JSON 时)
     * - {meta.key} - metadata 字段
     */
    fun expandTemplate(template: String, item: QueueItem, channelId: String): String {
        val dataStr = String(item.data, Charsets.UTF_8)
        val sdfCache = mutableMapOf<String, SimpleDateFormat>()

        return template.replace(TEMPLATE_REGEX) { match ->
            val key = match.groupValues[1]
            when {
                key == "channel" -> channelId
                key == "name" -> name
                key == "seq" -> (sequence.incrementAndGet() % 1000).toString()
                key == "timestamp" -> (System.currentTimeMillis() / 1000).toString()
                key == "unix" -> System.currentTimeMillis().toString()
                key.startsWith("date:") -> {
                    val format = key.removePrefix("date:")
                    sdfCache.getOrPut(format) { SimpleDateFormat(format, Locale.ROOT) }
                        .format(Date())
                }
                key == "data" -> dataStr
                key.startsWith("data.") -> {
                    // JSON 路径提取，如 data.field.subfield
                    val jsonPath = key.removePrefix("data.")
                    extractJsonPath(dataStr, jsonPath)
                }
                key.startsWith("meta.") -> {
                    val metaKey = key.removePrefix("meta.")
                    item.metadata[metaKey] ?: ""
                }
                else -> match.value
            }
        }
    }

    /**
     * 从 JSON 字符串中提取路径
     */
    private fun extractJsonPath(jsonStr: String, path: String): String {
        try {
            if (!jsonStr.startsWith("{")) return ""
            val json = JSONObject(jsonStr)
            val parts = path.split(".")
            var current: Any = json
            for (part in parts) {
                current = when (current) {
                    is JSONObject -> current.opt(part) ?: return ""
                    is String -> JSONObject(current).opt(part) ?: return ""
                    else -> return ""
                }
            }
            return when (current) {
                is String -> current
                is Number -> current.toString()
                is Boolean -> current.toString()
                else -> current.toString()
            }
        } catch (e: Exception) {
            return ""
        }
    }

    /**
     * 解析通知选项
     * 支持从 item.metadata、item.data JSON 或 config.options 中获取配置
     */
    private fun parseNotifyOptions(item: QueueItem, channelId: String): NotifyOptions {
        val options = NotifyOptions()

        // 先尝试从 metadata 获取 (运行时覆盖优先级最高)
        item.metadata["notify_title"]?.let { options.title = it }
        item.metadata["notify_icon"]?.let { options.icon = it }
        item.metadata["notify_fixed_icon"]?.let { options.fixedIcon = it }
        item.metadata["notify_popup"]?.let { options.popup = it.toBoolean() }
        item.metadata["notify_persistent"]?.let { options.persistent = it.toBoolean() }
        item.metadata["notify_tag"]?.let { options.tag = it }
        item.metadata["notify_group"]?.let { options.group = it }
        item.metadata["notify_id"]?.let { options.id = it }

        // 尝试解析 data 中的 JSON 对象 (次优先级)
        // 内容字段 (title/message/icon/fixedIcon) 直接从 data 读取
        // 控制字段 (tag/group/id/popup/persistent) 使用 notify 前缀避免与消息业务数据冲突
        try {
            val dataStr = item.text
            if (dataStr.startsWith("{")) {
                val json = JSONObject(dataStr)
                fun optNonNullString(key: String): String? =
                    if (!json.has(key) || json.isNull(key)) null else json.optString(key, "").takeIf { it.isNotEmpty() }
                fun optNonNullBoolean(key: String): Boolean? =
                    if (!json.has(key) || json.isNull(key)) null else when (val v = json.opt(key)) {
                        is Boolean -> v
                        is String -> v.toBooleanStrictOrNull()
                        else -> null
                    }
                if (options.title == null) options.title = optNonNullString("title")
                if (options.message == null) options.message = optNonNullString("message")
                if (options.icon == null) options.icon = optNonNullString("icon")
                if (options.fixedIcon == null) options.fixedIcon = optNonNullString("fixedIcon")
                if (options.tag == null) options.tag = optNonNullString("notifyTag")
                if (options.group == null) options.group = optNonNullString("notifyGroup")
                if (options.id == null) options.id = optNonNullString("notifyId")
                if (options.popup == null) options.popup = optNonNullBoolean("notifyPopup")
                if (options.persistent == null) options.persistent = optNonNullBoolean("notifyPersistent")
            }
        } catch (e: Exception) {
            // 不是 JSON 格式，忽略
        }

        // 应用配置中的默认值 (最低优先级)
        config.options?.let { configOptions ->
            if (options.title == null) configOptions["title"]?.toString()?.let { options.title = it }
            if (options.icon == null) configOptions["icon"]?.toString()?.let { options.icon = it }
            if (options.fixedIcon == null) configOptions["fixedIcon"]?.toString()?.let { options.fixedIcon = it }
            if (options.popup == null) configOptions["popup"]?.let { options.popup = it as? Boolean ?: it.toString().toBoolean() }
            if (options.persistent == null) configOptions["persistent"]?.let { options.persistent = it as? Boolean ?: it.toString().toBoolean() }
            if (options.tag == null) configOptions["tag"]?.toString()?.let { options.tag = it }
            if (options.group == null) configOptions["group"]?.toString()?.let { options.group = it }
            if (options.id == null) configOptions["id"]?.toString()?.let { options.id = it }
        }

        return options
    }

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

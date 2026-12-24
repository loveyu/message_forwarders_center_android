package info.loveyu.mfca.input.notification

import android.content.Context
import android.os.Build
import info.loveyu.mfca.config.models.NotificationDedupConfig
import info.loveyu.mfca.config.models.NotificationDedupStrategy
import info.loveyu.mfca.config.models.NotificationIgnoreRule
import info.loveyu.mfca.config.models.NotificationInputConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.notification.CapturedNotificationDbHelper
import info.loveyu.mfca.notification.CapturedNotificationRecord
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.util.UUID

/**
 * 系统通知输入源，桥接 [NotificationCaptureService] 与 FlowGate 规则管道。
 */
class NotificationInput(
    private val context: Context,
    private val config: NotificationInputConfig,
    preFilter: NotificationPreFilter? = null,
) : InputSource {

    private val effectivePreFilter: NotificationPreFilter? =
        preFilter ?: buildDefaultPreFilter(config)

    override val inputName: String = config.name
    override val inputType: InputType = InputType.notification

    private val lifecycleLock = Any()
    @Volatile
    private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null
    private val dbHelper by lazy { CapturedNotificationDbHelper.getInstance(context) }

    private val captureCallback: (CapturedNotificationEvent, Boolean, Int) -> Unit =
        { event, isSelf, _ -> handleCapturedEvent(event, isSelf) }

    override fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            NotificationCaptureService.addListener(captureCallback)
            if (!NotificationCaptureService.isNotificationAccessEnabled(context)) {
                LogManager.logWarn("NOTI_INPUT", "[$inputName] 系统通知监听权限未授予")
            } else {
                NotificationCaptureService.requestRebindIfNeeded(context)
                LogManager.logDebug("NOTI_INPUT", "[$inputName] NotificationInput started")
            }
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            if (!running) return
            running = false
            NotificationCaptureService.removeListener(captureCallback)
            LogManager.logDebug("NOTI_INPUT", "[$inputName] NotificationInput stopped")
        }
    }

    override fun isRunning(): Boolean = running

    override fun getError(): String? {
        return when {
            !NotificationCaptureService.isNotificationAccessEnabled(context) -> "未授予系统通知使用权"
            !NotificationCaptureService.isConnected -> "系统通知监听服务未连接（请在系统设置中重新开关通知使用权）"
            else -> null
        }
    }

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    internal fun handleCapturedEvent(event: CapturedNotificationEvent, isSelf: Boolean) {
        if (!running) return
        if (shouldDiscardBeforeHistory(config, event, isSelf)) return

        val dropReason = effectivePreFilter?.shouldDrop(event)
        val recordStatus =
            when (dropReason) {
                null -> CapturedNotificationRecord.STATUS_FORWARDED
                "ignored" -> CapturedNotificationRecord.STATUS_IGNORED
                "deduped" -> CapturedNotificationRecord.STATUS_DEDUPED
                else -> CapturedNotificationRecord.STATUS_DROPPED
            }

        try {
            dbHelper.upsert(
                CapturedNotificationRecord(
                    uniqueId = event.uniqueId,
                    notifyId = event.notifyId,
                    packageName = event.packageName,
                    appName = event.appName,
                    title = event.title,
                    content = event.content,
                    iconMd5 = event.iconMd5,
                    status = recordStatus,
                    postTime = event.postTime,
                ),
                maxRecords = config.historyLimit,
            )
        } catch (e: Exception) {
            LogManager.logWarn("NOTI_INPUT", "Save captured notification failed: ${e.message}")
        }

        if (dropReason != null) {
            LogManager.logDebug("NOTI_INPUT", "[$inputName] Dropped (${dropReason}): ${event.appName} - ${event.title}")
            return
        }

        val deviceName = config.deviceName?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "android")
        val nowSec = System.currentTimeMillis() / 1000.0
        val payload =
            JSONObject().apply {
                put("time", nowSec)
                put("sendTime", nowSec)
                put("uuid", UUID.randomUUID().toString())
                put("packageName", event.packageName)
                put("appName", event.appName)
                put("appname", event.appName)
                put("title", event.title)
                put("description", event.content)
                put("deviceName", deviceName)
                put("devicename", deviceName)
                put("uniqueId", event.uniqueId)
                put("notifyId", event.notifyId)
                put("id", event.notifyId)
                if (config.extractIcon) {
                    event.iconMd5?.let { put("iconMd5", it) }
                    event.iconBase64?.let { put("iconBase64", it) }
                }
            }

        val message =
            InputMessage(
                source = inputName,
                data = payload.toString().toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json"),
                metadata =
                    mapOf(
                        "packageName" to event.packageName,
                        "uniqueId" to event.uniqueId,
                    ),
            )
        messageListener?.invoke(message)
    }
}

/**
 * 基于 `inputs.notification[].ignoreFilter` 的内置通知忽略过滤器。
 *
 * 匹配规则：精确匹配 `appName`，随后满足以下任一条件即返回 `"ignored"`：
 * - `regex` 与 `text` 均为空（忽略该应用全部通知）
 * - 任意 `regex` 命中标题或正文（兼容 PCRE `/pattern/flags` 与普通正则）
 * - 任意 `text` 在标题或正文中忽略大小写子串命中
 */
internal class NotificationIgnorePreFilter(rules: List<NotificationIgnoreRule>) : NotificationPreFilter {

    private data class CompiledRule(
        val appName: String,
        val regexes: List<Regex>,
        val lowerTexts: List<String>,
        val matchAll: Boolean,
    )

    private val compiledRules: List<CompiledRule> =
        rules.map { rule ->
            val compiledRegexes =
                rule.regex.mapNotNull { raw ->
                    compilePattern(raw)
                }
            val lowerTexts = rule.text.filter { it.isNotEmpty() }.map { it.lowercase() }
            CompiledRule(
                appName = rule.appName,
                regexes = compiledRegexes,
                lowerTexts = lowerTexts,
                matchAll = rule.regex.isEmpty() && rule.text.isEmpty(),
            )
        }

    override fun shouldDrop(event: CapturedNotificationEvent): String? {
        for (rule in compiledRules) {
            if (rule.appName != event.appName) continue
            if (rule.matchAll) return "ignored"
            if (rule.regexes.any { it.containsMatchIn(event.title) || it.containsMatchIn(event.content) }) {
                return "ignored"
            }
            if (rule.lowerTexts.isNotEmpty()) {
                val lowerTitle = event.title.lowercase()
                val lowerContent = event.content.lowercase()
                if (rule.lowerTexts.any { lowerTitle.contains(it) || lowerContent.contains(it) }) {
                    return "ignored"
                }
            }
        }
        return null
    }

    private fun compilePattern(raw: String): Regex? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val (pattern, options) =
            if (trimmed.startsWith('/')) {
                val lastSlash = trimmed.lastIndexOf('/')
                if (lastSlash > 0) {
                    val body = trimmed.substring(1, lastSlash)
                    val flags = trimmed.substring(lastSlash + 1)
                    val opts =
                        buildSet {
                            if ('i' in flags) add(RegexOption.IGNORE_CASE)
                            if ('m' in flags) add(RegexOption.MULTILINE)
                            if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
                        }
                    body to opts
                } else {
                    trimmed to emptySet()
                }
            } else {
                trimmed to emptySet()
            }
        return try {
            Regex(pattern, options)
        } catch (e: Exception) {
            LogManager.logWarn("NOTI_INPUT", "Invalid ignoreFilter regex '$raw': ${e.message}")
            null
        }
    }
}

/**
 * 判断通知是否应在写入捕获历史与规则转发前直接丢弃（不在捕获列表显示）。
 */
internal fun shouldDiscardBeforeHistory(
    config: NotificationInputConfig,
    event: CapturedNotificationEvent,
    isSelf: Boolean,
): Boolean {
    if (isSelf && !config.includeSelf) return true
    if (event.isSelfOutputNotify && config.excludeSelfNotifyOutput) return true
    return false
}

private fun buildDefaultPreFilter(config: NotificationInputConfig): NotificationPreFilter? {
    val filters =
        buildList {
            if (config.ignoreFilter.isNotEmpty()) add(NotificationIgnorePreFilter(config.ignoreFilter))
            if (config.dedupFilter.enabled) add(NotificationDedupPreFilter(config.dedupFilter))
        }
    if (filters.isEmpty()) return null
    if (filters.size == 1) return filters[0]
    return NotificationPreFilter { event -> filters.firstNotNullOfOrNull { it.shouldDrop(event) } }
}

/**
 * 基于 `inputs.notification[].dedupFilter` 的时间窗去重过滤器。
 *
 * 按 `packageName` 跟踪最近一次放行的通知，在时间窗内符合策略即返回 `"deduped"`。
 */
internal class NotificationDedupPreFilter(
    private val config: NotificationDedupConfig,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : NotificationPreFilter {

    private data class CachedEntry(
        val title: String,
        val content: String,
        val timestampMs: Long,
    )

    private val lastByPackage = HashMap<String, CachedEntry>()

    @Synchronized
    override fun shouldDrop(event: CapturedNotificationEvent): String? {
        if (!config.enabled) return null
        val appRule = config.apps.firstOrNull { matchPackage(it.packageName, event.packageName) }
        if (config.onlyApps && appRule == null) return null

        val strategy = appRule?.strategy ?: config.strategy
        val windowMs = (appRule?.timeWindowSec ?: config.timeWindowSec).coerceAtLeast(1) * 1000L
        val now = clockMs()

        val prev = lastByPackage[event.packageName]
        if (prev != null && (now - prev.timestampMs) <= windowMs) {
            val isDup =
                when (strategy) {
                    NotificationDedupStrategy.EXACT -> prev.title == event.title && prev.content == event.content
                    NotificationDedupStrategy.TITLE_ONLY -> prev.title == event.title
                    NotificationDedupStrategy.CONTENT_ONLY -> prev.content == event.content
                }
            if (isDup) return "deduped"
        }

        lastByPackage[event.packageName] = CachedEntry(event.title, event.content, now)
        if (lastByPackage.size > 500) {
            val cutoff = now - windowMs * 2
            lastByPackage.entries.removeAll { it.value.timestampMs < cutoff }
        }
        return null
    }

    private fun matchPackage(pattern: String, packageName: String): Boolean =
        if (pattern.endsWith(".")) packageName.startsWith(pattern) else packageName == pattern
}

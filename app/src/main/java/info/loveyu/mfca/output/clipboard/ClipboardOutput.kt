package info.loveyu.mfca.output.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock

/**
 * 剪贴板输出
 *
 * 亮屏模式：实时写入剪贴板
 * 熄屏模式：缓冲消息，亮屏时刷入（延迟应用）
 */
class ClipboardOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config
    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    private val clipboardManager: ClipboardManager? =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private val historyDbHelper = ClipboardHistoryDbHelper.getInstance(context)

    // 熄屏延迟写入配置
    private val deferOnScreenOff: Boolean
    private val maxDeferredItems: Int
    private val deferTtlMs: Long

    private data class DeferredClip(
        val item: QueueItem,
        val bufferedAtMs: Long,
    )

    // 熄屏缓冲区
    private val deferredItems = mutableListOf<DeferredClip>()
    private val bufferLock = Any()

    init {
        val opts = config.options
        if (opts != null) {
            deferOnScreenOff = (opts["deferOnScreenOff"] as? Boolean)
                ?: opts["deferOnScreenOff"]?.toString()?.toBoolean()
                ?: true
            maxDeferredItems = (opts["maxDeferredItems"] as? Number)?.toInt()
                ?: opts["maxDeferredItems"]?.toString()?.toIntOrNull()
                ?: 1
            val ttlStr = opts["deferTtl"] as? String ?: "5m"
            deferTtlMs = Duration(ttlStr).millis
        } else {
            deferOnScreenOff = true
            maxDeferredItems = 1
            deferTtlMs = Duration("5m").millis
        }
    }

    companion object {
        /**
         * 屏幕状态：由 ForwardService 广播事件驱动更新，send() 热路径只读 volatile boolean。
         * 避免每次 send() 调用 PowerManager.isInteractive 的 binder IPC 开销。
         */
        @Volatile
        var isScreenOn: Boolean = true
            private set

        /** 由 ForwardService 在 SCREEN_ON/USER_PRESENT 时调用 */
        fun notifyScreenOn() {
            isScreenOn = true
        }

        /** 由 ForwardService 在 SCREEN_OFF 时调用 */
        fun notifyScreenOff() {
            isScreenOn = false
        }

        // 每个 output name 对应最后写入的内容和时间（多线程安全）
        private val lastWrite = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
        private const val DEDUP_INTERVAL_MS = 30_000L // 30秒

        // 每个 output name 最多记录3条，内容为SHA1值
        private val logHistoryLock = Any()
        private val logHistory = mutableMapOf<String, ArrayDeque<String>>()
        private const val MAX_LOG_ENTRIES = 3
        // 对齐 ClipboardCopyHelper（128KB UTF-8，UTF-16 编码约 256KB），安全低于 Android 1MB Binder 上限
        internal const val MAX_BINDER_CLIP_BYTES = 128 * 1024

        @Synchronized
        private fun sha1(text: String): String = ClipboardHistoryDbHelper.sha1(text)
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        if (!isAvailable()) {
            LogManager.logDebug("CLIPBOARD", "[$name] Skipping: network conditions not met")
            callback?.invoke(false)
            return
        }
        if (item.data.size > MAX_BINDER_CLIP_BYTES) {
            LogManager.logWarn("INTERNAL", "Clipboard write rejected ($name): payload ${item.data.size}B > ${MAX_BINDER_CLIP_BYTES}B Binder limit")
            callback?.invoke(false)
            return
        }
        var reservedEntry: Pair<String, Long>? = null
        try {
            val text = item.text
            val now = MonotonicClock.elapsedRealtimeMs()

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("CLIPBOARD", "send() - name=$name, itemId=${item.id}, dataLen=${item.data.size}")
            }

            // 原子检查并占位去重：内容相同且距离上次写入不足 30 秒则跳过（熄屏缓冲同样更新去重态）
            var duplicated = false
            val entry = text to now
            lastWrite.compute(name) { _, prev ->
                if (prev != null && prev.first == text && now - prev.second in 0 until DEDUP_INTERVAL_MS) {
                    duplicated = true
                    prev
                } else {
                    entry
                }
            }
            if (duplicated) {
                LogManager.logWarn("INTERNAL", "Clipboard skipped (duplicated): $name")
                callback?.invoke(true)
                return
            }
            reservedEntry = entry

            // 记录日志（SHA1格式，最多3条）
            val contentHash = sha1(text)
            synchronized(logHistoryLock) {
                val history = logHistory.getOrPut(name) { ArrayDeque() }
                if (history.size >= MAX_LOG_ENTRIES) {
                    history.removeFirst()
                }
                history.addLast(contentHash)
            }

            // 熄屏检测：在 bufferLock 内二次确认熄屏状态，避免与亮屏 flushDeferred() 交错导致消息永久滞留缓冲
            if (deferOnScreenOff && !isScreenOn && bufferItemIfScreenOff(item)) {
                callback?.invoke(true)
                return
            }

            // 亮屏：立即写入
            writeToClipboard(text, contentHash)
            callback?.invoke(true)
        } catch (e: Exception) {
            reservedEntry?.let { lastWrite.remove(name, it) }
            LogManager.logError("INTERNAL", "Clipboard write failed: $name - ${e.message}")
            callback?.invoke(false)
        }
    }

    /**
     * 缓冲消息，等待亮屏后刷入；若锁内发现已亮屏则返回 false 由调用方直接写入。
     */
    private fun bufferItemIfScreenOff(item: QueueItem): Boolean {
        val currentSize: Int
        val limit = maxDeferredItems.coerceAtLeast(1)
        val nowMono = MonotonicClock.elapsedRealtimeMs()
        synchronized(bufferLock) {
            if (isScreenOn) return false
            // 按实际入缓冲的单调时间淘汰过期项，避免队列重试消息因旧 enqueuedAt 或时钟跳变被误丢
            deferredItems.removeAll { nowMono - it.bufferedAtMs > deferTtlMs }

            // 容量控制：保留最新 N 条
            while (deferredItems.size >= limit) {
                deferredItems.removeAt(0)
            }

            deferredItems.add(DeferredClip(item, nowMono))
            currentSize = deferredItems.size
        }
        LogManager.logDebug("INTERNAL", "Clipboard deferred: $name (buffered=$currentSize, max=$limit)")
        return true
    }

    /**
     * 亮屏时刷入缓冲区中最新的一条消息
     */
    fun flushDeferred() {
        try {
            val itemsToFlush: List<DeferredClip>
            val nowMono = MonotonicClock.elapsedRealtimeMs()
            synchronized(bufferLock) {
                if (deferredItems.isEmpty()) return

                // 再次淘汰过期项
                deferredItems.removeAll { nowMono - it.bufferedAtMs > deferTtlMs }

                if (deferredItems.isEmpty()) return

                itemsToFlush = deferredItems.toList()
                deferredItems.clear()
            }

            // 只写入最新一条（剪贴板是单槽目标）
            val latestItem = itemsToFlush.last().item
            val text = latestItem.text
            val contentHash = sha1(text)
            writeToClipboard(text, contentHash)
            LogManager.logDebug("INTERNAL", "Clipboard flushed deferred: $name (${itemsToFlush.size} buffered, wrote latest)")
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Clipboard flushDeferred failed: $name - ${e.message}")
        }
    }

    /**
     * 写入剪贴板
     */
    private fun writeToClipboard(text: String, contentHash: String) {
        val clip = ClipData.newPlainText("FlowGate", text)
        clipboardManager?.setPrimaryClip(clip)
        lastWrite[name] = text to MonotonicClock.elapsedRealtimeMs()
        LogManager.logDebug("INTERNAL", "Written to clipboard: $name (hash=$contentHash, len=${text.length})")

        // Sync to clipboard history
        recordToHistory(text)
    }

    private fun recordToHistory(text: String) {
        try {
            val contentType = info.loveyu.mfca.clipboard.detectContentType(text)
            historyDbHelper.insertOrUpdate(text, contentType)
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Failed to record clipboard history via $name: ${e.message}")
        }
    }
}

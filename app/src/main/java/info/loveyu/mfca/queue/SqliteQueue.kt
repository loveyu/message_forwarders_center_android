package info.loveyu.mfca.queue

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.config.models.SqliteQueueConfig
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * SQLite 持久化队列实现（支持租约认领，避免进程崩溃丢失在途消息）。
 */
class SqliteQueue(
    private val context: Context,
    override val name: String,
    private val config: SqliteQueueConfig,
) : Queue {

    override val type: QueueType = QueueType.sqlite

    private val dbHelper: QueueDbHelper
    private val counter = AtomicInteger(0)
    private val isProcessing = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private var consumer: QueueConsumer? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var lastProcessTime = 0L

    companion object {
        private const val LEASE_DURATION_MS = 60_000L
        private const val MAX_QUEUE_ITEMS = 50_000
    }

    init {
        val dbPath = StoragePathResolver.resolvePath(context, config.path)
        val dbFile = File(dbPath)
        dbFile.parentFile?.mkdirs()
        dbHelper = QueueDbHelper(context.applicationContext, dbFile.absolutePath)
        // 启动时回收上次进程异常退出残留的 in-flight 租约
        recoverStaleLeases()
        initializeCounter()
    }

    private fun recoverStaleLeases() {
        runCatching {
            val db = dbHelper.writableDatabase
            val cv = ContentValues().apply { put("inflight_until", 0L) }
            db.update("queue_items", cv, "inflight_until > 0", null)
        }
    }

    private fun initializeCounter() {
        val db = dbHelper.readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM queue_items", null).use { cursor ->
            if (cursor.moveToFirst()) {
                counter.set(cursor.getInt(0))
            }
        }
    }

    override fun enqueue(item: QueueItem): Boolean {
        if (stopped.get()) return false
        if (item.isDeadLetter) {
            LogManager.logWarn("QUEUE", "Rejected dead-letter item in sqlite queue $name")
            return false
        }
        if (counter.get() >= MAX_QUEUE_ITEMS) {
            LogManager.logWarn("QUEUE", "SQLite queue $name reached max capacity ($MAX_QUEUE_ITEMS), rejecting item")
            return false
        }
        val db = dbHelper.writableDatabase
        val values =
            ContentValues().apply {
                put("data", item.data)
                put("priority", item.priority)
                put("enqueued_at", item.enqueuedAt)
                put("retry_count", item.retryCount)
                put("next_attempt_at", item.nextAttemptAt)
                put("inflight_until", 0L)
                put("metadata", serializeMetadata(item.metadata))
                put("headers", serializeHeaders(item.headers))
                put("tag", item.tag)
            }

        val id = db.insert("queue_items", null, values)
        if (id != -1L) {
            counter.incrementAndGet()
            return true
        }
        return false
    }

    override fun dequeue(): QueueItem? {
        if (stopped.get()) return null
        return dequeueReady(System.currentTimeMillis())
    }

    private fun dequeueReady(now: Long): QueueItem? {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val item =
                db.query(
                    "queue_items",
                    null,
                    "next_attempt_at <= ? AND inflight_until <= ?",
                    arrayOf(now.toString(), now.toString()),
                    null,
                    null,
                    "priority DESC, next_attempt_at ASC, enqueued_at ASC",
                    "1",
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursorToItem(cursor) else null
                } ?: run {
                    db.setTransactionSuccessful()
                    return null
                }
            val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
            db.setTransactionSuccessful()
            if (deleted > 0) {
                counter.updateAndGet { (it - 1).coerceAtLeast(0) }
                return item
            }
            return null
        } finally {
            db.endTransaction()
        }
    }

    /** 事务内原子认领一条到期且未被占用的消息，并授予租约，防止崩溃丢消息与并发重复投递。 */
    private fun claimReady(now: Long): QueueItem? {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val item =
                db.query(
                    "queue_items",
                    null,
                    "next_attempt_at <= ? AND inflight_until <= ?",
                    arrayOf(now.toString(), now.toString()),
                    null,
                    null,
                    "priority DESC, next_attempt_at ASC, enqueued_at ASC",
                    "1",
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursorToItem(cursor) else null
                } ?: run {
                    db.setTransactionSuccessful()
                    return null
                }
            val leaseUntil = now + LEASE_DURATION_MS
            val cv = ContentValues().apply { put("inflight_until", leaseUntil) }
            val updated =
                db.update(
                    "queue_items",
                    cv,
                    "id = ? AND inflight_until <= ?",
                    arrayOf(item.id.toString(), now.toString()),
                )
            db.setTransactionSuccessful()
            return if (updated > 0) item else null
        } finally {
            db.endTransaction()
        }
    }

    private fun ackItem(itemId: Long) {
        if (stopped.get()) return
        val deleted = dbHelper.writableDatabase.delete("queue_items", "id = ?", arrayOf(itemId.toString()))
        if (deleted > 0) {
            counter.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    private fun releaseLease(itemId: Long) {
        runCatching {
            if (stopped.get()) return
            val cv = ContentValues().apply { put("inflight_until", 0L) }
            dbHelper.writableDatabase.update("queue_items", cv, "id = ?", arrayOf(itemId.toString()))
        }
    }

    private fun rescheduleItem(itemId: Long, nextRetry: Int, nextAttemptAt: Long) {
        if (stopped.get()) return
        val cv =
            ContentValues().apply {
                put("retry_count", nextRetry)
                put("next_attempt_at", nextAttemptAt)
                put("inflight_until", 0L)
            }
        dbHelper.writableDatabase.update("queue_items", cv, "id = ?", arrayOf(itemId.toString()))
    }

    override fun peek(): QueueItem? {
        if (stopped.get()) return null
        val db = dbHelper.readableDatabase
        return db.query(
            "queue_items",
            null,
            null,
            null,
            null,
            null,
            "priority DESC, enqueued_at ASC",
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) cursorToItem(cursor) else null
        }
    }

    override fun size(): Int = counter.get()

    override fun isEmpty(): Boolean = counter.get() == 0

    override fun clear() {
        if (stopped.get()) return
        val db = dbHelper.writableDatabase
        db.delete("queue_items", null, null)
        counter.set(0)
    }

    override fun start() {
        lastProcessTime = System.currentTimeMillis()
        LogManager.logDebug("QUEUE", "SQLite queue $name started (tick-driven, interval=${config.retryInterval.value})")
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        scope.cancel()
        runCatching { dbHelper.close() }
        LogManager.logDebug("QUEUE", "SQLite queue $name stopped")
    }

    /**
     * 由统一 Ticker 调用。
     * 当到达 queue 的最小处理间隔时，异步执行一轮到期任务批处理。
     */
    fun onTick() {
        if (stopped.get()) return
        val now = System.currentTimeMillis()
        if (now - lastProcessTime < config.retryInterval.millis) return
        if (!isProcessing.compareAndSet(false, true)) return
        lastProcessTime = now

        scope.launch {
            try {
                processBatch(now)
                cleanupExpired()
            } finally {
                isProcessing.set(false)
            }
        }
    }

    override fun setConsumer(consumer: QueueConsumer) {
        this.consumer = consumer
    }

    override fun dequeueByTag(tags: List<String>): QueueItem? {
        if (stopped.get()) return null
        if (tags.isEmpty()) return dequeue()
        val now = System.currentTimeMillis()
        val db = dbHelper.writableDatabase
        val placeholders = tags.joinToString(",") { "?" }
        val args = (tags + listOf(now.toString(), now.toString())).toTypedArray()
        db.beginTransaction()
        try {
            val item =
                db.rawQuery(
                    "SELECT * FROM queue_items WHERE tag IN ($placeholders) AND next_attempt_at <= ? AND inflight_until <= ? " +
                        "ORDER BY priority DESC, next_attempt_at ASC, enqueued_at ASC LIMIT 1",
                    args,
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursorToItem(cursor) else null
                } ?: run {
                    db.setTransactionSuccessful()
                    return null
                }
            val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
            db.setTransactionSuccessful()
            if (deleted > 0) {
                counter.updateAndGet { (it - 1).coerceAtLeast(0) }
                return item
            }
            return null
        } finally {
            db.endTransaction()
        }
    }

    private suspend fun processBatch(now: Long) {
        val batchLimit = config.batchSize.coerceAtLeast(1)
        repeat(batchLimit) {
            if (stopped.get()) return
            val item = claimReady(now) ?: return

            try {
                val success = consumer?.invoke(item) ?: false
                if (success) {
                    ackItem(item.id)
                } else {
                    handleRetry(item, "Consumer returned false")
                }
            } catch (e: CancellationException) {
                // 停机/取消时不误递增重试次数，立即归还租约并中止本批处理
                releaseLease(item.id)
                throw e
            } catch (e: NonRetryableQueueException) {
                ackItem(item.id)
                finalizeFailedItem(item, item.retryCount + 1, e.message ?: "Non-retryable error", nonRetryable = true)
            } catch (e: Exception) {
                LogManager.logWarn("QUEUE", "Error processing item in queue $name: ${e.message}")
                handleRetry(item, e.message ?: "Unknown error")
            }
        }
    }

    private fun handleRetry(item: QueueItem, error: String = "Consumer failure") {
        val nextRetry = item.retryCount + 1
        if (nextRetry >= config.maxRetry) {
            ackItem(item.id)
            finalizeFailedItem(item, nextRetry, error, nonRetryable = false)
        } else {
            val nextAttemptAt = System.currentTimeMillis() + calculateBackoff(item.retryCount)
            rescheduleItem(item.id, nextRetry, nextAttemptAt)
        }
    }

    private fun finalizeFailedItem(
        item: QueueItem,
        attempts: Int,
        error: String,
        nonRetryable: Boolean,
    ) {
        val reasonPrefix =
            if (nonRetryable) {
                "Item failed with non-retryable error in queue $name"
            } else {
                "Item exceeded max retries in queue $name"
            }
        if (DeadLetterHandler.isEnabled()) {
            LogManager.logWarn("QUEUE", "$reasonPrefix, moving to dead letter ($error)")
            DeadLetterHandler.handle(item.copy(retryCount = attempts), name, error)
        } else {
            LogManager.logWarn("QUEUE", "$reasonPrefix, dropped (deadLetter disabled): $error")
        }
    }

    internal fun calculateBackoff(retryCount: Int): Long {
        val backoff = config.backoff ?: return config.retryInterval.millis.coerceAtLeast(100L)
        val initialMs = backoff.initial.millis.coerceAtLeast(100L)
        val maxMs = backoff.max.millis.coerceAtLeast(initialMs)

        return when (backoff.type) {
            BackoffType.exponential -> {
                // 使用 64 位安全位移与乘法防溢出，避免 retryCount >= 31 时回绕为负数
                val shift = retryCount.coerceIn(0, 30)
                val multiplier = 1L shl shift
                val delay = if (initialMs > Long.MAX_VALUE / multiplier) maxMs else initialMs * multiplier
                minOf(delay, maxMs)
            }
            BackoffType.linear -> {
                val factor = (retryCount + 1).coerceAtLeast(1).toLong()
                val delay = if (initialMs > Long.MAX_VALUE / factor) maxMs else initialMs * factor
                minOf(delay, maxMs)
            }
        }
    }

    private fun cleanupExpired() {
        if (stopped.get()) return
        val cleanup = config.cleanup ?: return
        val cutoff = System.currentTimeMillis() - cleanup.maxAge.millis

        val db = dbHelper.writableDatabase
        val deleted = db.delete("queue_items", "enqueued_at < ? AND inflight_until <= 0", arrayOf(cutoff.toString()))
        if (deleted > 0) {
            counter.updateAndGet { (it - deleted).coerceAtLeast(0) }
            LogManager.logDebug("QUEUE", "Cleaned up $deleted expired items from $name")
        }
    }

    private fun cursorToItem(cursor: android.database.Cursor): QueueItem {
        val headersIdx = cursor.getColumnIndex("headers")
        return QueueItem(
            id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
            data = cursor.getBlob(cursor.getColumnIndexOrThrow("data")),
            priority = cursor.getInt(cursor.getColumnIndexOrThrow("priority")),
            enqueuedAt = cursor.getLong(cursor.getColumnIndexOrThrow("enqueued_at")),
            retryCount = cursor.getInt(cursor.getColumnIndexOrThrow("retry_count")),
            nextAttemptAt = cursor.getLong(cursor.getColumnIndexOrThrow("next_attempt_at")),
            metadata = deserializeMetadata(cursor.getString(cursor.getColumnIndexOrThrow("metadata"))),
            headers = if (headersIdx >= 0) deserializeHeaders(cursor.getString(headersIdx)) else emptyMap(),
            tag = cursor.getString(cursor.getColumnIndexOrThrow("tag")) ?: "",
        )
    }

    private fun serializeMetadata(metadata: Map<String, String>): String {
        return metadata.entries.joinToString(";") { "${it.key}=${it.value}" }
    }

    private fun deserializeMetadata(data: String?): Map<String, String> {
        if (data.isNullOrEmpty()) return emptyMap()
        return data.split(";").mapNotNull { entry ->
            val parts = entry.split("=", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
    }

    private fun serializeHeaders(headers: Map<String, String>): String {
        return try {
            val obj = org.json.JSONObject()
            headers.forEach { (k, v) -> obj.put(k, v) }
            obj.toString()
        } catch (_: Exception) {
            ""
        }
    }

    private fun deserializeHeaders(data: String?): Map<String, String> {
        if (data.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = org.json.JSONObject(data)
            buildMap { obj.keys().forEach { key -> put(key, obj.getString(key)) } }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private inner class QueueDbHelper(
        context: Context,
        dbPath: String,
    ) : SQLiteOpenHelper(context, dbPath, null, 5) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS queue_items (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    data BLOB NOT NULL,
                    priority INTEGER DEFAULT 0,
                    enqueued_at INTEGER NOT NULL,
                    retry_count INTEGER DEFAULT 0,
                    next_attempt_at INTEGER NOT NULL,
                    inflight_until INTEGER NOT NULL DEFAULT 0,
                    metadata TEXT,
                    headers TEXT NOT NULL DEFAULT '{}',
                    tag TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_priority ON queue_items(priority)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_enqueued ON queue_items(enqueued_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_next_attempt ON queue_items(next_attempt_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_tag ON queue_items(tag)")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_queue_ready ON queue_items(next_attempt_at, inflight_until, priority DESC, enqueued_at ASC)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE queue_items ADD COLUMN next_attempt_at INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE queue_items SET next_attempt_at = enqueued_at WHERE next_attempt_at = 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_next_attempt ON queue_items(next_attempt_at)")
            }
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE queue_items ADD COLUMN tag TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_tag ON queue_items(tag)")
            }
            if (oldVersion < 4) {
                db.execSQL("ALTER TABLE queue_items ADD COLUMN headers TEXT NOT NULL DEFAULT '{}'")
            }
            if (oldVersion < 5) {
                db.execSQL("ALTER TABLE queue_items ADD COLUMN inflight_until INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS idx_queue_ready ON queue_items(next_attempt_at, inflight_until, priority DESC, enqueued_at ASC)",
                )
            }
        }
    }
}

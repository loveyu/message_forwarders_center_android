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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SQLite 持久化队列实现
 */
class SqliteQueue(
    private val context: Context,
    override val name: String,
    private val config: SqliteQueueConfig
) : Queue {

    override val type: QueueType = QueueType.sqlite

    private val dbHelper: QueueDbHelper
    private val counter = AtomicInteger(0)
    private val isProcessing = AtomicBoolean(false)
    private var consumer: QueueConsumer? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var lastProcessTime = 0L

    init {
        val dbPath = StoragePathResolver.resolvePath(context, config.path)
        val dbFile = File(dbPath)
        dbFile.parentFile?.mkdirs()
        dbHelper = QueueDbHelper(context, dbFile.absolutePath)
        initializeCounter()
    }

    private fun initializeCounter() {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM queue_items", null)
        if (cursor.moveToFirst()) {
            counter.set(cursor.getInt(0))
        }
        cursor.close()
    }

    override fun enqueue(item: QueueItem): Boolean {
        if (item.isDeadLetter) {
            LogManager.logWarn("QUEUE", "Rejected dead-letter item in sqlite queue $name")
            return false
        }
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("data", item.data)
            put("priority", item.priority)
            put("enqueued_at", item.enqueuedAt)
            put("retry_count", item.retryCount)
            put("next_attempt_at", item.nextAttemptAt)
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
        return dequeueReady(System.currentTimeMillis())
    }

    private fun dequeueReady(now: Long): QueueItem? {
        val db = dbHelper.writableDatabase

        val cursor = db.query(
            "queue_items",
            null,
            "next_attempt_at <= ?",
            arrayOf(now.toString()),
            null,
            null,
            "priority DESC, next_attempt_at ASC, enqueued_at ASC",
            "1"
        )

        var item: QueueItem? = null
        if (cursor.moveToFirst()) {
            item = cursorToItem(cursor)
            val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
            if (deleted > 0) {
                counter.decrementAndGet()
            }
        }
        cursor.close()

        return item
    }

    override fun peek(): QueueItem? {
        val db = dbHelper.readableDatabase
        val cursor = db.query(
            "queue_items",
            null,
            null,
            null,
            null,
            null,
            "priority DESC, enqueued_at ASC",
            "1"
        )

        var item: QueueItem? = null
        if (cursor.moveToFirst()) {
            item = cursorToItem(cursor)
        }
        cursor.close()

        return item
    }

    override fun size(): Int = counter.get()

    override fun isEmpty(): Boolean = counter.get() == 0

    override fun clear() {
        val db = dbHelper.writableDatabase
        db.delete("queue_items", null, null)
        counter.set(0)
    }

    override fun start() {
        lastProcessTime = System.currentTimeMillis()
        LogManager.logDebug("QUEUE", "SQLite queue $name started (tick-driven, interval=${config.retryInterval.value})")
    }

    override fun stop() {
        scope.cancel()
        LogManager.logDebug("QUEUE", "SQLite queue $name stopped")
    }

    /**
     * 由统一 Ticker 调用。
     * 当到达 queue 的最小处理间隔时，异步执行一轮到期任务批处理。
     */
    fun onTick() {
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
        if (tags.isEmpty()) return dequeue()
        val now = System.currentTimeMillis()
        val db = dbHelper.writableDatabase
        val placeholders = tags.joinToString(",") { "?" }
        val args = (tags + listOf(now.toString())).toTypedArray()
        val cursor = db.rawQuery(
            "SELECT * FROM queue_items WHERE tag IN ($placeholders) AND next_attempt_at <= ? " +
                "ORDER BY priority DESC, next_attempt_at ASC, enqueued_at ASC LIMIT 1",
            args
        )
        var item: QueueItem? = null
        if (cursor.moveToFirst()) {
            item = cursorToItem(cursor)
            val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
            if (deleted > 0) counter.decrementAndGet()
        }
        cursor.close()
        return item
    }

    private suspend fun processBatch(now: Long) {
        repeat(config.batchSize) {
            val item = dequeueReady(now) ?: return@repeat

            try {
                val success = consumer?.invoke(item) ?: false
                if (!success) {
                    handleRetry(item, "Consumer returned false")
                }
            } catch (e: NonRetryableQueueException) {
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
            finalizeFailedItem(item, nextRetry, error, nonRetryable = false)
        } else {
            val nextAttemptAt = System.currentTimeMillis() + calculateBackoff(item.retryCount)
            enqueue(
                item.copy(
                    retryCount = nextRetry,
                    nextAttemptAt = nextAttemptAt
                )
            )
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

    private fun calculateBackoff(retryCount: Int): Long {
        val backoff = config.backoff ?: return config.retryInterval.millis

        return when (backoff.type) {
            BackoffType.exponential -> {
                val delay = backoff.initial.millis * (1 shl retryCount)
                minOf(delay, backoff.max.millis)
            }
            BackoffType.linear -> {
                val delay = backoff.initial.millis * retryCount
                minOf(delay, backoff.max.millis)
            }
        }
    }

    private fun cleanupExpired() {
        val cleanup = config.cleanup ?: return
        val cutoff = System.currentTimeMillis() - cleanup.maxAge.millis

        val db = dbHelper.writableDatabase
        val deleted = db.delete("queue_items", "enqueued_at < ?", arrayOf(cutoff.toString()))
        if (deleted > 0) {
            counter.addAndGet(-deleted)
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
            tag = cursor.getString(cursor.getColumnIndexOrThrow("tag")) ?: ""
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
        dbPath: String
    ) : SQLiteOpenHelper(context, dbPath, null, 4) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS queue_items (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    data BLOB NOT NULL,
                    priority INTEGER DEFAULT 0,
                    enqueued_at INTEGER NOT NULL,
                    retry_count INTEGER DEFAULT 0,
                    next_attempt_at INTEGER NOT NULL,
                    metadata TEXT,
                    headers TEXT NOT NULL DEFAULT '{}',
                    tag TEXT NOT NULL DEFAULT ''
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_priority ON queue_items(priority)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_enqueued ON queue_items(enqueued_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_next_attempt ON queue_items(next_attempt_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_queue_tag ON queue_items(tag)")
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
        }
    }
}

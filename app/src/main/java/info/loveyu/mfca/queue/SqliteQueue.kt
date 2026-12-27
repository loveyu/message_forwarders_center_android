package info.loveyu.mfca.queue

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import info.loveyu.mfca.config.models.SqliteQueueConfig
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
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

    private val dbHelper: SqliteQueueDbHelper
    private val counter = AtomicInteger(0)
    private val isProcessing = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val dbClosed = AtomicBoolean(false)
    private val dbLifecycleLock = Any()
    @Volatile private var consumer: QueueConsumer? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var lastProcessTime = 0L

    companion object {
        // 须大于 OutputManager 队列消费者 90s 超时，防止慢消费期间租约提前过期被重复认领
        private const val LEASE_DURATION_MS = 120_000L
        private const val MAX_QUEUE_ITEMS = 50_000
        // 低于 Android 2MB CursorWindow 硬上限，防止大 BLOB 毒丸卡死队头查询
        private const val MAX_ITEM_DATA_BYTES = 1_500_000
    }

    init {
        val dbPath = StoragePathResolver.resolvePath(context, config.path)
        val dbFile = File(dbPath)
        dbFile.parentFile?.mkdirs()
        dbHelper = SqliteQueueDbHelper(context.applicationContext, dbFile.absolutePath)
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
        val serializedMetadata = SqliteQueueCodec.serializeMetadata(item.metadata)
        val serializedHeaders = SqliteQueueCodec.serializeHeaders(item.headers)
        val totalBytes =
            SqliteQueueCodec.computeSerializedItemBytes(
                item.data,
                serializedMetadata,
                serializedHeaders,
                item.tag,
            )
        if (totalBytes > MAX_ITEM_DATA_BYTES) {
            LogManager.logWarn("QUEUE", "SQLite queue $name rejected oversized item (${totalBytes}B > ${MAX_ITEM_DATA_BYTES}B)")
            return false
        }
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return false
            val db = dbHelper.writableDatabase
            val values =
                ContentValues().apply {
                    put("data", item.data)
                    put("priority", item.priority)
                    put("enqueued_at", item.enqueuedAt)
                    put("retry_count", item.retryCount)
                    put("next_attempt_at", item.nextAttemptAt)
                    put("inflight_until", 0L)
                    put("metadata", serializedMetadata)
                    put("headers", serializedHeaders)
                    put("tag", item.tag)
                }
            val id = db.insert("queue_items", null, values)
            if (id != -1L) {
                counter.incrementAndGet()
                return true
            }
            return false
        }
    }

    override fun dequeue(): QueueItem? {
        if (stopped.get()) return null
        return dequeueReady(System.currentTimeMillis())
    }

    private fun dequeueReady(now: Long): QueueItem? = synchronized(dbLifecycleLock) {
        if (stopped.get() || dbClosed.get()) return null
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val item =
                try {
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
                    }
                } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                    evictOversizedHeadItem(db, now)
                    db.setTransactionSuccessful()
                    return null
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

    /** 事务内原子认领一条到期且未被占用的消息，并授予租约；遇超限 BLOB 毒丸自动摘除防队列卡死。 */
    private fun claimReady(): QueueItem? {
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return null
            val now = System.currentTimeMillis()
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                val item =
                    try {
                        db.query(
                            "queue_items",
                            null,
                            "next_attempt_at <= ? AND inflight_until <= ?",
                            arrayOf(now.toString(), now.toString()),
                            null,
                            null,
                            "priority DESC, next_attempt_at ASC, enqueued_at ASC",
                            "1",
                        ).use { cursor -> if (cursor.moveToFirst()) cursorToItem(cursor) else null }
                    } catch (e: android.database.sqlite.SQLiteBlobTooBigException) {
                        evictOversizedHeadItem(db, now)
                        db.setTransactionSuccessful()
                        return null
                    } ?: run {
                        db.setTransactionSuccessful()
                        return null
                    }
                val cv = ContentValues().apply { put("inflight_until", now + LEASE_DURATION_MS) }
                val updated = db.update("queue_items", cv, "id = ? AND inflight_until <= ?", arrayOf(item.id.toString(), now.toString()))
                db.setTransactionSuccessful()
                return if (updated > 0) item else null
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun evictOversizedHeadItem(db: SQLiteDatabase, now: Long) {
        evictOversizedItem(
            db = db,
            selection = "next_attempt_at <= ? AND inflight_until <= ?",
            selectionArgs = arrayOf(now.toString(), now.toString()),
            orderBy = "priority DESC, next_attempt_at ASC, enqueued_at ASC",
        )
    }

    private fun evictOversizedItem(
        db: SQLiteDatabase,
        selection: String?,
        selectionArgs: Array<String>?,
        orderBy: String,
    ) {
        val badId =
            db.query(
                "queue_items",
                arrayOf("id"),
                selection,
                selectionArgs,
                null,
                null,
                orderBy,
                "1",
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
        if (badId != null) {
            val deleted = db.delete("queue_items", "id = ?", arrayOf(badId.toString()))
            if (deleted > 0) counter.updateAndGet { (it - 1).coerceAtLeast(0) }
            LogManager.logError("QUEUE", "SQLite queue $name evicted oversized poison item id=$badId (>2MB CursorWindow)")
        }
    }

    private fun ackItem(itemId: Long) {
        synchronized(dbLifecycleLock) {
            if (dbClosed.get()) return
            val deleted = dbHelper.writableDatabase.delete("queue_items", "id = ?", arrayOf(itemId.toString()))
            if (deleted > 0) counter.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    private fun releaseLease(itemId: Long) {
        runCatching {
            synchronized(dbLifecycleLock) {
                if (dbClosed.get()) return
                val cv = ContentValues().apply { put("inflight_until", 0L) }
                dbHelper.writableDatabase.update("queue_items", cv, "id = ?", arrayOf(itemId.toString()))
            }
        }
    }

    private fun rescheduleItem(itemId: Long, nextRetry: Int, nextAttemptAt: Long) {
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return
            val cv =
                ContentValues().apply {
                    put("retry_count", nextRetry)
                    put("next_attempt_at", nextAttemptAt)
                    put("inflight_until", 0L)
                }
            dbHelper.writableDatabase.update("queue_items", cv, "id = ?", arrayOf(itemId.toString()))
        }
    }

    override fun peek(): QueueItem? = synchronized(dbLifecycleLock) {
        if (stopped.get() || dbClosed.get()) return null
        val db = dbHelper.readableDatabase
        try {
            db.query(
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
        } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
            evictOversizedItem(
                db = dbHelper.writableDatabase,
                selection = null,
                selectionArgs = null,
                orderBy = "priority DESC, enqueued_at ASC",
            )
            null
        }
    }

    override fun size(): Int = counter.get()

    override fun isEmpty(): Boolean = counter.get() == 0

    override fun clear() {
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return
            val db = dbHelper.writableDatabase
            db.delete("queue_items", null, null)
            counter.set(0)
        }
    }

    override fun start() {
        // 置 0 使重启后首轮 tick 可立即消费已到期的历史积压消息，不再空等一整轮 retryInterval
        lastProcessTime = 0L
        LogManager.logDebug("QUEUE", "SQLite queue $name started (tick-driven, interval=${config.retryInterval.value})")
    }

    override fun stop() {
        val shouldCloseNow: Boolean
        synchronized(dbLifecycleLock) {
            if (!stopped.compareAndSet(false, true)) return
            scope.cancel()
            shouldCloseNow = !isProcessing.get()
        }
        if (shouldCloseNow) {
            closeDbSafely()
        }
        LogManager.logDebug("QUEUE", "SQLite queue $name stopped")
    }

    private fun closeDbSafely() {
        synchronized(dbLifecycleLock) {
            if (dbClosed.compareAndSet(false, true)) {
                runCatching { dbHelper.close() }
            }
        }
    }

    fun onTick() {
        val job: kotlinx.coroutines.Job?
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return
            val now = MonotonicClock.elapsedRealtimeMs()
            val elapsed = now - lastProcessTime
            if (lastProcessTime > 0L && elapsed in 0 until config.retryInterval.millis) return
            if (!isProcessing.compareAndSet(false, true)) return
            lastProcessTime = now
            job =
                scope.launch {
                    try {
                        processBatch()
                        if (!stopped.get()) cleanupExpired()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogManager.logWarn("QUEUE", "Tick processing failed for $name: ${e::class.java.simpleName}: ${e.message}")
                    }
                }
        }
        // 使用 invokeOnCompletion 兜底，即使 scope 已取消导致协程体未运行也能释放 isProcessing 并关闭 DB
        job?.invokeOnCompletion {
            isProcessing.set(false)
            if (stopped.get()) closeDbSafely()
        }
    }

    override fun setConsumer(consumer: QueueConsumer) {
        this.consumer = consumer
    }

    override fun dequeueByTag(tags: List<String>): QueueItem? {
        if (tags.isEmpty()) return dequeue()
        return synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return null
            val now = System.currentTimeMillis()
            val db = dbHelper.writableDatabase
            val placeholders = tags.joinToString(",") { "?" }
            val args = (tags + listOf(now.toString(), now.toString())).toTypedArray()
            db.beginTransaction()
            try {
                val item =
                    try {
                        db.rawQuery(
                            "SELECT * FROM queue_items WHERE tag IN ($placeholders) AND next_attempt_at <= ? AND inflight_until <= ? " +
                                "ORDER BY priority DESC, next_attempt_at ASC, enqueued_at ASC LIMIT 1",
                            args,
                        ).use { cursor ->
                            if (cursor.moveToFirst()) cursorToItem(cursor) else null
                        }
                    } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                        evictOversizedItem(
                            db = db,
                            selection = "tag IN ($placeholders) AND next_attempt_at <= ? AND inflight_until <= ?",
                            selectionArgs = args,
                            orderBy = "priority DESC, next_attempt_at ASC, enqueued_at ASC",
                        )
                        db.setTransactionSuccessful()
                        return null
                    } ?: run {
                        db.setTransactionSuccessful()
                        return null
                    }
                val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
                db.setTransactionSuccessful()
                if (deleted > 0) {
                    counter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    item
                } else {
                    null
                }
            } finally {
                db.endTransaction()
            }
        }
    }

    private suspend fun processBatch() {
        val batchLimit = config.batchSize.coerceAtLeast(1)
        repeat(batchLimit) {
            if (stopped.get()) return
            val item = claimReady() ?: return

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

    internal fun calculateBackoff(retryCount: Int): Long =
        SqliteQueueCodec.calculateBackoffMs(config.backoff, config.retryInterval.millis, retryCount)

    private fun cleanupExpired() {
        val cleanup = config.cleanup ?: return
        synchronized(dbLifecycleLock) {
            if (stopped.get() || dbClosed.get()) return
            val cutoff = System.currentTimeMillis() - cleanup.maxAge.millis
            val db = dbHelper.writableDatabase
            val deleted = db.delete("queue_items", "enqueued_at < ? AND inflight_until <= 0", arrayOf(cutoff.toString()))
            if (deleted > 0) {
                counter.updateAndGet { (it - deleted).coerceAtLeast(0) }
                LogManager.logDebug("QUEUE", "Cleaned up $deleted expired items from $name")
            }
        }
    }

    private fun cursorToItem(cursor: android.database.Cursor): QueueItem = SqliteQueueCodec.cursorToItem(cursor)
}

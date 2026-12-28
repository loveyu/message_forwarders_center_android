package info.loveyu.mfca.queue

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import info.loveyu.mfca.config.models.BackoffConfig
import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

/** [SqliteQueue] 的 SQLite 表结构管理与行编解码辅助。 */
internal class SqliteQueueDbHelper(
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

internal object SqliteQueueCodec {
    fun cursorToItem(cursor: Cursor): QueueItem {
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

    fun serializeMetadata(metadata: Map<String, String>): String = serializeJsonMap(metadata)

    /** 兼容 JSON 格式与旧版 `k=v;k2=v2` 格式。 */
    fun deserializeMetadata(data: String?): Map<String, String> {
        if (data.isNullOrEmpty()) return emptyMap()
        if (data.startsWith("{")) {
            return deserializeJsonMap(data)
        }
        return data.split(";").mapNotNull { entry ->
            val parts = entry.split("=", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
    }

    fun serializeHeaders(headers: Map<String, String>): String = serializeJsonMap(headers)

    fun deserializeHeaders(data: String?): Map<String, String> = deserializeJsonMap(data)

    private fun serializeJsonMap(map: Map<String, String>): String {
        if (map.isEmpty()) return "{}"
        return try {
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, v) }
            obj.toString()
        } catch (_: Exception) {
            "{}"
        }
    }

    private fun deserializeJsonMap(data: String?): Map<String, String> {
        if (data.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(data)
            buildMap { obj.keys().forEach { key -> put(key, obj.getString(key)) } }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** 计算单条记录序列化后的总字节数，用于校验 Android 2MB CursorWindow 安全上限。 */
    fun computeSerializedItemBytes(
        data: ByteArray,
        serializedMetadata: String,
        serializedHeaders: String,
        tag: String,
    ): Long =
        data.size.toLong() +
            serializedMetadata.toByteArray(Charsets.UTF_8).size +
            serializedHeaders.toByteArray(Charsets.UTF_8).size +
            tag.toByteArray(Charsets.UTF_8).size

    /** 清理查询命中 Android 2MB CursorWindow 崩溃的队头毒丸记录并返回是否成功删除。 */
    fun evictOversizedItem(
        db: SQLiteDatabase,
        queueName: String,
        selection: String?,
        selectionArgs: Array<String>?,
        orderBy: String,
    ): Boolean {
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
        if (badId == null) return false
        val deleted = db.delete("queue_items", "id = ?", arrayOf(badId.toString()))
        if (deleted > 0) {
            LogManager.logError("QUEUE", "SQLite queue $queueName evicted oversized poison item id=$badId (>2MB CursorWindow)")
        }
        return deleted > 0
    }

    /** 事务内按条件弹出一条就绪记录（用于 dequeue / dequeueByTag），遇大 BLOB 毒丸自动摘除。 */
    fun popReadyItem(
        db: SQLiteDatabase,
        queueName: String,
        selection: String,
        selectionArgs: Array<String>,
        orderBy: String,
        onRemoved: () -> Unit,
    ): QueueItem? {
        db.beginTransaction()
        try {
            val item =
                try {
                    db.query("queue_items", null, selection, selectionArgs, null, null, orderBy, "1").use { c ->
                        if (c.moveToFirst()) cursorToItem(c) else null
                    }
                } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                    if (evictOversizedItem(db, queueName, selection, selectionArgs, orderBy)) {
                        onRemoved()
                    }
                    db.setTransactionSuccessful()
                    return null
                } ?: run {
                    db.setTransactionSuccessful()
                    return null
                }
            val deleted = db.delete("queue_items", "id = ?", arrayOf(item.id.toString()))
            db.setTransactionSuccessful()
            if (deleted > 0) {
                onRemoved()
                return item
            }
            return null
        } finally {
            db.endTransaction()
        }
    }

    /** 计算 SQLite 队列退避延迟（防 64 位乘法溢出）。 */
    fun calculateBackoffMs(backoff: BackoffConfig?, fallbackIntervalMs: Long, retryCount: Int): Long {
        if (backoff == null) return fallbackIntervalMs.coerceAtLeast(100L)
        val initialMs = backoff.initial.millis.coerceAtLeast(100L)
        val maxMs = backoff.max.millis.coerceAtLeast(initialMs)
        return when (backoff.type) {
            BackoffType.exponential -> {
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
}

package info.loveyu.mfca.queue

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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
}

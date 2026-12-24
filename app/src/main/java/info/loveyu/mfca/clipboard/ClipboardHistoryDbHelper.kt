package info.loveyu.mfca.clipboard

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ClipboardHistoryDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext

    companion object {
        const val DATABASE_NAME = "clipboard_history.db"
        const val DATABASE_VERSION = 1
        const val TABLE_NAME = "clipboard_records"

        @Volatile
        private var instance: ClipboardHistoryDbHelper? = null

        fun getInstance(context: Context): ClipboardHistoryDbHelper {
            return instance ?: synchronized(this) {
                instance ?: ClipboardHistoryDbHelper(context.applicationContext).also { instance = it }
            }
        }

        private val _changeVersion = MutableStateFlow(0)
        val changeVersion: StateFlow<Int> = _changeVersion

        const val COL_ID = "id"
        const val COL_CONTENT_HASH = "contentHash"
        const val COL_CONTENT = "content"
        const val COL_CONTENT_TYPE = "contentType"
        const val COL_PINNED = "pinned"
        const val COL_PINNED_AT = "pinnedAt"
        const val COL_NOTIFICATION_PINNED = "notificationPinned"
        const val COL_NOTIFICATION_ID = "notificationId"
        const val COL_CREATED_AT = "createdAt"
        const val COL_UPDATED_AT = "updatedAt"

        const val DEFAULT_MAX_RECORDS = 1000
        private const val CLEANUP_INTERVAL = 20
        private const val MAX_CONTENT_CHARS = 512 * 1024
        private const val PREVIEW_CONTENT_CHARS = 2000
        private const val MAX_LAST_PASSED_ENTRIES = 1000
        private const val LAST_PASSED_TTL_MS = 60 * 60 * 1000L

        /**
         * 记录 clipboardUpdateBefore 过滤函数最近一次通过的时间戳
         * Key: contentHash, Value: 通过时的 System.currentTimeMillis()
         */
        private val lastPassedTime = ConcurrentHashMap<String, Long>()

        /**
         * 获取距上次更新（通过过滤）的秒数
         * 用于 clipboardUpdateBefore 模板函数
         *
         * @return 距上次通过的秒数，不存在则返回 -1
         */
        fun getSecondsSinceLastUpdate(context: Context, text: String): Long {
            if (text.isEmpty()) return -1L
            val hash = sha1(text)
            val now = System.currentTimeMillis()

            // 优先检查内存缓存
            val lastPassed = lastPassedTime[hash]
            if (lastPassed != null) {
                return (now - lastPassed) / 1000L
            }

            // 回退到数据库查询（应用重启后缓存丢失的场景）
            val helper = getInstance(context)
            return try {
                val db = helper.readableDatabase
                db.query(
                    TABLE_NAME,
                    arrayOf(COL_UPDATED_AT),
                    "$COL_CONTENT_HASH = ?",
                    arrayOf(hash),
                    null, null, null, "1"
                ).use { cursor ->
                    if (!cursor.moveToFirst()) {
                        -1L // 不在历史中
                    } else {
                        val updatedAt = cursor.getLong(0)
                        (now - updatedAt) / 1000L
                    }
                }
            } catch (_: Exception) {
                -1L
            }
        }

        /**
         * 更新 lastPassedTime 缓存，记录当前时间为通过时间（带容量/TTL 淘汰防内存泄漏）
         */
        fun updateLastPassedTime(text: String) {
            if (text.isEmpty()) return
            val now = System.currentTimeMillis()
            lastPassedTime[sha1(text)] = now
            if (lastPassedTime.size > MAX_LAST_PASSED_ENTRIES) {
                val cutoff = now - LAST_PASSED_TTL_MS
                lastPassedTime.entries.removeIf { it.value < cutoff }
                if (lastPassedTime.size > MAX_LAST_PASSED_ENTRIES) {
                    val toRemove =
                        lastPassedTime.entries
                            .sortedBy { it.value }
                            .take(lastPassedTime.size - MAX_LAST_PASSED_ENTRIES / 2)
                    toRemove.forEach { lastPassedTime.remove(it.key, it.value) }
                }
            }
        }

        fun sha1(text: String): String {
            val hashBytes = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
            return hashBytes.joinToString("") { "%02x".format(it) }
        }
    }

    private val insertCounter = AtomicInteger(0)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_CONTENT_HASH TEXT NOT NULL,
                $COL_CONTENT TEXT NOT NULL,
                $COL_CONTENT_TYPE TEXT NOT NULL DEFAULT 'text',
                $COL_PINNED INTEGER DEFAULT 0,
                $COL_PINNED_AT INTEGER,
                $COL_NOTIFICATION_PINNED INTEGER DEFAULT 0,
                $COL_NOTIFICATION_ID INTEGER,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_clipboard_hash ON $TABLE_NAME($COL_CONTENT_HASH)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_clipboard_updated_at ON $TABLE_NAME($COL_UPDATED_AT DESC)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_clipboard_pinned ON $TABLE_NAME($COL_PINNED DESC, $COL_PINNED_AT DESC)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
        onCreate(db)
    }

    fun insertOrUpdate(content: String, contentType: String? = null): Long {
        if (content.isEmpty()) return -1L
        val safeContent =
            if (content.length > MAX_CONTENT_CHARS) {
                content.take(MAX_CONTENT_CHARS) + "\n...(truncated)"
            } else {
                content
            }
        val db = writableDatabase
        val hash = sha1(safeContent)
        val now = System.currentTimeMillis()
        val detectedType = contentType ?: detectContentType(safeContent)

        var resultId = -1L
        var insertedNew = false
        db.beginTransaction()
        try {
            val existingId =
                db.query(
                        TABLE_NAME,
                        arrayOf(COL_ID),
                        "$COL_CONTENT_HASH = ?",
                        arrayOf(hash),
                        null,
                        null,
                        null,
                        "1",
                    )
                    .use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

            if (existingId != null) {
                val values = ContentValues().apply { put(COL_UPDATED_AT, now) }
                val rows = db.update(TABLE_NAME, values, "$COL_CONTENT_HASH = ?", arrayOf(hash))
                resultId = if (rows > 0) existingId else -1L
            } else {
                val values =
                    ContentValues().apply {
                        put(COL_CONTENT_HASH, hash)
                        put(COL_CONTENT, safeContent)
                        put(COL_CONTENT_TYPE, detectedType)
                        put(COL_PINNED, 0)
                        put(COL_NOTIFICATION_PINNED, 0)
                        put(COL_CREATED_AT, now)
                        put(COL_UPDATED_AT, now)
                    }
                resultId = db.insert(TABLE_NAME, null, values)
                insertedNew = resultId > 0
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        if (resultId > 0) {
            _changeVersion.update { it + 1 }
            if (insertedNew && insertCounter.incrementAndGet() % CLEANUP_INTERVAL == 0) {
                cleanupOldRecords()
            }
        }
        return resultId
    }

    fun query(
        keyword: String? = null,
        limit: Int = 200,
        offset: Int = 0,
        previewOnly: Boolean = false,
    ): List<ClipboardRecord> {
        val db = readableDatabase
        val selection = if (!keyword.isNullOrBlank()) "$COL_CONTENT LIKE ?" else null
        val selectionArgs = if (!keyword.isNullOrBlank()) arrayOf("%$keyword%") else null
        val orderBy = "$COL_PINNED DESC, $COL_PINNED_AT DESC, $COL_UPDATED_AT DESC"
        val columns =
            if (previewOnly) {
                arrayOf(
                    COL_ID,
                    COL_CONTENT_HASH,
                    "substr($COL_CONTENT, 1, $PREVIEW_CONTENT_CHARS) AS $COL_CONTENT",
                    COL_CONTENT_TYPE,
                    COL_PINNED,
                    COL_PINNED_AT,
                    COL_NOTIFICATION_PINNED,
                    COL_NOTIFICATION_ID,
                    COL_CREATED_AT,
                    COL_UPDATED_AT,
                )
            } else {
                null
            }

        val cursor = db.query(
            TABLE_NAME,
            columns,
            selection,
            selectionArgs,
            null, null,
            orderBy,
            "$limit OFFSET $offset"
        )
        return cursorToList(cursor)
    }

    fun queryById(id: Long): ClipboardRecord? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME, null,
            "$COL_ID = ?", arrayOf(id.toString()),
            null, null, null
        )
        val records = cursorToList(cursor)
        return records.firstOrNull()
    }

    fun count(keyword: String? = null): Int {
        val db = readableDatabase
        val selection = if (!keyword.isNullOrBlank()) "$COL_CONTENT LIKE ?" else null
        val selectionArgs = if (!keyword.isNullOrBlank()) arrayOf("%$keyword%") else null

        return db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_NAME${if (selection != null) " WHERE $selection" else ""}",
            selectionArgs
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun unpinNotificationsMatching(selection: String?, selectionArgs: Array<String>?) {
        val where =
            if (selection.isNullOrEmpty()) {
                "$COL_NOTIFICATION_PINNED = 1 AND $COL_NOTIFICATION_ID IS NOT NULL"
            } else {
                "($selection) AND $COL_NOTIFICATION_PINNED = 1 AND $COL_NOTIFICATION_ID IS NOT NULL"
            }
        val ids = mutableListOf<Int>()
        readableDatabase
            .query(TABLE_NAME, arrayOf(COL_NOTIFICATION_ID), where, selectionArgs, null, null, null)
            .use { cursor ->
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) ids.add(cursor.getInt(0))
                }
            }
        ids.forEach { ClipboardNotificationHelper.unpinNotification(appContext, it) }
    }

    fun updatePinned(id: Long, pinned: Boolean): Boolean {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(COL_PINNED, if (pinned) 1 else 0)
            put(COL_PINNED_AT, if (pinned) now else null as Long?)
            put(COL_UPDATED_AT, now)
        }
        val rows = db.update(TABLE_NAME, values, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    fun updateNotificationPinned(
        id: Long,
        notificationPinned: Boolean,
        notificationId: Int?
    ): Boolean {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(COL_NOTIFICATION_PINNED, if (notificationPinned) 1 else 0)
            put(COL_NOTIFICATION_ID, notificationId)
            put(COL_UPDATED_AT, now)
        }
        val rows = db.update(TABLE_NAME, values, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    fun deleteById(id: Long): Boolean {
        unpinNotificationsMatching("$COL_ID = ?", arrayOf(id.toString()))
        val db = writableDatabase
        val rows = db.delete(TABLE_NAME, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    fun deleteAll(): Int {
        unpinNotificationsMatching(null, null)
        val db = writableDatabase
        val deleted = db.delete(TABLE_NAME, null, null)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteOlderThan(cutoffMs: Long): Int {
        val where = "$COL_UPDATED_AT < ? AND $COL_PINNED = 0"
        val args = arrayOf(cutoffMs.toString())
        unpinNotificationsMatching(where, args)
        val db = writableDatabase
        val deleted = db.delete(TABLE_NAME, where, args)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteAllUnpinned(): Int {
        unpinNotificationsMatching("$COL_PINNED = 0", null)
        val db = writableDatabase
        val deleted = db.delete(TABLE_NAME, "$COL_PINNED = 0", null)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteByPattern(patterns: List<Regex>): Int {
        if (patterns.isEmpty()) return 0
        val db = readableDatabase
        val idsToDelete = mutableListOf<Long>()
        val notifIdsToUnpin = mutableListOf<Int>()
        var lastId = 0L
        val pageSize = 200
        while (true) {
            var countInPage = 0
            db.query(
                    TABLE_NAME,
                    arrayOf(COL_ID, "substr($COL_CONTENT, 1, 8192)", COL_NOTIFICATION_PINNED, COL_NOTIFICATION_ID),
                    "$COL_PINNED = 0 AND $COL_ID > ?",
                    arrayOf(lastId.toString()),
                    null,
                    null,
                    "$COL_ID ASC",
                    pageSize.toString(),
                )
                .use { cursor ->
                    while (cursor.moveToNext()) {
                        countInPage++
                        val id = cursor.getLong(0)
                        lastId = id
                        val content = cursor.getString(1)
                        if (patterns.any { it.containsMatchIn(content) }) {
                            idsToDelete.add(id)
                            if (cursor.getInt(2) == 1 && !cursor.isNull(3)) {
                                notifIdsToUnpin.add(cursor.getInt(3))
                            }
                        }
                    }
                }
            if (countInPage < pageSize) break
        }
        if (idsToDelete.isEmpty()) return 0
        notifIdsToUnpin.forEach { ClipboardNotificationHelper.unpinNotification(appContext, it) }
        val dbw = writableDatabase
        var totalDeleted = 0
        idsToDelete.chunked(500).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            totalDeleted += dbw.delete(
                TABLE_NAME,
                "$COL_ID IN ($placeholders)",
                chunk.map { it.toString() }.toTypedArray()
            )
        }
        if (totalDeleted > 0) _changeVersion.update { it + 1 }
        return totalDeleted
    }

    fun cleanupOldRecords(maxRecords: Int = DEFAULT_MAX_RECORDS): Int {
        val db = writableDatabase
        val unpinnedCount =
            db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME WHERE $COL_PINNED = 0", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }

        if (unpinnedCount <= maxRecords) return 0

        val where = "$COL_ID IN (SELECT $COL_ID FROM $TABLE_NAME WHERE $COL_PINNED = 0 ORDER BY $COL_UPDATED_AT DESC LIMIT -1 OFFSET $maxRecords)"
        unpinNotificationsMatching(where, null)
        val deleted = db.delete(TABLE_NAME, where, null)
        if (deleted > 0) {
            _changeVersion.update { it + 1 }
            LogManager.logDebug("CLIPBOARD", "Cleaned up $deleted old clipboard history records")
        }
        return deleted
    }

    fun getNotificationPinnedRecords(): List<ClipboardRecord> {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME, null,
            "$COL_NOTIFICATION_PINNED = 1",
            null, null, null,
            "$COL_UPDATED_AT DESC"
        )
        return cursorToList(cursor)
    }

    private fun cursorToList(cursor: Cursor): List<ClipboardRecord> {
        val records = mutableListOf<ClipboardRecord>()
        cursor.use {
            while (it.moveToNext()) {
                records.add(cursorToRecord(it))
            }
        }
        return records
    }

    private fun cursorToRecord(cursor: Cursor): ClipboardRecord {
        val pinnedAtIdx = cursor.getColumnIndexOrThrow(COL_PINNED_AT)
        val notificationIdIdx = cursor.getColumnIndexOrThrow(COL_NOTIFICATION_ID)
        return ClipboardRecord(
            id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
            contentHash = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT_HASH)),
            content = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT)),
            contentType = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT_TYPE)),
            pinned = cursor.getInt(cursor.getColumnIndexOrThrow(COL_PINNED)) == 1,
            pinnedAt = if (cursor.isNull(pinnedAtIdx)) null else cursor.getLong(pinnedAtIdx),
            notificationPinned = cursor.getInt(cursor.getColumnIndexOrThrow(COL_NOTIFICATION_PINNED)) == 1,
            notificationId = if (cursor.isNull(notificationIdIdx)) null else cursor.getInt(notificationIdIdx),
            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_CREATED_AT)),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_UPDATED_AT))
        )
    }
}

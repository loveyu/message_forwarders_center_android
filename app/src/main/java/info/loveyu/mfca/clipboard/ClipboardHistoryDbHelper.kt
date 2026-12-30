package info.loveyu.mfca.clipboard

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

class ClipboardHistoryDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext

    companion object {
        const val DATABASE_NAME = "clipboard_history.db"
        const val DATABASE_VERSION = 2
        const val TABLE_NAME = "clipboard_records"

        @Volatile private var instance: ClipboardHistoryDbHelper? = null

        fun getInstance(context: Context): ClipboardHistoryDbHelper {
            return instance
                ?: synchronized(this) {
                    instance ?: ClipboardHistoryDbHelper(context.applicationContext).also { instance = it }
                }
        }

        private val _changeVersion = MutableStateFlow(0)
        val changeVersion: StateFlow<Int> = _changeVersion

        const val COL_ID = "id"
        const val COL_CONTENT_HASH = "contentHash"
        const val COL_CONTENT = "content"
        const val COL_CONTENT_LENGTH = "contentLength"
        const val COL_CONTENT_TYPE = "contentType"
        const val COL_PINNED = "pinned"
        const val COL_PINNED_AT = "pinnedAt"
        const val COL_NOTIFICATION_PINNED = "notificationPinned"
        const val COL_NOTIFICATION_ID = "notificationId"
        const val COL_CREATED_AT = "createdAt"
        const val COL_UPDATED_AT = "updatedAt"

        const val DEFAULT_MAX_RECORDS = 1000
        const val MAX_CONTENT_CHARS = 512 * 1024
        // 按 UTF-8 字节封顶 512KB，避免大段多字节中文逼近 Android 2MB CursorWindow 硬上限
        const val MAX_CONTENT_UTF8_BYTES = 512 * 1024
        private const val CLEANUP_INTERVAL = 20
        private const val PREVIEW_CONTENT_CHARS = 2000
        private const val MAX_LAST_PASSED_ENTRIES = 1000
        private const val LAST_PASSED_TTL_MS = 60 * 60 * 1000L

        private val lastPassedTime = ConcurrentHashMap<String, Long>()

        fun getSecondsSinceLastUpdate(context: Context, text: String): Long {
            if (text.isEmpty()) return -1L
            val hash = sha1(text)
            val now = System.currentTimeMillis()
            val lastPassed = lastPassedTime[hash]
            if (lastPassed != null) return (now - lastPassed) / 1000L
            val helper = getInstance(context)
            return try {
                helper.readableDatabase
                    .query(
                        TABLE_NAME,
                        arrayOf(COL_UPDATED_AT),
                        "$COL_CONTENT_HASH = ?",
                        arrayOf(hash),
                        null,
                        null,
                        null,
                        "1",
                    )
                    .use { cursor ->
                        if (!cursor.moveToFirst()) -1L else (now - cursor.getLong(0)) / 1000L
                    }
            } catch (_: Exception) {
                -1L
            }
        }

        fun updateLastPassedTime(text: String) {
            if (text.isEmpty()) return
            val now = System.currentTimeMillis()
            lastPassedTime[sha1(text)] = now
            if (lastPassedTime.size > MAX_LAST_PASSED_ENTRIES) {
                val cutoff = now - LAST_PASSED_TTL_MS
                lastPassedTime.entries.removeIf { it.value < cutoff }
                if (lastPassedTime.size > MAX_LAST_PASSED_ENTRIES) {
                    val toRemove =
                        lastPassedTime.entries.sortedBy { it.value }.take(lastPassedTime.size - MAX_LAST_PASSED_ENTRIES / 2)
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
            """.trimIndent(),
        )
        ensureIndexes(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 非破坏性增量升级：保留全部历史与置顶数据，仅补齐缺失索引
        ensureIndexes(db)
    }

    private fun ensureIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_clipboard_hash ON $TABLE_NAME($COL_CONTENT_HASH)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clipboard_updated_at ON $TABLE_NAME($COL_UPDATED_AT DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clipboard_pinned ON $TABLE_NAME($COL_PINNED DESC, $COL_PINNED_AT DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clipboard_type_updated ON $TABLE_NAME($COL_CONTENT_TYPE, $COL_UPDATED_AT DESC)")
    }

    // ── 写入与更新 ──

    fun insertOrUpdate(content: String, contentType: String? = null): Long {
        if (content.isEmpty()) return -1L
        val charTrimmed =
            if (content.length > MAX_CONTENT_CHARS) {
                content.take(MAX_CONTENT_CHARS)
            } else {
                content
            }
        val (byteTrimmed, byteTruncated) =
            info.loveyu.mfca.ui.component.truncateUtf8Safely(charTrimmed, MAX_CONTENT_UTF8_BYTES)
        val safeContent =
            if (content.length > MAX_CONTENT_CHARS || byteTruncated) {
                "$byteTrimmed\n...(truncated)"
            } else {
                byteTrimmed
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

    fun updatePinned(id: Long, pinned: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val values =
            ContentValues().apply {
                put(COL_PINNED, if (pinned) 1 else 0)
                put(COL_PINNED_AT, if (pinned) now else null as Long?)
                put(COL_UPDATED_AT, now)
            }
        val rows = writableDatabase.update(TABLE_NAME, values, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    fun updateNotificationPinned(id: Long, notificationPinned: Boolean, notificationId: Int?): Boolean {
        val values =
            ContentValues().apply {
                put(COL_NOTIFICATION_PINNED, if (notificationPinned) 1 else 0)
                put(COL_NOTIFICATION_ID, notificationId)
                put(COL_UPDATED_AT, System.currentTimeMillis())
            }
        val rows = writableDatabase.update(TABLE_NAME, values, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    // ── 查询与统计 ──

    private fun buildFilterWhere(
        keyword: String?,
        contentType: String?,
        pinnedOnly: Boolean,
    ): Pair<String?, Array<String>?> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!keyword.isNullOrBlank()) {
            clauses.add("$COL_CONTENT LIKE ?")
            args.add("%$keyword%")
        }
        if (!contentType.isNullOrBlank()) {
            clauses.add("$COL_CONTENT_TYPE = ?")
            args.add(contentType.trim().lowercase())
        }
        if (pinnedOnly) clauses.add("$COL_PINNED = 1")
        return if (clauses.isEmpty()) null to null else clauses.joinToString(" AND ") to args.toTypedArray()
    }

    fun query(
        keyword: String? = null,
        contentType: String? = null,
        pinnedOnly: Boolean = false,
        limit: Int = 200,
        offset: Int = 0,
        previewOnly: Boolean = false,
        maxContentChars: Int? = null,
    ): List<ClipboardRecord> {
        val (selection, selectionArgs) = buildFilterWhere(keyword, contentType, pinnedOnly)
        val orderBy = "$COL_PINNED DESC, $COL_PINNED_AT DESC, $COL_UPDATED_AT DESC"
        val effectiveCap =
            when {
                previewOnly -> PREVIEW_CONTENT_CHARS
                maxContentChars != null && maxContentChars > 0 -> maxContentChars
                else -> null
            }
        val columns =
            if (effectiveCap != null) {
                arrayOf(
                    COL_ID,
                    COL_CONTENT_HASH,
                    "substr($COL_CONTENT, 1, $effectiveCap) AS $COL_CONTENT",
                    "length($COL_CONTENT) AS $COL_CONTENT_LENGTH",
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
        val cursor =
            readableDatabase.query(TABLE_NAME, columns, selection, selectionArgs, null, null, orderBy, "$limit OFFSET $offset")
        return cursorToList(cursor)
    }

    fun queryById(id: Long): ClipboardRecord? {
        val cursor = readableDatabase.query(TABLE_NAME, null, "$COL_ID = ?", arrayOf(id.toString()), null, null, null)
        return cursorToList(cursor).firstOrNull()
    }

    fun count(keyword: String? = null, contentType: String? = null, pinnedOnly: Boolean = false): Int {
        val (selection, selectionArgs) = buildFilterWhere(keyword, contentType, pinnedOnly)
        return readableDatabase
            .rawQuery(
                "SELECT COUNT(*) FROM $TABLE_NAME${if (selection != null) " WHERE $selection" else ""}",
                selectionArgs,
            )
            .use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
    }

    fun countByContentType(): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        readableDatabase
            .rawQuery("SELECT $COL_CONTENT_TYPE, COUNT(*) FROM $TABLE_NAME GROUP BY $COL_CONTENT_TYPE", null)
            .use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: "text"
                    result[type] = cursor.getInt(1)
                }
            }
        return result
    }

    fun countPinned(): Int = count(pinnedOnly = true)

    fun getNotificationPinnedRecords(): List<ClipboardRecord> {
        val cursor =
            readableDatabase.query(TABLE_NAME, null, "$COL_NOTIFICATION_PINNED = 1", null, null, null, "$COL_UPDATED_AT DESC")
        return cursorToList(cursor)
    }

    // ── 删除与批量清理 ──

    fun deleteById(id: Long): Boolean {
        ClipboardHistoryCleanupOps.unpinNotificationsMatching(appContext, readableDatabase, "$COL_ID = ?", arrayOf(id.toString()))
        val rows = writableDatabase.delete(TABLE_NAME, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) _changeVersion.update { it + 1 }
        return rows > 0
    }

    fun deleteByIds(ids: List<Long>): Int {
        val deleted = ClipboardHistoryCleanupOps.deleteByIdsTransactional(appContext, readableDatabase, writableDatabase, ids)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteAll(): Int {
        ClipboardHistoryCleanupOps.unpinNotificationsMatching(appContext, readableDatabase, null, null)
        val deleted = writableDatabase.delete(TABLE_NAME, null, null)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteOlderThan(cutoffMs: Long): Int {
        val where = "$COL_UPDATED_AT < ? AND $COL_PINNED = 0"
        val args = arrayOf(cutoffMs.toString())
        ClipboardHistoryCleanupOps.unpinNotificationsMatching(appContext, readableDatabase, where, args)
        val deleted = writableDatabase.delete(TABLE_NAME, where, args)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteAllUnpinned(): Int {
        ClipboardHistoryCleanupOps.unpinNotificationsMatching(appContext, readableDatabase, "$COL_PINNED = 0", null)
        val deleted = writableDatabase.delete(TABLE_NAME, "$COL_PINNED = 0", null)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteByPattern(patterns: List<Regex>): Int {
        val deleted = ClipboardHistoryCleanupOps.deleteByPattern(appContext, readableDatabase, writableDatabase, patterns)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun cleanupOldRecords(maxRecords: Int = DEFAULT_MAX_RECORDS): Int {
        val deleted = ClipboardHistoryCleanupOps.cleanupOldRecords(appContext, readableDatabase, writableDatabase, maxRecords)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    private fun cursorToList(cursor: Cursor): List<ClipboardRecord> {
        val records = mutableListOf<ClipboardRecord>()
        cursor.use {
            while (it.moveToNext()) records.add(cursorToRecord(it))
        }
        return records
    }

    private fun cursorToRecord(cursor: Cursor): ClipboardRecord {
        val content = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT))
        val lenIdx = cursor.getColumnIndex(COL_CONTENT_LENGTH)
        val trueLength = if (lenIdx >= 0 && !cursor.isNull(lenIdx)) cursor.getInt(lenIdx) else content.length
        val pinnedAtIdx = cursor.getColumnIndexOrThrow(COL_PINNED_AT)
        val notificationIdIdx = cursor.getColumnIndexOrThrow(COL_NOTIFICATION_ID)
        return ClipboardRecord(
            id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
            contentHash = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT_HASH)),
            content = content,
            contentLength = trueLength,
            contentType = cursor.getString(cursor.getColumnIndexOrThrow(COL_CONTENT_TYPE)),
            pinned = cursor.getInt(cursor.getColumnIndexOrThrow(COL_PINNED)) == 1,
            pinnedAt = if (cursor.isNull(pinnedAtIdx)) null else cursor.getLong(pinnedAtIdx),
            notificationPinned = cursor.getInt(cursor.getColumnIndexOrThrow(COL_NOTIFICATION_PINNED)) == 1,
            notificationId = if (cursor.isNull(notificationIdIdx)) null else cursor.getInt(notificationIdIdx),
            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_CREATED_AT)),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_UPDATED_AT)),
        )
    }
}

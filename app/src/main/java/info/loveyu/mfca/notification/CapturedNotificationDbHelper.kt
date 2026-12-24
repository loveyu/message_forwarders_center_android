package info.loveyu.mfca.notification

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * 系统捕获通知记录模型（原 NotiHub 首页通知列表整合）
 */
data class CapturedNotificationRecord(
    val id: Long = 0,
    val uniqueId: String,
    val notifyId: Int,
    val packageName: String,
    val appName: String,
    val title: String,
    val content: String,
    val iconMd5: String? = null,
    val status: String = STATUS_FORWARDED,
    val postTime: Long = System.currentTimeMillis(),
) {
    companion object {
        const val STATUS_FORWARDED = "forwarded"
        const val STATUS_DROPPED = "dropped"
        const val STATUS_IGNORED = "ignored"
        const val STATUS_DEDUPED = "deduped"
    }
}

/**
 * 捕获通知 SQLite 持久化帮助类。
 *
 * 按 uniqueId 去重更新（与原 NotiHub 行为一致：同一条通知更新时自动置顶到最新时间）。
 */
class CapturedNotificationDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "captured_notify_history.db"
        const val DATABASE_VERSION = 1
        const val TABLE_NAME = "captured_notifications"
        private const val PRUNE_INTERVAL = 20
        private const val MAX_CONTENT_CHARS = 64 * 1024

        @Volatile private var instance: CapturedNotificationDbHelper? = null

        fun getInstance(context: Context): CapturedNotificationDbHelper {
            return instance
                ?: synchronized(this) {
                    instance
                        ?: CapturedNotificationDbHelper(context.applicationContext).also {
                            instance = it
                        }
                }
        }

        private val _changeVersion = MutableStateFlow(0)
        val changeVersion: StateFlow<Int> = _changeVersion

        private const val COL_ID = "id"
        private const val COL_UNIQUE_ID = "uniqueId"
        private const val COL_NOTIFY_ID = "notifyId"
        private const val COL_PACKAGE_NAME = "packageName"
        private const val COL_APP_NAME = "appName"
        private const val COL_TITLE = "title"
        private const val COL_CONTENT = "content"
        private const val COL_ICON_MD5 = "iconMd5"
        private const val COL_STATUS = "status"
        private const val COL_POST_TIME = "postTime"
    }

    private val upsertCounter = AtomicInteger(0)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_UNIQUE_ID TEXT NOT NULL UNIQUE,
                $COL_NOTIFY_ID INTEGER NOT NULL,
                $COL_PACKAGE_NAME TEXT NOT NULL,
                $COL_APP_NAME TEXT NOT NULL,
                $COL_TITLE TEXT NOT NULL,
                $COL_CONTENT TEXT NOT NULL,
                $COL_ICON_MD5 TEXT,
                $COL_STATUS TEXT NOT NULL DEFAULT 'forwarded',
                $COL_POST_TIME INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_captured_post_time ON $TABLE_NAME($COL_POST_TIME DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
        onCreate(db)
    }

    /**
     * 插入或按 uniqueId 覆盖更新，并按 maxRecords 自动裁剪旧记录。
     */
    fun upsert(record: CapturedNotificationRecord, maxRecords: Int = 500) {
        val db = writableDatabase
        val values =
            ContentValues().apply {
                put(COL_UNIQUE_ID, record.uniqueId)
                put(COL_NOTIFY_ID, record.notifyId)
                put(COL_PACKAGE_NAME, record.packageName)
                put(COL_APP_NAME, record.appName)
                put(COL_TITLE, record.title.take(1024))
                put(
                    COL_CONTENT,
                    if (record.content.length > MAX_CONTENT_CHARS) {
                        record.content.take(MAX_CONTENT_CHARS) + "\n...(truncated)"
                    } else {
                        record.content
                    },
                )
                put(COL_ICON_MD5, record.iconMd5)
                put(COL_STATUS, record.status)
                put(COL_POST_TIME, record.postTime)
            }
        val shouldPrune = maxRecords > 0 && upsertCounter.incrementAndGet() % PRUNE_INTERVAL == 0
        db.beginTransaction()
        try {
            db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            if (shouldPrune) {
                db.delete(
                    TABLE_NAME,
                    "$COL_ID IN (SELECT $COL_ID FROM $TABLE_NAME ORDER BY $COL_POST_TIME DESC LIMIT -1 OFFSET ?)",
                    arrayOf(maxRecords.toString()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _changeVersion.update { it + 1 }
    }

    fun query(
        keyword: String? = null,
        status: String? = null,
        packageName: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
        limit: Int = 200,
        offset: Int = 0,
    ): List<CapturedNotificationRecord> {
        val db = readableDatabase
        val (selection, selectionArgs) = buildSelection(keyword, status, packageName, timeRange)
        val cursor =
            db.query(
                TABLE_NAME,
                null,
                selection,
                selectionArgs,
                null,
                null,
                "$COL_POST_TIME DESC",
                "$limit OFFSET $offset",
            )
        return cursorToList(cursor)
    }

    fun count(
        keyword: String? = null,
        status: String? = null,
        packageName: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Int {
        val db = readableDatabase
        val (selection, selectionArgs) = buildSelection(keyword, status, packageName, timeRange)
        val whereClause = if (selection.isNullOrEmpty()) "" else " WHERE $selection"
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME$whereClause", selectionArgs).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * 获取已记录的去重来源应用列表（packageName -> appName）。
     */
    fun getDistinctApps(): List<Pair<String, String>> {
        val db = readableDatabase
        val list = mutableListOf<Pair<String, String>>()
        db.rawQuery(
                "SELECT $COL_PACKAGE_NAME, MAX($COL_APP_NAME) AS appName FROM $TABLE_NAME GROUP BY $COL_PACKAGE_NAME ORDER BY appName COLLATE NOCASE ASC",
                null,
            )
            .use { c ->
                while (c.moveToNext()) {
                    val pkg = c.getString(0)
                    val name = c.getString(1).takeIf { !it.isNullOrBlank() } ?: pkg
                    list.add(pkg to name)
                }
            }
        return list
    }

    /**
     * 按处理状态聚合统计记录数量（支持附加关键词、包名与时间范围筛选，不包含状态本身筛选）。
     */
    fun countByStatus(
        keyword: String? = null,
        packageName: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Map<String, Int> {
        val db = readableDatabase
        val (selection, selectionArgs) = buildSelection(keyword, null, packageName, timeRange)
        val whereClause = if (selection.isNullOrEmpty()) "" else " WHERE $selection"
        val counts = linkedMapOf<String, Int>()
        db.rawQuery(
                "SELECT $COL_STATUS, COUNT(*) FROM $TABLE_NAME$whereClause GROUP BY $COL_STATUS",
                selectionArgs,
            )
            .use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0) ?: continue
                    counts[key] = c.getInt(1)
                }
            }
        return counts
    }

    fun deleteById(id: Long): Boolean {
        val deleted = writableDatabase.delete(TABLE_NAME, "$COL_ID = ?", arrayOf(id.toString())) > 0
        if (deleted) _changeVersion.update { it + 1 }
        return deleted
    }

    /**
     * 按 ID 批量删除捕获记录（分批执行 IN 条件）。
     */
    fun deleteByIds(ids: Collection<Long>): Int {
        val uniqueIds = ids.filter { it > 0 }.distinct()
        if (uniqueIds.isEmpty()) return 0
        val db = writableDatabase
        var totalDeleted = 0
        uniqueIds.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            totalDeleted += db.delete(TABLE_NAME, "$COL_ID IN ($placeholders)", args)
        }
        if (totalDeleted > 0) _changeVersion.update { it + 1 }
        return totalDeleted
    }

    fun deleteAll(): Int {
        val deleted = writableDatabase.delete(TABLE_NAME, null, null)
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    fun deleteFiltered(
        keyword: String? = null,
        status: String? = null,
        packageName: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Int {
        val (selection, selectionArgs) = buildSelection(keyword, status, packageName, timeRange)
        val deleted =
            if (selection.isNullOrEmpty()) {
                writableDatabase.delete(TABLE_NAME, null, null)
            } else {
                writableDatabase.delete(TABLE_NAME, selection, selectionArgs)
            }
        if (deleted > 0) _changeVersion.update { it + 1 }
        return deleted
    }

    private fun buildSelection(
        keyword: String?,
        status: String?,
        packageName: String?,
        timeRange: TimeRange,
    ): Pair<String?, Array<String>?> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!status.isNullOrBlank()) {
            clauses += "$COL_STATUS = ?"
            args += status
        }
        if (!packageName.isNullOrBlank()) {
            clauses += "$COL_PACKAGE_NAME = ?"
            args += packageName
        }
        if (!keyword.isNullOrBlank()) {
            val pat = "%$keyword%"
            clauses += "($COL_APP_NAME LIKE ? OR $COL_PACKAGE_NAME LIKE ? OR $COL_TITLE LIKE ? OR $COL_CONTENT LIKE ?)"
            args += listOf(pat, pat, pat, pat)
        }
        val cutoff = timeRange.effectiveCutoff()
        if (cutoff > 0) {
            clauses += "$COL_POST_TIME >= ?"
            args += cutoff.toString()
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
        val selectionArgs = args.takeIf { it.isNotEmpty() }?.toTypedArray()
        return selection to selectionArgs
    }

    private fun cursorToList(cursor: Cursor): List<CapturedNotificationRecord> {
        val list = mutableListOf<CapturedNotificationRecord>()
        cursor.use {
            while (it.moveToNext()) {
                list.add(
                    CapturedNotificationRecord(
                        id = it.getLong(it.getColumnIndexOrThrow(COL_ID)),
                        uniqueId = it.getString(it.getColumnIndexOrThrow(COL_UNIQUE_ID)),
                        notifyId = it.getInt(it.getColumnIndexOrThrow(COL_NOTIFY_ID)),
                        packageName = it.getString(it.getColumnIndexOrThrow(COL_PACKAGE_NAME)),
                        appName = it.getString(it.getColumnIndexOrThrow(COL_APP_NAME)),
                        title = it.getString(it.getColumnIndexOrThrow(COL_TITLE)),
                        content = it.getString(it.getColumnIndexOrThrow(COL_CONTENT)),
                        iconMd5 = it.getString(it.getColumnIndexOrThrow(COL_ICON_MD5)),
                        status = it.getString(it.getColumnIndexOrThrow(COL_STATUS)),
                        postTime = it.getLong(it.getColumnIndexOrThrow(COL_POST_TIME)),
                    ),
                )
            }
        }
        return list
    }
}

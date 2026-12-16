package info.loveyu.mfca.notification

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
class CapturedNotificationDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "captured_notify_history.db"
        const val DATABASE_VERSION = 1
        const val TABLE_NAME = "captured_notifications"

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
                put(COL_TITLE, record.title)
                put(COL_CONTENT, record.content)
                put(COL_ICON_MD5, record.iconMd5)
                put(COL_STATUS, record.status)
                put(COL_POST_TIME, record.postTime)
            }
        db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        if (maxRecords > 0) {
            db.delete(
                TABLE_NAME,
                "$COL_ID IN (SELECT $COL_ID FROM $TABLE_NAME ORDER BY $COL_POST_TIME DESC LIMIT -1 OFFSET ?)",
                arrayOf(maxRecords.toString()),
            )
        }
        _changeVersion.value += 1
    }

    fun query(
        keyword: String? = null,
        status: String? = null,
        limit: Int = 200,
    ): List<CapturedNotificationRecord> {
        val db = readableDatabase
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!status.isNullOrBlank()) {
            clauses += "$COL_STATUS = ?"
            args += status
        }
        if (!keyword.isNullOrBlank()) {
            val pat = "%$keyword%"
            clauses += "($COL_APP_NAME LIKE ? OR $COL_PACKAGE_NAME LIKE ? OR $COL_TITLE LIKE ? OR $COL_CONTENT LIKE ?)"
            args += listOf(pat, pat, pat, pat)
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
        val selectionArgs = args.takeIf { it.isNotEmpty() }?.toTypedArray()
        val cursor =
            db.query(
                TABLE_NAME,
                null,
                selection,
                selectionArgs,
                null,
                null,
                "$COL_POST_TIME DESC",
                limit.toString(),
            )
        return cursorToList(cursor)
    }

    fun count(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun deleteById(id: Long): Boolean {
        val deleted = writableDatabase.delete(TABLE_NAME, "$COL_ID = ?", arrayOf(id.toString())) > 0
        if (deleted) _changeVersion.value += 1
        return deleted
    }

    fun deleteAll(): Int {
        val deleted = writableDatabase.delete(TABLE_NAME, null, null)
        if (deleted > 0) _changeVersion.value += 1
        return deleted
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

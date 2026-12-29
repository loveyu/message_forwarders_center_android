package info.loveyu.mfca.clipboard

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_CONTENT
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_ID
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_NOTIFICATION_ID
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_NOTIFICATION_PINNED
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_PINNED
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.COL_UPDATED_AT
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.Companion.TABLE_NAME
import info.loveyu.mfca.util.LogManager

/** 剪贴板历史批量清理与通知栏置顶同步卸载辅助操作，保持主 Helper 精简清晰。 */
internal object ClipboardHistoryCleanupOps {

    fun unpinNotificationsMatching(
        appContext: Context,
        readableDb: SQLiteDatabase,
        selection: String?,
        selectionArgs: Array<String>?,
    ) {
        val where =
            if (selection.isNullOrEmpty()) {
                "$COL_NOTIFICATION_PINNED = 1 AND $COL_NOTIFICATION_ID IS NOT NULL"
            } else {
                "($selection) AND $COL_NOTIFICATION_PINNED = 1 AND $COL_NOTIFICATION_ID IS NOT NULL"
            }
        val ids = mutableListOf<Int>()
        readableDb
            .query(TABLE_NAME, arrayOf(COL_NOTIFICATION_ID), where, selectionArgs, null, null, null)
            .use { cursor ->
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) ids.add(cursor.getInt(0))
                }
            }
        ids.forEach { ClipboardNotificationHelper.unpinNotification(appContext, it) }
    }

    fun deleteByIdsTransactional(
        appContext: Context,
        readableDb: SQLiteDatabase,
        writableDb: SQLiteDatabase,
        ids: List<Long>,
    ): Int {
        val valid = ids.filter { it > 0L }.distinct()
        if (valid.isEmpty()) return 0
        // 事务外先摘除系统通知栏置顶，避免在数据库事务内调用系统服务
        valid.chunked(500).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            unpinNotificationsMatching(appContext, readableDb, "$COL_ID IN ($placeholders)", args)
        }
        var totalDeleted = 0
        writableDb.beginTransaction()
        try {
            valid.chunked(500).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                totalDeleted += writableDb.delete(TABLE_NAME, "$COL_ID IN ($placeholders)", args)
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }
        return totalDeleted
    }

    fun deleteByPattern(
        appContext: Context,
        readableDb: SQLiteDatabase,
        writableDb: SQLiteDatabase,
        patterns: List<Regex>,
    ): Int {
        if (patterns.isEmpty()) return 0
        val idsToDelete = mutableListOf<Long>()
        val notifIdsToUnpin = mutableListOf<Int>()
        var lastId = 0L
        val pageSize = 200
        while (true) {
            var countInPage = 0
            readableDb
                .query(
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
        var totalDeleted = 0
        writableDb.beginTransaction()
        try {
            idsToDelete.chunked(500).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                totalDeleted += writableDb.delete(TABLE_NAME, "$COL_ID IN ($placeholders)", args)
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }
        return totalDeleted
    }

    fun cleanupOldRecords(
        appContext: Context,
        readableDb: SQLiteDatabase,
        writableDb: SQLiteDatabase,
        maxRecords: Int,
    ): Int {
        val unpinnedCount =
            writableDb.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME WHERE $COL_PINNED = 0", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
        if (unpinnedCount <= maxRecords) return 0
        val where =
            "$COL_ID IN (SELECT $COL_ID FROM $TABLE_NAME WHERE $COL_PINNED = 0 ORDER BY $COL_UPDATED_AT DESC LIMIT -1 OFFSET $maxRecords)"
        unpinNotificationsMatching(appContext, readableDb, where, null)
        val deleted = writableDb.delete(TABLE_NAME, where, null)
        if (deleted > 0) {
            LogManager.logDebug("CLIPBOARD", "Cleaned up $deleted old clipboard history records")
        }
        return deleted
    }
}

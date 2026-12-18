package info.loveyu.mfca.debug

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import info.loveyu.mfca.notification.TimeRange
import java.util.concurrent.atomic.AtomicInteger

/**
 * 规则调用链持久化记录。
 *
 * 列表查询时不加载 [detailJson]（为 null），避免大 JSON 拖慢列表接口；
 * 详情接口按 id / traceId 读取完整记录。
 */
internal data class RuleTraceRecord(
    val id: Long = 0,
    val traceId: String,
    val createdAt: Long,
    val elapsedMs: Long,
    val source: String,
    val triggerType: String = TRIGGER_LIVE,
    val status: String,
    val ruleNames: List<String> = emptyList(),
    val outputNames: List<String> = emptyList(),
    val summary: String = "",
    val inputSize: Int = 0,
    val inputPreview: String = "",
    val detailJson: String? = null,
) {
    companion object {
        const val TRIGGER_LIVE = "live"
        const val TRIGGER_DEAD_LETTER = "dead_letter"

        const val STATUS_SENT = "sent"
        const val STATUS_ENQUEUED = "enqueued"
        const val STATUS_DISPATCHING = "dispatching"
        const val STATUS_SKIPPED = "skipped"
        const val STATUS_PARTIAL = "partial"
        const val STATUS_ERROR = "error"
        const val STATUS_NO_RULE = "no_rule"
        const val STATUS_PAUSED = "paused"
        const val STATUS_DROPPED = "dropped"

        val ALL_STATUSES =
            listOf(
                STATUS_SENT,
                STATUS_ENQUEUED,
                STATUS_DISPATCHING,
                STATUS_SKIPPED,
                STATUS_PARTIAL,
                STATUS_ERROR,
                STATUS_NO_RULE,
                STATUS_PAUSED,
                STATUS_DROPPED,
            )
    }
}

internal data class RuleTraceFilters(
    val sources: List<String>,
    val rules: List<String>,
    val outputs: List<String>,
)

/**
 * 规则调用链 SQLite 持久化帮助类。
 *
 * 采用独立数据库 `rule_trace.db`，单表存储并在写入时按 maxRecords 自动裁剪旧记录。
 */
internal class RuleTraceDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "rule_trace.db"
        const val DATABASE_VERSION = 2
        const val TABLE_NAME = "rule_traces"
        private const val PRUNE_INTERVAL = 20

        private const val COL_ID = "id"
        private const val COL_TRACE_ID = "traceId"
        private const val COL_CREATED_AT = "createdAt"
        private const val COL_ELAPSED_MS = "elapsedMs"
        private const val COL_SOURCE = "source"
        private const val COL_TRIGGER_TYPE = "triggerType"
        private const val COL_STATUS = "status"
        private const val COL_RULE_NAMES = "ruleNames"
        private const val COL_OUTPUT_NAMES = "outputNames"
        private const val COL_SUMMARY = "summary"
        private const val COL_INPUT_SIZE = "inputSize"
        private const val COL_INPUT_PREVIEW = "inputPreview"
        private const val COL_DETAIL_JSON = "detailJson"

        private val LIST_COLUMNS =
            arrayOf(
                COL_ID,
                COL_TRACE_ID,
                COL_CREATED_AT,
                COL_ELAPSED_MS,
                COL_SOURCE,
                COL_TRIGGER_TYPE,
                COL_STATUS,
                COL_RULE_NAMES,
                COL_OUTPUT_NAMES,
                COL_SUMMARY,
                COL_INPUT_SIZE,
                COL_INPUT_PREVIEW,
            )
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
                $COL_TRACE_ID TEXT NOT NULL UNIQUE,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_ELAPSED_MS INTEGER NOT NULL,
                $COL_SOURCE TEXT NOT NULL,
                $COL_TRIGGER_TYPE TEXT NOT NULL DEFAULT 'live',
                $COL_STATUS TEXT NOT NULL,
                $COL_RULE_NAMES TEXT NOT NULL DEFAULT '',
                $COL_OUTPUT_NAMES TEXT NOT NULL DEFAULT '',
                $COL_SUMMARY TEXT NOT NULL DEFAULT '',
                $COL_INPUT_SIZE INTEGER NOT NULL DEFAULT 0,
                $COL_INPUT_PREVIEW TEXT NOT NULL DEFAULT '',
                $COL_DETAIL_JSON TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_rule_traces_created_at ON $TABLE_NAME($COL_CREATED_AT DESC)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_rule_traces_created_id ON $TABLE_NAME($COL_CREATED_AT DESC, $COL_ID DESC)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rule_traces_source ON $TABLE_NAME($COL_SOURCE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rule_traces_status ON $TABLE_NAME($COL_STATUS)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_rule_traces_created_id ON $TABLE_NAME($COL_CREATED_AT DESC, $COL_ID DESC)",
            )
        }
    }

    // ── 写入与更新 ──

    fun insert(record: RuleTraceRecord, maxRecords: Int = 500): Long {
        val db = writableDatabase
        val values =
            ContentValues().apply {
                put(COL_TRACE_ID, record.traceId)
                put(COL_CREATED_AT, record.createdAt)
                put(COL_ELAPSED_MS, record.elapsedMs)
                put(COL_SOURCE, record.source)
                put(COL_TRIGGER_TYPE, record.triggerType)
                put(COL_STATUS, record.status)
                put(COL_RULE_NAMES, record.ruleNames.joinToString(","))
                put(COL_OUTPUT_NAMES, record.outputNames.joinToString(","))
                put(COL_SUMMARY, record.summary)
                put(COL_INPUT_SIZE, record.inputSize)
                put(COL_INPUT_PREVIEW, record.inputPreview)
                put(COL_DETAIL_JSON, record.detailJson ?: "{}")
            }
        val shouldPrune = maxRecords > 0 && insertCounter.incrementAndGet() % PRUNE_INTERVAL == 0
        var rowId = -1L
        db.beginTransaction()
        try {
            rowId = db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            if (shouldPrune) {
                db.delete(
                    TABLE_NAME,
                    "$COL_ID IN (SELECT $COL_ID FROM $TABLE_NAME ORDER BY $COL_CREATED_AT DESC, $COL_ID DESC LIMIT -1 OFFSET ?)",
                    arrayOf(maxRecords.toString()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return rowId
    }

    fun updateByTraceId(
        traceId: String,
        status: String,
        summary: String,
        detailJson: String,
        elapsedMs: Long,
    ): Boolean {
        val db = writableDatabase
        val values =
            ContentValues().apply {
                put(COL_STATUS, status)
                put(COL_SUMMARY, summary)
                put(COL_DETAIL_JSON, detailJson)
                put(COL_ELAPSED_MS, elapsedMs)
            }
        return db.update(TABLE_NAME, values, "$COL_TRACE_ID = ?", arrayOf(traceId)) > 0
    }

    // ── 查询与聚合 ──

    fun query(
        keyword: String? = null,
        source: String? = null,
        ruleName: String? = null,
        outputName: String? = null,
        status: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
        limit: Int = 50,
        offset: Int = 0,
    ): List<RuleTraceRecord> {
        val db = readableDatabase
        val (selection, selectionArgs) =
            buildSelection(keyword, source, ruleName, outputName, status, timeRange)
        db.query(
                TABLE_NAME,
                LIST_COLUMNS,
                selection,
                selectionArgs,
                null,
                null,
                "$COL_CREATED_AT DESC, $COL_ID DESC",
                "$limit OFFSET $offset",
            )
            .use { cursor ->
                return cursorToList(cursor, includeDetail = false)
            }
    }

    fun getById(id: Long): RuleTraceRecord? {
        val db = readableDatabase
        db.query(TABLE_NAME, null, "$COL_ID = ?", arrayOf(id.toString()), null, null, null, "1")
            .use { cursor ->
                return cursorToList(cursor, includeDetail = true).firstOrNull()
            }
    }

    fun getByTraceId(traceId: String): RuleTraceRecord? {
        val db = readableDatabase
        db.query(TABLE_NAME, null, "$COL_TRACE_ID = ?", arrayOf(traceId), null, null, null, "1")
            .use { cursor ->
                return cursorToList(cursor, includeDetail = true).firstOrNull()
            }
    }

    fun count(
        keyword: String? = null,
        source: String? = null,
        ruleName: String? = null,
        outputName: String? = null,
        status: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Int {
        val db = readableDatabase
        val (selection, selectionArgs) =
            buildSelection(keyword, source, ruleName, outputName, status, timeRange)
        val whereClause = if (selection.isNullOrEmpty()) "" else " WHERE $selection"
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME$whereClause", selectionArgs).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun countByStatus(
        keyword: String? = null,
        source: String? = null,
        ruleName: String? = null,
        outputName: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Map<String, Int> {
        val db = readableDatabase
        val (selection, selectionArgs) =
            buildSelection(keyword, source, ruleName, outputName, status = null, timeRange = timeRange)
        val whereClause = if (selection.isNullOrEmpty()) "" else " WHERE $selection"
        val map = linkedMapOf<String, Int>()
        db.rawQuery(
                "SELECT $COL_STATUS, COUNT(*) FROM $TABLE_NAME$whereClause GROUP BY $COL_STATUS",
                selectionArgs,
            )
            .use { c ->
                while (c.moveToNext()) {
                    map[c.getString(0)] = c.getInt(1)
                }
            }
        return map
    }

    fun getDistinctFilters(): RuleTraceFilters {
        val db = readableDatabase
        val sources = linkedSetOf<String>()
        val rules = linkedSetOf<String>()
        val outputs = linkedSetOf<String>()
        db.rawQuery("SELECT DISTINCT $COL_SOURCE FROM $TABLE_NAME ORDER BY $COL_SOURCE ASC", null)
            .use { c ->
                while (c.moveToNext()) {
                    val v = c.getString(0)
                    if (!v.isNullOrBlank()) sources.add(v)
                }
            }
        db.rawQuery(
                "SELECT DISTINCT $COL_RULE_NAMES, $COL_OUTPUT_NAMES FROM $TABLE_NAME",
                null,
            )
            .use { c ->
                while (c.moveToNext()) {
                    splitCsv(c.getString(0)).forEach(rules::add)
                    splitCsv(c.getString(1)).forEach(outputs::add)
                }
            }
        return RuleTraceFilters(
            sources = sources.sorted(),
            rules = rules.sorted(),
            outputs = outputs.sorted(),
        )
    }

    // ── 删除 ──

    fun deleteByIds(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        val db = writableDatabase
        var totalDeleted = 0
        ids.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            totalDeleted += db.delete(TABLE_NAME, "$COL_ID IN ($placeholders)", args)
        }
        return totalDeleted
    }

    fun deleteFiltered(
        keyword: String? = null,
        source: String? = null,
        ruleName: String? = null,
        outputName: String? = null,
        status: String? = null,
        timeRange: TimeRange = TimeRange.ALL,
    ): Int {
        val db = writableDatabase
        val (selection, selectionArgs) =
            buildSelection(keyword, source, ruleName, outputName, status, timeRange)
        return db.delete(TABLE_NAME, selection, selectionArgs)
    }

    fun deleteAll(): Int = writableDatabase.delete(TABLE_NAME, null, null)

    // ── 内部工具 ──

    private fun buildSelection(
        keyword: String?,
        source: String?,
        ruleName: String?,
        outputName: String?,
        status: String?,
        timeRange: TimeRange,
    ): Pair<String?, Array<String>?> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()

        val startMs = timeRange.effectiveCutoff()
        if (startMs > 0L) {
            clauses.add("$COL_CREATED_AT >= ?")
            args.add(startMs.toString())
        }
        if (!source.isNullOrBlank()) {
            clauses.add("$COL_SOURCE = ?")
            args.add(source)
        }
        if (!status.isNullOrBlank()) {
            clauses.add("$COL_STATUS = ?")
            args.add(status)
        }
        if (!ruleName.isNullOrBlank()) {
            clauses.add("(',' || $COL_RULE_NAMES || ',') LIKE ?")
            args.add("%,$ruleName,%")
        }
        if (!outputName.isNullOrBlank()) {
            clauses.add("(',' || $COL_OUTPUT_NAMES || ',') LIKE ?")
            args.add("%,$outputName,%")
        }
        if (!keyword.isNullOrBlank()) {
            val pattern = "%$keyword%"
            clauses.add(
                "($COL_TRACE_ID LIKE ? OR $COL_SOURCE LIKE ? OR $COL_RULE_NAMES LIKE ? OR $COL_OUTPUT_NAMES LIKE ? OR $COL_SUMMARY LIKE ? OR $COL_INPUT_PREVIEW LIKE ?)",
            )
            repeat(6) { args.add(pattern) }
        }
        if (clauses.isEmpty()) return null to null
        return clauses.joinToString(" AND ") to args.toTypedArray()
    }

    private fun cursorToList(cursor: Cursor, includeDetail: Boolean): List<RuleTraceRecord> {
        val list = mutableListOf<RuleTraceRecord>()
        val idxId = cursor.getColumnIndexOrThrow(COL_ID)
        val idxTraceId = cursor.getColumnIndexOrThrow(COL_TRACE_ID)
        val idxCreatedAt = cursor.getColumnIndexOrThrow(COL_CREATED_AT)
        val idxElapsedMs = cursor.getColumnIndexOrThrow(COL_ELAPSED_MS)
        val idxSource = cursor.getColumnIndexOrThrow(COL_SOURCE)
        val idxTrigger = cursor.getColumnIndexOrThrow(COL_TRIGGER_TYPE)
        val idxStatus = cursor.getColumnIndexOrThrow(COL_STATUS)
        val idxRules = cursor.getColumnIndexOrThrow(COL_RULE_NAMES)
        val idxOutputs = cursor.getColumnIndexOrThrow(COL_OUTPUT_NAMES)
        val idxSummary = cursor.getColumnIndexOrThrow(COL_SUMMARY)
        val idxInputSize = cursor.getColumnIndexOrThrow(COL_INPUT_SIZE)
        val idxInputPreview = cursor.getColumnIndexOrThrow(COL_INPUT_PREVIEW)
        val idxDetail = if (includeDetail) cursor.getColumnIndexOrThrow(COL_DETAIL_JSON) else -1

        while (cursor.moveToNext()) {
            list.add(
                RuleTraceRecord(
                    id = cursor.getLong(idxId),
                    traceId = cursor.getString(idxTraceId),
                    createdAt = cursor.getLong(idxCreatedAt),
                    elapsedMs = cursor.getLong(idxElapsedMs),
                    source = cursor.getString(idxSource),
                    triggerType = cursor.getString(idxTrigger),
                    status = cursor.getString(idxStatus),
                    ruleNames = splitCsv(cursor.getString(idxRules)),
                    outputNames = splitCsv(cursor.getString(idxOutputs)),
                    summary = cursor.getString(idxSummary),
                    inputSize = cursor.getInt(idxInputSize),
                    inputPreview = cursor.getString(idxInputPreview),
                    detailJson = if (idxDetail >= 0) cursor.getString(idxDetail) else null,
                ),
            )
        }
        return list
    }

    private fun splitCsv(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}

package info.loveyu.mfca.debug

import android.content.Context
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

private const val MAX_INPUT_PREVIEW_CHARS = 2048
private const val MAX_INPUT_PREVIEW_BYTES = MAX_INPUT_PREVIEW_CHARS * 4

/** 单次调用链中的关键时间线事件（用于详情页展示与排障）。 */
internal data class TraceTimelineEvent(
    val atMs: Long,
    val stage: String,
    val status: String,
    val ruleName: String? = null,
    val stepIndex: Int? = null,
    val target: String? = null,
    val detail: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("atMs", atMs)
            put("stage", stage)
            put("status", status)
            if (ruleName != null) put("ruleName", ruleName)
            if (stepIndex != null) put("stepIndex", stepIndex)
            if (target != null) put("target", target)
            if (detail != null) put("detail", detail)
        }
}

/**
 * 实时调用链录制器单例。
 *
 * 仅在远程调试 API 运行中且 [captureEnabled] 为 true 时开启采集，避免日常无调试时的 SQLite I/O 开销；
 * 所有写库/更新任务由单线程后台队列顺序执行，保证直发回调更新严格晚于首次插入。
 */
internal object RuleTraceRecorder {
    private const val TAG = "RULE_TRACE"
    private const val MIN_MAX_RECORDS = 50
    private const val MAX_MAX_RECORDS = 5000

    private val random = SecureRandom()
    private val writerExecutor =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(256),
            { runnable -> Thread(runnable, "rule-trace-writer").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )

    @Volatile private var dbHelper: RuleTraceDbHelper? = null
    @Volatile private var captureEnabledFlag: Boolean = true
    @Volatile private var maxRecordsLimit: Int = 500
    @Volatile private var writesPaused: Boolean = false

    val captureEnabled: Boolean
        get() = captureEnabledFlag

    val maxRecords: Int
        get() = maxRecordsLimit

    fun init(context: Context) {
        val ctx = context.applicationContext
        if (dbHelper == null) {
            synchronized(this) {
                if (dbHelper == null) {
                    dbHelper = RuleTraceDbHelper(ctx)
                }
            }
        }
        val prefs = Preferences(ctx)
        captureEnabledFlag = prefs.debugTraceEnabled
        maxRecordsLimit = prefs.debugTraceMaxRecords.coerceIn(MIN_MAX_RECORDS, MAX_MAX_RECORDS)
    }

    fun getDb(context: Context): RuleTraceDbHelper {
        init(context)
        return requireNotNull(dbHelper)
    }

    fun setCaptureEnabled(context: Context, enabled: Boolean) {
        captureEnabledFlag = enabled
        Preferences(context.applicationContext).debugTraceEnabled = enabled
    }

    fun setMaxRecords(context: Context, max: Int) {
        val clamped = max.coerceIn(MIN_MAX_RECORDS, MAX_MAX_RECORDS)
        maxRecordsLimit = clamped
        Preferences(context.applicationContext).debugTraceMaxRecords = clamped
    }

    /** 当前是否处于实时采集态（仅在远程调试 API 运行且开关打开时返回 true）。 */
    fun isCaptureActive(): Boolean =
        !writesPaused && dbHelper != null && captureEnabledFlag && DebugApiManager.state.value.isRunning

    /** 等待在途后台写入任务排空（供备份 checkpoint 前调用）。 */
    fun drainPendingWrites(timeoutMs: Long = 2_000L) {
        runCatching { writerExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** 暂停实时采集、等待写队列落盘并关闭底层 SQLiteOpenHelper（供备份恢复覆盖 `.db` 前调用）。 */
    fun pauseAndCloseDb(timeoutMs: Long = 3_000L) {
        writesPaused = true
        drainPendingWrites(timeoutMs)
        synchronized(this) {
            runCatching { dbHelper?.close() }
            dbHelper = null
        }
    }

    /** 备份恢复结束后解除暂停。 */
    fun resumeAfterRestore() {
        writesPaused = false
    }

    fun startSession(
        inputMessage: InputMessage,
        expectedRuleCount: Int,
        triggerType: String = RuleTraceRecord.TRIGGER_LIVE,
    ): LiveMessageTraceSession? {
        if (!isCaptureActive()) return null
        return LiveMessageTraceSession(
            traceId = generateTraceId(),
            createdAt = System.currentTimeMillis(),
            startNs = System.nanoTime(),
            source = inputMessage.source,
            triggerType = triggerType,
            inputSize = inputMessage.data.size,
            inputPreview = formatInputPreview(inputMessage.data),
            inputHeaders = inputMessage.headers.toMap(),
            expectedRuleCount = expectedRuleCount,
            onPersist = { record -> submitInsert(record) },
            onUpdate = { traceId, status, summary, detailJson, elapsedMs ->
                submitUpdate(traceId, status, summary, detailJson, elapsedMs)
            },
        )
    }

    /** 记录无需经过规则 Pipeline 的边界消息（接收暂停、无规则匹配、前置插件丢弃）。 */
    fun recordShortCircuit(
        inputMessage: InputMessage,
        status: String,
        stage: String,
        summary: String,
        triggerType: String = RuleTraceRecord.TRIGGER_LIVE,
    ) {
        if (!isCaptureActive()) return
        val now = System.currentTimeMillis()
        val traceId = generateTraceId()
        val inputPreview = formatInputPreview(inputMessage.data)
        val events =
            listOf(
                TraceTimelineEvent(
                    atMs = now,
                    stage = stage,
                    status = status,
                    detail = summary,
                ),
            )
        val detailJson =
            buildDetailJson(
                traceId = traceId,
                source = inputMessage.source,
                triggerType = triggerType,
                createdAt = now,
                elapsedMs = 0L,
                inputSize = inputMessage.data.size,
                inputPreview = inputPreview,
                inputHeaders = inputMessage.headers,
                rules = emptyList(),
                events = events,
            )
        submitInsert(
            RuleTraceRecord(
                traceId = traceId,
                createdAt = now,
                elapsedMs = 0L,
                source = inputMessage.source,
                triggerType = triggerType,
                status = status,
                ruleNames = emptyList(),
                outputNames = emptyList(),
                summary = summary,
                inputSize = inputMessage.data.size,
                inputPreview = inputPreview,
                detailJson = detailJson,
            ),
        )
    }

    // ── 后台串行写库 ──

    private fun submitInsert(record: RuleTraceRecord) {
        if (writesPaused) return
        val db = dbHelper ?: return
        val limit = maxRecordsLimit
        writerExecutor.execute {
            if (writesPaused) return@execute
            try {
                db.insert(record, maxRecords = limit)
            } catch (e: Exception) {
                LogManager.logWarn(TAG, "写入调用链记录失败: ${e.message}")
            }
        }
    }

    private fun submitUpdate(
        traceId: String,
        status: String,
        summary: String,
        detailJson: String,
        elapsedMs: Long,
    ) {
        if (writesPaused) return
        val db = dbHelper ?: return
        writerExecutor.execute {
            if (writesPaused) return@execute
            try {
                db.updateByTraceId(traceId, status, summary, detailJson, elapsedMs)
            } catch (e: Exception) {
                LogManager.logWarn(TAG, "更新调用链记录失败 ($traceId): ${e.message}")
            }
        }
    }

    private fun generateTraceId(): String {
        val bytes = ByteArray(6)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    internal fun formatInputPreview(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val probeLen = minOf(data.size, 256)
        for (i in 0 until probeLen) {
            if (data[i].toInt() == 0) {
                return "[binary ${data.size} bytes]"
            }
        }
        val sliceLen = minOf(data.size, MAX_INPUT_PREVIEW_BYTES)
        val text = info.loveyu.mfca.util.SensitiveRedactor.redactText(String(data, 0, sliceLen, Charsets.UTF_8))
        return if (data.size <= MAX_INPUT_PREVIEW_BYTES && text.length <= MAX_INPUT_PREVIEW_CHARS) {
            text
        } else {
            text.take(MAX_INPUT_PREVIEW_CHARS) + "...(truncated, total=${data.size} bytes)"
        }
    }
}

package info.loveyu.mfca.deadletter

import android.content.Context
import info.loveyu.mfca.config.models.DeadLetterConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 死信队列处理器（单例）
 *
 * 消息经过队列最大重试次数后进入死信，交由 pipelineRunner 处理。
 * 死信消息标记 isDeadLetter=true，不再允许入队。
 */
object DeadLetterHandler {
    @Volatile
    private var context: Context? = null
    @Volatile
    private var config: DeadLetterConfig = DeadLetterConfig()

    /** 死信消息处理器，由 ForwardService 注入，通常是 RuleEngine.processDeadLetter */
    @Volatile
    private var pipelineRunner: ((InputMessage) -> Unit)? = null

    private val fileSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val fileLock = Any()
    private const val MAX_DLQ_FILES = 200
    private const val MAX_DLQ_DATA_CHARS = 16 * 1024

    fun initialize(
        ctx: Context,
        cfg: DeadLetterConfig,
        runner: (InputMessage) -> Unit
    ) {
        context = ctx.applicationContext
        config = cfg
        pipelineRunner = runner
        if (cfg.enabled) {
            LogManager.logInfo("DLQ", "Dead letter handler initialized (maxRetry=${cfg.maxRetry})")
        }
    }

    fun isEnabled(): Boolean = config.enabled

    fun clear() {
        context = null
        config = DeadLetterConfig()
        pipelineRunner = null
    }

    fun handle(item: QueueItem, queueName: String, error: String) {
        if (!config.enabled) return

        LogManager.logWarn("DLQ", "Dead letter from queue=$queueName retries=${item.retryCount}: $error")

        // Save to file for audit trail
        saveDeadLetterToFile(item, queueName, error)

        // Run pipeline with dead-letter marked message
        val runner = pipelineRunner
        if (runner != null && config.pipeline.isNotEmpty()) {
            val dlMeta = item.metadata + mapOf(
                "dlq_queue" to queueName,
                "dlq_error" to error,
                "dlq_retries" to item.retryCount.toString(),
                "dlq_failed_at" to System.currentTimeMillis().toString()
            )
            val msg = InputMessage(
                data = item.data,
                source = "deadletter:$queueName",
                metadata = dlMeta,
                headers = item.headers,
                isDeadLetter = true
            )
            try {
                runner(msg)
            } catch (e: Exception) {
                LogManager.logWarn("DLQ", "Dead letter pipeline failed: ${e.message}")
            }
        } else if (runner == null) {
            LogManager.logWarn("DLQ", "No dead letter pipeline runner configured")
        }
    }

    private fun saveDeadLetterToFile(item: QueueItem, queueName: String, error: String) {
        val ctx = context ?: return
        try {
            // 仅写入内部私有 filesDir，避免外部存储明文暴露凭据/消息体
            val dir = File(ctx.filesDir, "dead_letters")
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault()).format(Date())
            val seq = fileSeq.incrementAndGet()
            val file = File(dir, "dlq_${timestamp}_$seq.txt")
            val tmpFile = File(dir, ".dlq_${timestamp}_$seq.tmp")

            val safeError = SensitiveRedactor.redactText(error)
            val safeMeta = SensitiveRedactor.redactHeaders(item.metadata)
            val maxSliceBytes = MAX_DLQ_DATA_CHARS * 4
            val sliceLen = minOf(item.data.size, maxSliceBytes)
            val rawData = String(item.data, 0, sliceLen, Charsets.UTF_8)
            val clippedData =
                if (item.data.size > maxSliceBytes || rawData.length > MAX_DLQ_DATA_CHARS) {
                    rawData.take(MAX_DLQ_DATA_CHARS) + "...(truncated, total=${item.data.size} bytes)"
                } else {
                    rawData
                }
            val safeData = SensitiveRedactor.redactText(clippedData)

            val content = buildString {
                appendLine("Dead Letter Item")
                appendLine("===============")
                appendLine("Failed at: ${Date()}")
                appendLine("Queue: $queueName")
                appendLine("Error: $safeError")
                appendLine("Retry count: ${item.retryCount}")
                appendLine("Tag: ${item.tag}")
                appendLine()
                appendLine("Metadata: $safeMeta")
                appendLine()
                appendLine("Data:")
                appendLine(safeData)
            }

            synchronized(fileLock) {
                dir.mkdirs()
                try {
                    tmpFile.writeText(content)
                    if (!tmpFile.renameTo(file)) {
                        tmpFile.copyTo(file, overwrite = true)
                        tmpFile.delete()
                    }
                } catch (e: Exception) {
                    runCatching { tmpFile.delete() }
                    throw e
                }
                pruneOldFiles(dir)
            }
            LogManager.logDebug("DLQ", "Dead letter saved to: ${file.absolutePath}")
        } catch (e: Exception) {
            LogManager.logWarn("DLQ", "Failed to save dead letter file: ${e.message}")
        }
    }

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("dlq_") && f.name.endsWith(".txt") } ?: return
        if (files.size <= MAX_DLQ_FILES) return
        // 按时间戳前缀与单调序号稳定排序淘汰，避免同秒 lastModified 精度导致误删新文件
        files
            .sortedWith(
                compareBy<File> { it.name.substringBeforeLast('_') }
                    .thenBy { it.name.substringAfterLast('_').removeSuffix(".txt").toLongOrNull() ?: 0L },
            )
            .take(files.size - MAX_DLQ_FILES)
            .forEach { runCatching { it.delete() } }
    }
}

data class DeadLetterItem(
    val originalItem: QueueItem,
    val errorMessage: String,
    val failedAt: Long,
    val retryCount: Int
)

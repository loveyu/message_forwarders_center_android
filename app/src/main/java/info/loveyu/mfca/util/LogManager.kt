package info.loveyu.mfca.util

import android.content.Context
import android.util.Log
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.process.M2mProcessManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class LogLevel(val androidPriority: Int, val tag: String) {
    DEBUG(Log.DEBUG, "D"),
    INFO(Log.INFO, "I"),
    WARN(Log.WARN, "W"),
    ERROR(Log.ERROR, "E")
}

/**
 * 日志条目结构（替代原来的字符串列表）。
 * level 在 LogManager.log() 时解析完毕，UI 层直接使用无需重复解析。
 */
data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val tag: String,
    val message: String,
    val contextJson: String? = null
) {
    /** 格式化字符串（用于复制到剪贴板） */
    val formatted: String = buildString {
        append("[$timestamp] [${level.tag}:$tag] $message")
        contextJson?.let { append(" $it") }
    }
}

/** 日志控制开关的统一只读快照，供首页与设置页同步展示。 */
data class LogControlState(
    val level: LogLevel = LogLevel.INFO,
    val isPaused: Boolean = false,
    val isFileLoggingEnabled: Boolean = false,
    val isAllLogcatEnabled: Boolean = false,
)

object LogManager {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    private val activeUiSubscribers = AtomicInteger(0)
    private val uiPublishScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 面向 UI 的日志状态流：后台无订阅者时跳过列表拷贝，有页面读取或开始收集时
     * 立即同步内存环形缓冲区中的待发布日志，避免长时间未打开页面后进入看到空列表。
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val logs: StateFlow<List<LogEntry>> =
        object : StateFlow<List<LogEntry>> {
            override val value: List<LogEntry>
                get() {
                    syncPendingLogsToUi()
                    return _logs.value
                }

            override val replayCache: List<List<LogEntry>>
                get() {
                    syncPendingLogsToUi()
                    return _logs.replayCache
                }

            override suspend fun collect(collector: FlowCollector<List<LogEntry>>): Nothing {
                activeUiSubscribers.incrementAndGet()
                try {
                    syncPendingLogsToUi()
                    _logs.collect(collector)
                } finally {
                    activeUiSubscribers.decrementAndGet()
                }
            }
        }

    private val _logLevel = MutableStateFlow(LogLevel.INFO)
    val logLevelFlow: StateFlow<LogLevel> = _logLevel.asStateFlow()

    private val _controlState = MutableStateFlow(LogControlState())
    val controlState: StateFlow<LogControlState> = _controlState.asStateFlow()

    /** 当为 true 时使用 println 输出（单元测试环境） */
    var logToStdout = false

    @Volatile
    private var isPaused = false
    private var currentLogLevel: LogLevel
        get() = _logLevel.value
        set(value) {
            _logLevel.value = value
            _controlState.update { it.copy(level = value) }
        }
    @Volatile
    private var isFileLoggingEnabled = false
    @Volatile
    private var isAllLogcatEnabled = false
    @Volatile
    private var maxLogLines = 1000

    private const val MAX_LOG_FILE_BYTES = 10L * 1024L * 1024L // 10MB 单文件上限
    private const val MAX_LOG_FILES = 10
    private const val UI_PUBLISH_MIN_INTERVAL_MS = 150L
    private const val UI_PUBLISH_MIN_INTERVAL_NS = UI_PUBLISH_MIN_INTERVAL_MS * 1_000_000L
    private var lastUiPublishNanos = 0L
    @Volatile
    private var hasPendingUiPublish = false
    private var uiPublishScheduled = false
    private var currentLogFileBytes = 0L

    private var logFile: File? = null
    private var logFileStream: FileOutputStream? = null
    private var logFileWriter: BufferedWriter? = null
    private var contextRef: WeakReference<Context>? = null
    private val fileLock = Any()

    // 串行后台文件日志写入线程（有界队列），避免 UI 主线程与业务热路径同步磁盘 IO
    private val fileLogExecutor =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(4096),
            { runnable ->
                Thread(runnable, "mfca-log-writer").apply { isDaemon = true }
            },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )

    // 线程安全的 DateTimeFormatter（替代非线程安全的 SimpleDateFormat）
    private val dateFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
    private val fileDateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
    private val exitFileDateFormat = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.getDefault())
        .withZone(ZoneId.systemDefault())

    // 环形缓冲：避免每条日志复制整个列表
    private val logBuffer = ArrayDeque<LogEntry>(1000)
    private val bufferLock = Any()

    // 自增 ID 计数器（提供稳定 key）
    private var logIdCounter = 0L
    private val idLock = Any()

    private fun nextId(): Long = synchronized(idLock) { ++logIdCounter }

    fun init(ctx: Context, prefs: Preferences) {
        contextRef = WeakReference(ctx.applicationContext)
        loadSettings(prefs)
    }

    fun loadSettings(prefs: Preferences) {
        val level = LogLevel.entries.find { it.name == prefs.logLevel } ?: LogLevel.INFO
        currentLogLevel = level
        isFileLoggingEnabled = prefs.logToFile
        isAllLogcatEnabled = prefs.logToLogcatAll
        maxLogLines = prefs.maxLogLines
        _controlState.update {
            it.copy(
                level = level,
                isFileLoggingEnabled = isFileLoggingEnabled,
                isAllLogcatEnabled = isAllLogcatEnabled,
            )
        }
        if (isFileLoggingEnabled) {
            scheduleStartFileLoggingIfNeeded()
        } else {
            scheduleStopFileLogging()
        }
    }

    fun log(level: LogLevel, tag: String, message: String, context: Any? = null) {
        if (isPaused) return
        if (level.androidPriority < currentLogLevel.androidPriority) return

        val now = Instant.now()
        val timestamp = dateFormat.format(now)
        val fileTimestamp = fileDateFormat.format(now)
        val contextJson = context?.let {
            try {
                JSONObject().put("context", it)
            } catch (e: Exception) {
                null
            }
        }

        if (isAllLogcatEnabled || level.androidPriority >= Log.WARN) {
            val logcatMsg = if (contextJson != null) "$message $contextJson" else message
            if (logToStdout) {
                println("[${level.tag}:$tag] $logcatMsg")
            } else {
                Log.println(level.androidPriority, tag, logcatMsg)
            }
        }

        // 构造 LogEntry（level 解析完毕，UI 层直接使用）
        val entry = LogEntry(
            id = nextId(),
            timestamp = timestamp,
            level = level,
            tag = tag,
            message = message,
            contextJson = contextJson?.toString()
        )

        // 环形缓冲写入；无 UI 订阅者时跳过 O(N) 列表拷贝，有订阅者时按短窗口合并刷新
        synchronized(bufferLock) {
            while (logBuffer.size >= maxLogLines) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(entry)
            publishLogsToUiIfNeededLocked()
        }

        // Write to file if enabled（文件格式不变）
        if (isFileLoggingEnabled) {
            val fileLine = if (contextJson != null) {
                "[$fileTimestamp] [${level.tag}:$tag] $message $contextJson"
            } else {
                "[$fileTimestamp] [${level.tag}:$tag] $message"
            }
            fileLogExecutor.execute { writeToFile(fileLine) }
        }
    }

    /**
     * 追加单条日志（供外部调用，如等级切换时追加提示）。
     * 绕过 currentLogLevel 过滤，直接追加。
     */
    fun appendLog(level: LogLevel, tag: String, message: String) {
        val now = Instant.now()
        val entry = LogEntry(
            id = nextId(),
            timestamp = dateFormat.format(now),
            level = level,
            tag = tag,
            message = message,
            contextJson = null
        )
        synchronized(bufferLock) {
            while (logBuffer.size >= maxLogLines) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(entry)
            publishLogsToUiIfNeededLocked(force = true)
        }
    }

    /** 返回当前内存环形缓冲区的最新完整快照（供调试 API 等按需读取）。 */
    fun getLogSnapshot(): List<LogEntry> = synchronized(bufferLock) { logBuffer.toList() }

    private fun syncPendingLogsToUi() {
        if (!hasPendingUiPublish) return
        synchronized(bufferLock) {
            if (!hasPendingUiPublish) return
            publishSnapshotLocked(System.nanoTime())
        }
    }

    private fun publishLogsToUiIfNeededLocked(force: Boolean = false) {
        hasPendingUiPublish = true
        if (!force && activeUiSubscribers.get() <= 0) return
        val nowNanos = System.nanoTime()
        val elapsedNanos = nowNanos - lastUiPublishNanos
        if (force || lastUiPublishNanos == 0L || elapsedNanos >= UI_PUBLISH_MIN_INTERVAL_NS) {
            publishSnapshotLocked(nowNanos)
            return
        }
        if (!uiPublishScheduled) {
            uiPublishScheduled = true
            val delayMs =
                ((UI_PUBLISH_MIN_INTERVAL_NS - elapsedNanos) / 1_000_000L + 1L)
                    .coerceIn(1L, UI_PUBLISH_MIN_INTERVAL_MS)
            uiPublishScope.launch {
                try {
                    delay(delayMs)
                } finally {
                    synchronized(bufferLock) {
                        uiPublishScheduled = false
                        if (hasPendingUiPublish && activeUiSubscribers.get() > 0) {
                            publishSnapshotLocked(System.nanoTime())
                        }
                    }
                }
            }
        }
    }

    private fun publishSnapshotLocked(nowNanos: Long) {
        hasPendingUiPublish = false
        lastUiPublishNanos = nowNanos
        _logs.value = logBuffer.toList()
    }

    fun log(tag: String, message: String) {
        log(LogLevel.INFO, tag, message)
    }

    fun logDebug(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)
    fun logInfo(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun logWarn(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun logError(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    fun clearLogs() {
        synchronized(bufferLock) {
            logBuffer.clear()
            hasPendingUiPublish = false
            lastUiPublishNanos = 0L
            _logs.value = emptyList()
        }
    }

    fun pauseLogs() {
        isPaused = true
        _controlState.update { it.copy(isPaused = true) }
    }

    fun resumeLogs() {
        isPaused = false
        _controlState.update { it.copy(isPaused = false) }
    }

    fun isPaused(): Boolean = isPaused

    fun isFileLoggingEnabled(): Boolean = isFileLoggingEnabled

    fun setFileLoggingEnabled(enabled: Boolean, prefs: Preferences) {
        isFileLoggingEnabled = enabled
        prefs.logToFile = enabled
        _controlState.update { it.copy(isFileLoggingEnabled = enabled) }
        if (enabled) {
            scheduleStartFileLoggingIfNeeded()
        } else {
            scheduleStopFileLogging()
        }
    }

    private fun scheduleStartFileLoggingIfNeeded() {
        fileLogExecutor.execute {
            if (isFileLoggingEnabled && logFileWriter == null) {
                startFileLogging()
            }
        }
    }

    private fun scheduleStopFileLogging() {
        fileLogExecutor.execute {
            if (!isFileLoggingEnabled && logFileWriter != null) {
                stopFileLogging()
            }
        }
    }

    fun setLogLevel(level: LogLevel, prefs: Preferences) {
        currentLogLevel = level
        prefs.logLevel = level.name
    }

    fun showToast(message: String) {
        val ctx = contextRef?.get() ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun getLogLevel(): LogLevel = currentLogLevel

    fun isDebugEnabled(): Boolean = currentLogLevel == LogLevel.DEBUG

    fun isLoggable(level: LogLevel): Boolean = !isPaused && level.androidPriority >= currentLogLevel.androidPriority

    fun setAllLogcatEnabled(enabled: Boolean, prefs: Preferences) {
        isAllLogcatEnabled = enabled
        prefs.logToLogcatAll = enabled
        _controlState.update { it.copy(isAllLogcatEnabled = enabled) }
    }

    fun isAllLogcatEnabled(): Boolean = isAllLogcatEnabled

    private fun startFileLogging() {
        synchronized(fileLock) {
            startFileLoggingLocked()
        }
    }

    private fun startFileLoggingLocked() {
        val ctx = contextRef?.get() ?: return
        if (logFileWriter != null) return
        val logDir = File(ctx.cacheDir, "logs")
        if (!logDir.exists()) {
            logDir.mkdirs()
        }

        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.getDefault())
            .withZone(ZoneId.systemDefault()).format(Instant.now())
        val nextFile = File(logDir, "log_$timestamp.txt")

        try {
            val stream = FileOutputStream(nextFile, true)
            val writer = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 8192)
            logFile = nextFile
            logFileStream = stream
            logFileWriter = writer
            currentLogFileBytes = nextFile.length()
            synchronized(bufferLock) {
                logBuffer.forEach { entry ->
                    val line = entry.formatted
                    writer.write(line)
                    writer.write("\n")
                    currentLogFileBytes += line.toByteArray(Charsets.UTF_8).size + 1
                }
            }
            writer.flush()
            pruneOldLogFiles(logDir)
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to start file logging", e)
        }
    }

    private fun stopFileLogging() {
        synchronized(fileLock) {
            stopFileLoggingLocked()
        }
    }

    private fun stopFileLoggingLocked() {
        try {
            logFileWriter?.close()
            logFileStream?.close()
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to stop file logging", e)
        } finally {
            logFileWriter = null
            logFileStream = null
            logFile = null
            currentLogFileBytes = 0L
        }
    }

    private fun writeToFile(line: String) {
        try {
            synchronized(fileLock) {
                // 在写路径内按 isFileLoggingEnabled 懒对齐开关状态，防止 DiscardOldestPolicy 丢弃启停控制任务
                if (!isFileLoggingEnabled) {
                    if (logFileWriter != null) stopFileLoggingLocked()
                    return
                }
                if (logFileWriter == null) {
                    startFileLoggingLocked()
                }
                val writer = logFileWriter ?: return
                writer.write(line)
                writer.write("\n")
                currentLogFileBytes += line.toByteArray(Charsets.UTF_8).size + 1
                if (currentLogFileBytes >= MAX_LOG_FILE_BYTES) {
                    rotateLogFileLocked()
                }
            }
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to write to log file", e)
        }
    }

    private fun rotateLogFileLocked() {
        val ctx = contextRef?.get() ?: return
        try {
            logFileWriter?.flush()
            logFileWriter?.close()
            logFileStream?.close()
        } catch (_: Exception) {
        } finally {
            logFileWriter = null
            logFileStream = null
            currentLogFileBytes = 0L
        }
        val logDir = File(ctx.cacheDir, "logs").apply { mkdirs() }
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.getDefault())
            .withZone(ZoneId.systemDefault()).format(Instant.now())
        val nextFile = File(logDir, "log_$timestamp.txt")
        val stream = FileOutputStream(nextFile, true)
        logFile = nextFile
        logFileStream = stream
        logFileWriter = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 8192)
        pruneOldLogFiles(logDir)
    }

    private fun pruneOldLogFiles(logDir: File) {
        val files = logDir.listFiles { f -> f.isFile && f.name.startsWith("log_") && f.name.endsWith(".txt") } ?: return
        if (files.size <= MAX_LOG_FILES) return
        val activeName = logFile?.name
        files.filter { it.name != activeName }
            .sortedBy { it.lastModified() }
            .take((files.size - MAX_LOG_FILES).coerceAtLeast(0))
            .forEach { runCatching { it.delete() } }
    }

    /**
     * 由统一 Ticker 在每个 tick 末尾调用，批量 flush 日志文件缓冲。
     * 避免每条日志都触发磁盘 I/O。
     */
    fun flush() {
        fileLogExecutor.execute {
            flushNow()
        }
    }

    private fun drainFileLogQueueIfNeeded() {
        if (Thread.currentThread().name == "mfca-log-writer") return
        runCatching { fileLogExecutor.submit {}.get(1_000L, TimeUnit.MILLISECONDS) }
    }

    /** 同步刷出日志文件缓冲（供调试 API 读取/列举日志文件前确保最新内容已落盘）。 */
    fun flushNow() {
        drainFileLogQueueIfNeeded()
        try {
            synchronized(fileLock) {
                logFileWriter?.flush()
            }
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to flush log file", e)
        }
    }

    fun flushAndSync() {
        drainFileLogQueueIfNeeded()
        try {
            synchronized(fileLock) {
                logFileWriter?.flush()
                logFileStream?.fd?.sync()
            }
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to flush and sync log file", e)
        }
    }

    fun writeExitEventSync(
        ctx: Context,
        event: String,
        reason: String,
        throwable: Throwable? = null,
        extras: Map<String, String> = emptyMap()
    ): String? {
        val exitDir = File(ctx.cacheDir, "logs/exit")
        if (!exitDir.exists()) {
            exitDir.mkdirs()
        }

        val file = File(exitDir, "exit_${exitFileDateFormat.format(Instant.now())}.log")
        val recentLogs = synchronized(bufferLock) { logBuffer.takeLast(200) }
        val content = buildString {
            appendLine("time=${fileDateFormat.format(Instant.now())}")
            appendLine("event=$event")
            appendLine("reason=${SensitiveRedactor.redactText(reason)}")
            extras.toSortedMap().forEach { (key, value) ->
                val safeValue =
                    if (SensitiveRedactor.isSensitiveHeader(key)) {
                        "***"
                    } else {
                        SensitiveRedactor.redactText(value)
                    }
                appendLine("$key=$safeValue")
            }
            throwable?.let {
                appendLine()
                appendLine("stacktrace:")
                appendLine(SensitiveRedactor.redactText(Log.getStackTraceString(it)))
            }
            appendLine()
            appendLine("recentLogs:")
            recentLogs.forEach { entry ->
                appendLine(entry.formatted)
            }
        }

        return try {
            FileOutputStream(file, false).use { stream ->
                OutputStreamWriter(stream, Charsets.UTF_8).use { writer ->
                    writer.write(content)
                    writer.flush()
                    stream.fd.sync()
                }
            }
            flushAndSync()
            file.absolutePath
        } catch (e: Exception) {
            Log.e("LogManager", "Failed to write exit event log", e)
            null
        }
    }

    fun saveLogsToFile(ctx: Context): String? {
        val logDir = File(ctx.cacheDir, "logs")
        if (!logDir.exists()) {
            logDir.mkdirs()
        }

        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.getDefault())
            .withZone(ZoneId.systemDefault()).format(Instant.now())
        val file = File(logDir, "log_$timestamp.log")

        try {
            val logsCopy = synchronized(bufferLock) { logBuffer.toList() }
            file.writeText(logsCopy.joinToString("\n") { it.formatted })
            return file.absolutePath
        } catch (e: Exception) {
            return null
        }
    }

    fun getLogsDir(ctx: Context): File {
        val logDir = File(ctx.cacheDir, "logs")
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
        return logDir
    }

    /** 返回当前正在写入的持久化日志文件（未开启文件日志时返回 null）。 */
    fun getActiveLogFile(): File? = synchronized(fileLock) { logFile }

    /** 安全清空当前正在写入的持久化日志文件（截断为 0 字节并重开写入流）。 */
    fun clearActiveLogFile(): Boolean =
        synchronized(fileLock) {
            val target = logFile ?: return false
            try {
                logFileWriter?.close()
                logFileStream?.close()
            } catch (_: Exception) {
            } finally {
                logFileWriter = null
                logFileStream = null
                currentLogFileBytes = 0L
            }
            return try {
                FileOutputStream(target, false).close()
                val stream = FileOutputStream(target, true)
                logFileStream = stream
                logFileWriter = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 8192)
                true
            } catch (e: Exception) {
                Log.e("LogManager", "Failed to clear active log file", e)
                false
            }
        }

    /** 安全删除当前正在写入的持久化日志文件；若文件日志仍开启则自动创建新文件继续记录。 */
    fun deleteActiveLogFile(): Boolean {
        return synchronized(fileLock) {
            val target = logFile ?: return false
            stopFileLoggingLocked()
            val deleted = target.delete()
            if (isFileLoggingEnabled) {
                startFileLoggingLocked()
            }
            deleted
        }
    }

    fun clearAllLogs(ctx: Context) {
        clearLogs()
        val activeNativePaths = hashSetOf<String>()
        if (M2mProcessManager.isRunning()) {
            M2mProcessManager.getLastLogFiles()?.let { (out, err) ->
                runCatching { activeNativePaths += out.canonicalPath }
                runCatching { activeNativePaths += err.canonicalPath }
            }
        }
        if (M2mBridgeProcessManager.isRunning()) {
            M2mBridgeProcessManager.getLastLogFiles()?.let { (out, err) ->
                runCatching { activeNativePaths += out.canonicalPath }
                runCatching { activeNativePaths += err.canonicalPath }
            }
        }
        synchronized(fileLock) {
            stopFileLoggingLocked()
            deleteRecursive(File(ctx.cacheDir, "logs"))
            deleteRecursive(File(ctx.cacheDir, "vpn"), truncateOnlyPaths = activeNativePaths)
            val extDir = ctx.getExternalFilesDir(null)
            if (extDir != null) {
                deleteRecursive(File(extDir, "logs"))
                deleteRecursive(File(extDir, "vpn_debug"))
            }
        }
    }

    private fun deleteRecursive(dir: File, truncateOnlyPaths: Set<String> = emptySet()) {
        if (!dir.exists()) return
        var keptActive = false
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                deleteRecursive(file, truncateOnlyPaths)
                if (file.exists()) keptActive = true
            } else {
                val canon = runCatching { file.canonicalPath }.getOrNull()
                if (canon != null && canon in truncateOnlyPaths) {
                    runCatching { FileOutputStream(file, false).close() }
                    keptActive = true
                } else {
                    file.delete()
                }
            }
        }
        if (!keptActive) {
            dir.delete()
        }
    }
}

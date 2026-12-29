package info.loveyu.mfca.output.file

import android.content.Context
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.StoragePathResolver
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 文件输出
 *
 * 路径协议:
 * - data:// - 应用私有数据目录 (context.getExternalFilesDir)
 * - cache:// - 应用缓存目录
 * - sdcard:// - 外部存储卡目录
 * - file:// - 文件系统绝对路径
 *
 * fileName 支持变量:
 * - 时间变量: {yyyy} {yy} {MM} {dd} {HH} {mm} {ss} {SSS} {timestamp}
 * - QueueItem 变量: {id} {meta.xxx} (从 metadata 中读取 key xxx)
 *
 * options:
 * - autoExtension (bool) 仅在未设置 fileName 或为空时生效，自动添加 .dat 扩展名
 * - append (bool) 追加写入，与 overwrite 冲突；append 模式默认启用 8KB 缓冲
 * - overwrite (bool) 覆盖写入，与 append 冲突
 * - lock (bool) 是否加锁写入，默认 true
 * - eof (string) 写入数据后追加的字符串，默认 null 不追加
 * - buffer (int) 缓冲大小(bytes)，仅 append 模式生效；默认 8192
 * - bufferMaxIdle (duration) handle 空闲超时，超时后关闭；格式 "5m"(默认), "30s", "1h"
 */
class FileOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config
    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    // 缓冲句柄映射：key = resolved file path
    private val handles = ConcurrentHashMap<String, BufferedFileHandle>()
    @Volatile private var closed = false

    // 缓冲配置（send 时从 options 解析，相同 output 的配置固定）
    @Volatile private var configuredBufferSize: Int? = null
    @Volatile private var configuredMaxIdleMs: Long = 5 * 60 * 1000L // 默认 5 分钟

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        if (!isAvailable()) {
            LogManager.logDebug("FILE", "[$name] Skipping: network conditions not met")
            callback?.invoke(false)
            return
        }
        try {
            val basePath = StoragePathResolver.resolvePath(context, config.basePath ?: "data://output")
            val options = config.options ?: emptyMap()

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("FILE", "send() - name=$name, itemId=${item.id}, basePath=$basePath")
            }

            val dir = File(basePath)
            if (!dir.exists() && !dir.mkdirs()) {
                LogManager.logError("INTERNAL", "FileOutput [$name]: failed to create directory: ${dir.absolutePath}")
                callback?.invoke(false)
                return
            }

            val fileName = resolveFileName(config.fileName, item, options)
            val file = StoragePathResolver.resolveChildSafely(dir, fileName)

            val useLock = options["lock"] as? Boolean ?: true
            val eof = options["eof"] as? String
            val append = options["append"] as? Boolean ?: false
            val overwrite = options["overwrite"] as? Boolean ?: false
            val bufferSizeOpt = (options["buffer"] as? Number)?.toInt()
            val maxIdleMs = parseDuration(options["bufferMaxIdle"] ?: "5m")

            val dataToWrite = if (eof != null) {
                item.data + eof.toByteArray(Charsets.UTF_8)
            } else {
                item.data
            }

            val writeMode = when {
                overwrite && append -> {
                    LogManager.logWarn("INTERNAL", "FileOutput [$name]: append and overwrite conflict, using overwrite")
                    WriteMode.OVERWRITE
                }
                append -> WriteMode.APPEND
                overwrite -> WriteMode.OVERWRITE
                else -> WriteMode.CREATE
            }

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("FILE", "[$name] writeMode=$writeMode, file=${file.name}, dataLen=${dataToWrite.size}, useLock=$useLock")
            }

            if (writeMode == WriteMode.CREATE && file.exists()) {
                LogManager.logWarn("INTERNAL", "FileOutput [$name]: file already exists: ${file.absolutePath}")
                callback?.invoke(false)
                return
            }

            // 缓冲写入路径：append + 正数 bufferSize（buffer <= 0 走无缓冲写入）
            val effectiveBufferSize = when {
                bufferSizeOpt != null -> bufferSizeOpt.takeIf { it > 0 }
                append -> 8192 // append 模式默认 8KB 缓冲
                else -> null
            }

            if (!closed && writeMode == WriteMode.APPEND && effectiveBufferSize != null) {
                // 更新类级别的缓冲配置（首次写入时确定）
                if (configuredBufferSize == null) configuredBufferSize = effectiveBufferSize
                if (configuredMaxIdleMs == 5 * 60 * 1000L) configuredMaxIdleMs = maxIdleMs

                val resolvedPath = file.absolutePath
                // 若获取到的句柄恰巧已被 flushAll 关闭回收，则重建新句柄，避免脱管 FD 泄漏
                var written = false
                for (attempt in 0 until 3) {
                    if (closed) break
                    val handle =
                        handles[resolvedPath] ?: run {
                            evictOldestHandleIfNeeded()
                            handles.computeIfAbsent(resolvedPath) {
                                BufferedFileHandle(resolvedPath, effectiveBufferSize, name)
                            }
                        }
                    if (closed) {
                        if (handles.remove(resolvedPath, handle)) {
                            handle.close()
                        }
                        break
                    }
                    if (handle.writeIfOpen(dataToWrite)) {
                        written = true
                        // 写入后若实例已关闭，立即落盘关闭该游离句柄防止 8KB 缓冲永久丢失
                        if (closed && handles.remove(resolvedPath, handle)) {
                            handle.close()
                        }
                        break
                    }
                    handles.remove(resolvedPath, handle)
                }
                if (!written) {
                    writeWithLock(file, dataToWrite, WriteMode.APPEND)
                }
                LogManager.logDebug("FILE", "Buffered write via $name: $resolvedPath (buffered ${dataToWrite.size} bytes)")
                callback?.invoke(true)
                return
            }

            // 直接写入路径（无缓冲）
            when {
                useLock -> writeWithLock(file, dataToWrite, writeMode)
                writeMode == WriteMode.APPEND -> file.appendBytes(dataToWrite)
                else -> file.writeBytes(dataToWrite)
            }

            LogManager.logDebug("INTERNAL", "Written to file via $name: ${file.absolutePath} (${writeMode.name.lowercase()}, ${dataToWrite.size} bytes)")
            callback?.invoke(true)
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "File write failed: $name - ${e.message}")
            callback?.invoke(false)
        }
    }

    private enum class WriteMode {
        CREATE, APPEND, OVERWRITE
    }

    /**
     * 解析文件名，支持时间变量和 QueueItem 变量
     */
    private fun resolveFileName(configFileName: String?, item: QueueItem, options: Map<String, Any>): String {
        if (!configFileName.isNullOrBlank()) {
            return expandVariables(configFileName, item)
        }

        // 默认文件名：追加单调自增序号避免同毫秒突发写入碰撞失败
        val timestamp = System.currentTimeMillis()
        val seq = fileNameSequence.incrementAndGet()
        val extension = if (options["autoExtension"] == true) ".dat" else ""
        return "msg_${timestamp}_$seq$extension"
    }

    /**
     * 展开文件名中的变量
     * 时间变量: {yyyy} {yy} {MM} {dd} {HH} {mm} {ss} {SSS} {timestamp}
     * QueueItem 变量: {id} {meta.xxx}
     */
    private fun expandVariables(template: String, item: QueueItem): String {
        val now = Date()
        val sdfCache = mutableMapOf<String, SimpleDateFormat>()

        return VARIABLE_REGEX.replace(template) { match ->
            val key = match.groupValues[1]
            when (key) {
                "timestamp" -> System.currentTimeMillis().toString()
                "id" -> item.id.toString()
                else -> {
                    // 尝试从 meta.xxx 格式中读取 metadata
                    if (key.startsWith("meta.")) {
                        val metaKey = key.removePrefix("meta.")
                        item.metadata[metaKey] ?: ""
                    } else {
                        // 尝试作为日期格式
                        try {
                            val sdf = sdfCache.getOrPut(key) { SimpleDateFormat(key, Locale.getDefault()) }
                            sdf.format(now)
                        } catch (e: Exception) {
                            ""
                        }
                    }
                }
            }
        }
    }

    private val fileWriteLocks = Array(16) { Any() }

    private fun fileLockFor(path: String): Any =
        fileWriteLocks[(path.hashCode() and Int.MAX_VALUE) % fileWriteLocks.size]

    private fun writeWithLock(file: File, data: ByteArray, mode: WriteMode) {
        val append = mode == WriteMode.APPEND
        // 使用进程内按路径条纹锁，避免同进程多线程 FileChannel.lock() 抛出 OverlappingFileLockException
        synchronized(fileLockFor(file.canonicalPath)) {
            FileOutputStream(file, append).use { fos ->
                fos.write(data)
                fos.flush()
            }
        }
    }

    /**
     * 按 resolved path 独立缓冲的写入句柄（字节流缓冲，避免 UTF-8 转换破坏二进制数据）。
     */
    private class BufferedFileHandle(
        private val resolvedPath: String,
        private val bufferSize: Int,
        private val outputName: String,
    ) {
        private var outputStream: java.io.BufferedOutputStream? = null
        private var openedDev: Long = -1L
        private var openedIno: Long = -1L
        @Volatile var lastAccessMs: Long = MonotonicClock.elapsedRealtimeMs()
        var isDirty: Boolean = false
        private var closed: Boolean = false
        private val lock = Any()

        /** 写入数据；若该句柄已被回收关闭则返回 false，由调用方重建新句柄，杜绝脱管 FD 泄漏。 */
        fun writeIfOpen(data: ByteArray): Boolean {
            synchronized(lock) {
                if (closed) return false
                // 校验目标路径未被删除或轮转替换（inode 变化时关闭旧流重建）
                if (outputStream != null && openedIno != -1L) {
                    val currentStat = runCatching { android.system.Os.stat(resolvedPath) }.getOrNull()
                    if (currentStat == null || currentStat.st_dev != openedDev || currentStat.st_ino != openedIno) {
                        runCatching { outputStream?.close() }
                        outputStream = null
                        openedDev = -1L
                        openedIno = -1L
                        isDirty = false
                    }
                }
                val os = outputStream ?: run {
                    val f = File(resolvedPath)
                    f.parentFile?.mkdirs()
                    val fos = FileOutputStream(f, true)
                    val st = runCatching { android.system.Os.fstat(fos.fd) }.getOrNull()
                    openedDev = st?.st_dev ?: -1L
                    openedIno = st?.st_ino ?: -1L
                    java.io.BufferedOutputStream(fos, bufferSize).also {
                        outputStream = it
                    }
                }
                os.write(data)
                isDirty = true
                lastAccessMs = MonotonicClock.elapsedRealtimeMs()
                return true
            }
        }

        fun flushIfDirty() {
            synchronized(lock) {
                if (!isDirty) return
                try {
                    outputStream?.flush()
                    isDirty = false
                    LogManager.logDebug("FILE", "Flushed buffer via $outputName to: $resolvedPath")
                } catch (e: Exception) {
                    LogManager.logWarn("FILE", "Failed to flush buffer via $outputName: $resolvedPath - ${e.message}")
                }
            }
        }

        fun closeIfIdle(maxIdleMs: Long): Boolean {
            synchronized(lock) {
                flushIfDirty()
                val idle = MonotonicClock.elapsedRealtimeMs() - lastAccessMs
                if (idle <= maxIdleMs) return false
                closed = true
                runCatching { outputStream?.close() }
                outputStream = null
                openedDev = -1L
                openedIno = -1L
                return true
            }
        }

        fun close() {
            synchronized(lock) {
                flushIfDirty()
                closed = true
                try {
                    outputStream?.close()
                } catch (e: Exception) {
                    LogManager.logDebug("FILE", "Error closing stream via $outputName: $resolvedPath - ${e.message}")
                }
                outputStream = null
                openedDev = -1L
                openedIno = -1L
            }
        }
    }

    /**
     * 刷新所有缓冲句柄并清理空闲句柄。
     * 由 ForwardService tick 周期调用。
     */
    fun flushAll() {
        val maxIdle = configuredMaxIdleMs
        handles.entries.removeIf { (path, handle) ->
            val closed = handle.closeIfIdle(maxIdle)
            if (closed) {
                LogManager.logDebug("FILE", "Closed idle handle for $name: $path")
            }
            closed
        }
    }

    /** 关闭并释放所有缓冲句柄（供 OutputManager.clear 调用）。 */
    fun closeAll() {
        closed = true
        val snapshot = handles.values.toList()
        handles.clear()
        snapshot.forEach { it.close() }
    }

    override fun shutdown() {
        closeAll()
    }

    /**
     * 解析 duration 字符串，如 "5m", "30s", "1h"
     */
    private fun parseDuration(value: Any?): Long {
        val str = value?.toString()?.trim() ?: return 5 * 60 * 1000L
        if (str.isEmpty()) return 5 * 60 * 1000L
        return try {
            val firstNonDigit = str.indexOfFirst { !it.isDigit() }
            val numStr = if (firstNonDigit == -1) str else str.substring(0, firstNonDigit)
            val number = numStr.toLongOrNull() ?: return 300_000L
            when {
                str.endsWith("ms") -> number
                str.endsWith("s") -> number * 1000L
                str.endsWith("m") -> number * 60 * 1000L
                str.endsWith("h") -> number * 60 * 60 * 1000L
                str.endsWith("d") -> number * 24 * 60 * 60 * 1000L
                else -> number
            }
        } catch (e: Exception) {
            5 * 60 * 1000L
        }
    }

    private fun evictOldestHandleIfNeeded() {
        while (handles.size >= MAX_OPEN_HANDLES) {
            val oldest = handles.entries.minByOrNull { it.value.lastAccessMs } ?: return
            if (handles.remove(oldest.key, oldest.value)) {
                oldest.value.close()
                LogManager.logDebug("FILE", "Evicted oldest open handle for $name: ${oldest.key}")
            }
        }
    }

    companion object {
        private const val MAX_OPEN_HANDLES = 64
        private val fileNameSequence = java.util.concurrent.atomic.AtomicLong(0L)
        private val VARIABLE_REGEX = Regex("""\{(\w[\w.]*)\}""")
    }
}

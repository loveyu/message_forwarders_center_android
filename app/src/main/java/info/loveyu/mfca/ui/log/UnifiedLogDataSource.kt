package info.loveyu.mfca.ui.log

import android.content.Context
import info.loveyu.mfca.input.Udp2RawInput
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.models.LogLine
import info.loveyu.mfca.m2m.models.LogSource
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import java.io.File
import java.io.RandomAccessFile

/** 统一日志中心支持的全部日志来源。 */
enum class UnifiedLogSource(val label: String) {
    SYSTEM("系统"),
    M2M("m2m"),
    BRIDGE("Bridge"),
    SYNCTHING("Syncthing"),
    UDP2RAW("udp2raw"),
    ;

    companion object {
        fun fromName(raw: String?): UnifiedLogSource =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}

/** 单个文件型日志源的轮询快照。 */
internal data class FileLogSnapshot(
    val lines: List<LogLine>,
    val isRunning: Boolean,
    val hasEverStarted: Boolean,
    val fingerprint: String,
)

/** 统一日志中心数据源：聚合系统日志、m2m、Bridge、Syncthing 与 udp2raw 日志读取与清空。 */
internal object UnifiedLogDataSource {
    private const val MAX_TAIL_BYTES = 512L * 1024L

    /** 枚举当前配置及历史磁盘目录中所有 udp2raw 实例名（并合并传入的指定实例名）。 */
    fun listUdp2RawNames(context: Context, initialName: String?): List<String> {
        val names = linkedSetOf<String>()
        initialName?.trim()?.takeIf { it.isNotEmpty() }?.let { names.add(it) }
        ForwardService.currentConfig?.inputs?.udp2raw.orEmpty().forEach { cfg ->
            cfg.name.trim().takeIf { it.isNotEmpty() }?.let { names.add(it) }
        }
        val runtimeDir = File(context.applicationContext.filesDir, "udp2raw/runtime")
        runtimeDir.listFiles()?.forEach { child ->
            if (child.isDirectory && File(child, "udp2raw.log").isFile) {
                val dirName = child.name
                if (names.none { SensitiveRedactor.sanitizeSafeFileName(it) == dirName }) {
                    names.add(dirName)
                }
            }
        }
        return names.toList()
    }

    private fun resolveUdp2RawLogFile(context: Context, name: String): File? {
        Udp2RawInput.getLogFile(name)?.let { return it }
        val runtimeDir = File(context.applicationContext.filesDir, "udp2raw/runtime")
        val sanitized = SensitiveRedactor.sanitizeSafeFileName(name)
        val candidate = File(runtimeDir, "$sanitized/udp2raw.log")
        return candidate.takeIf { it.isFile }
    }

    /** 检查文件型日志源当前指纹及运行态；若指纹未变则不重新读磁盘，返回 `null` 表示无需刷新行列表。 */
    fun pollFileSource(
        context: Context,
        source: UnifiedLogSource,
        udp2rawName: String?,
        previousFingerprint: String?,
    ): Pair<Boolean, FileLogSnapshot?> {
        return when (source) {
            UnifiedLogSource.SYSTEM -> false to null
            UnifiedLogSource.M2M, UnifiedLogSource.BRIDGE -> {
                val m2mSrc = if (source == UnifiedLogSource.M2M) LogSource.M2M else LogSource.BRIDGE
                val running =
                    if (m2mSrc == LogSource.M2M) M2mProcessManager.isRunning() else M2mBridgeProcessManager.isRunning()
                val files =
                    if (m2mSrc == LogSource.M2M) M2mProcessManager.getLastLogFiles() else M2mBridgeProcessManager.getLastLogFiles()
                if (files == null) {
                    val fp = "none"
                    if (fp == previousFingerprint) return running to null
                    return running to FileLogSnapshot(emptyList(), running, false, fp)
                }
                val (stdout, stderr) = files
                val fp = "${stdout.lastModified()}:${stdout.length()}|${stderr.lastModified()}:${stderr.length()}"
                if (fp == previousFingerprint) return running to null
                val out = mutableListOf<LogLine>()
                readTailLines(stdout).mapTo(out) { LogLine(it, isStderr = false) }
                readTailLines(stderr).mapTo(out) { LogLine(it, isStderr = true) }
                running to FileLogSnapshot(out, running, true, fp)
            }
            UnifiedLogSource.SYNCTHING -> {
                val (running, loaded) = SyncthingPluginManager.getLightweightRuntimeState(context)
                val logFile = SyncthingPaths.logFile(context)
                if (!logFile.exists()) {
                    val fp = "none"
                    if (fp == previousFingerprint) return running to null
                    return running to FileLogSnapshot(emptyList(), running, loaded || running, fp)
                }
                val fp = "${logFile.lastModified()}:${logFile.length()}"
                if (fp == previousFingerprint) return running to null
                val lines =
                    readTailLines(logFile).map { text ->
                        val isErr = text.contains(" ERR ") || text.contains(" WRN ") || text.contains(" FTL ")
                        LogLine(text, isStderr = isErr)
                    }
                running to FileLogSnapshot(lines, running, true, fp)
            }
            UnifiedLogSource.UDP2RAW -> {
                val name = udp2rawName?.trim().orEmpty()
                val logFile = if (name.isNotEmpty()) resolveUdp2RawLogFile(context, name) else null
                if (logFile == null || !logFile.exists()) {
                    val fp = "none:$name"
                    if (fp == previousFingerprint) return false to null
                    return false to FileLogSnapshot(emptyList(), false, false, fp)
                }
                val mod = logFile.lastModified()
                val running = Udp2RawInput.isInstanceRunning(name)
                val fp = "$name:$mod:${logFile.length()}"
                if (fp == previousFingerprint) return running to null
                val lines = readTailLines(logFile).map { LogLine(it, isStderr = false) }
                running to FileLogSnapshot(lines, running, true, fp)
            }
        }
    }

    /** 清空指定来源的日志。 */
    fun clearSource(context: Context, source: UnifiedLogSource, udp2rawName: String?): Result<Unit> =
        runCatching {
            when (source) {
                UnifiedLogSource.SYSTEM -> LogManager.clearLogs()
                UnifiedLogSource.M2M -> {
                    M2mProcessManager.getLastLogFiles()?.let { (out, err) ->
                        out.writeText("")
                        err.writeText("")
                    }
                }
                UnifiedLogSource.BRIDGE -> {
                    M2mBridgeProcessManager.getLastLogFiles()?.let { (out, err) ->
                        out.writeText("")
                        err.writeText("")
                    }
                }
                UnifiedLogSource.SYNCTHING -> {
                    val f = SyncthingPaths.logFile(context)
                    if (f.exists()) f.writeText("")
                }
                UnifiedLogSource.UDP2RAW -> {
                    val name = udp2rawName?.trim().orEmpty()
                    if (name.isNotEmpty()) {
                        resolveUdp2RawLogFile(context, name)?.takeIf { it.exists() }?.writeText("")
                    }
                }
            }
        }

    fun readTailLines(file: File, maxBytes: Long = MAX_TAIL_BYTES): List<String> {
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len <= 0L) return@use emptyList()
                val start = (len - maxBytes).coerceAtLeast(0L)
                val buf = ByteArray((len - start).toInt())
                raf.seek(start)
                raf.readFully(buf)
                val rawLines = String(buf, Charsets.UTF_8).lines()
                val trimmed = if (start > 0L && rawLines.size > 1) rawLines.drop(1) else rawLines
                trimmed.filter { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }
}

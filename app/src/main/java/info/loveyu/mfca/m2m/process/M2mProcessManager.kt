package info.loveyu.mfca.m2m.process

import android.content.Context
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.geo.GeoFileManager
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.util.M2mPortConflictException
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import info.loveyu.mfca.plugin.M2mPluginCore
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

object M2mProcessManager {
    data class RunningCore(
        val candidateName: String,
        val core: M2mPluginCore,
        val generation: Long,
        val apiPort: Int,
        val apiSecret: String,
        val workingDirectory: File,
        val stdoutLogFile: File,
        val stderrLogFile: File,
        @Volatile var stopping: Boolean = false,
    )

    @Volatile private var runningCore: RunningCore? = null
    @Volatile private var lastLogFiles: Pair<File, File>? = null
    private val lifecycleLock = Any()
    private val generationCounter = AtomicLong(0L)
    @Volatile
    internal var closeAllConnectionsHook: (Int, String) -> Result<Unit> = { port, secret ->
        M2mRuntimeApiClient.closeAllConnections(port, secret)
    }

    fun getLastLogFiles(): Pair<File, File>? = lastLogFiles
    fun isRunning(): Boolean = current() != null

    /**
     * 通过 JNI 直接读取当前运行核心的原子流量计数 `[upRate, downRate, upTotal, downTotal]`。
     * 未运行或加载旧版 .so 时返回 null。
     */
    fun queryTrafficStats(): LongArray? = current()?.core?.getTrafficStats()

    fun current(): RunningCore? {
        val current = runningCore ?: return null
        if (current.core.isRunning()) {
            return current
        }
        runningCore = null
        return null
    }

    /** 预分配下一次启动的生命周期代次，供调用方在进入 [start] 前记录以精准绑定停机归属。 */
    fun reserveGeneration(): Long = synchronized(lifecycleLock) {
        stopLocked(expectedGeneration = null)
        generationCounter.incrementAndGet()
    }

    fun start(
        context: Context,
        artifacts: PreparedM2mArtifacts,
        generation: Long? = null,
        onUnexpectedExit: (exitCode: Int, tail: String) -> Unit,
    ): Result<RunningCore> {
        return runCatching {
            val startGen =
                generation ?: synchronized(lifecycleLock) {
                    stopLocked(expectedGeneration = null)
                    generationCounter.incrementAndGet()
                }
            if (generationCounter.get() != startGen) {
                throw IllegalStateException("m2m startup cancelled by concurrent stop")
            }

            val workDir = File(context.filesDir, "vpn/runtime/${sanitize(artifacts.candidate.name)}").apply {
                mkdirs()
            }
            // Copy cached geo data files to the working directory so the mihomo core
            // can find them at the relative paths specified in the source config.
            copyGeoFiles(context, workDir)
            val logDir = File(context.cacheDir, "vpn/${sanitize(artifacts.candidate.name)}").apply {
                mkdirs()
            }
            val stdoutLog = File(logDir, "m2m.stdout.log").apply { writeText("") }
            val stderrLog = File(logDir, "m2m.stderr.log").apply { writeText("") }
            lastLogFiles = Pair(stdoutLog, stderrLog)
            LogManager.logInfo(
                "VPN",
                "Starting m2m plugin for ${artifacts.candidate.name}: plugin=${artifacts.coreFilePath}, profile=${artifacts.profileFilePath}, workDir=${workDir.absolutePath}",
            )

            val core = M2mPluginCore()
            core.load(artifacts.coreFilePath)
            // 若在准备与加载阶段已被并发 stop() 打断，直接中止不拉起孤儿核心
            if (generationCounter.get() != startGen) {
                throw IllegalStateException("m2m startup cancelled by concurrent stop")
            }
            val ret = core.start(buildArgs(workDir = workDir, profileFile = File(artifacts.profileFilePath)), stdoutLog.absolutePath)
            if (ret != 0) {
                throw IllegalStateException("m2m plugin start failed (code $ret): ${readFailureOutput(stdoutLog, stderrLog)}")
            }
            try {
                // Enable socket protector AFTER start so the hook survives nativeStart() reinitialization
                if (M2mPluginCore.socketProtector != null) {
                    core.setSocketProtector(true)
                }
                Thread.sleep(300)
                if (!core.isRunning()) {
                    throw IllegalStateException("m2m exited immediately: ${readFailureOutput(stdoutLog, stderrLog)}")
                }
                waitForPortsReady(core, artifacts.localProxyPort, artifacts.apiPort, startGen, stdoutLog, stderrLog)
            } catch (e: Exception) {
                // 启动后等待就绪失败时务必停止已启动的 native core，防止端口被永久占用
                runCatching { closeAllConnectionsIfReady(artifacts.apiPort, artifacts.apiSecret) }
                runCatching { core.stop() }
                throw e
            }

            val running =
                synchronized(lifecycleLock) {
                    if (generationCounter.get() != startGen) {
                        runCatching { closeAllConnectionsIfReady(artifacts.apiPort, artifacts.apiSecret) }
                        runCatching { core.stop() }
                        throw IllegalStateException("m2m startup cancelled by concurrent stop")
                    }
                    RunningCore(
                        candidateName = artifacts.candidate.name,
                        core = core,
                        generation = startGen,
                        apiPort = artifacts.apiPort,
                        apiSecret = artifacts.apiSecret,
                        workingDirectory = workDir,
                        stdoutLogFile = stdoutLog,
                        stderrLogFile = stderrLog,
                    ).also { runningCore = it }
                }

            Thread {
                while (!running.stopping && core.isRunning()) {
                    Thread.sleep(1000)
                }
                if (!running.stopping) {
                    val tail = readFailureOutput(stdoutLog, stderrLog)
                    synchronized(lifecycleLock) {
                        if (runningCore === running) {
                            runningCore = null
                        }
                    }
                    onUnexpectedExit(-1, tail)
                }
            }.apply {
                isDaemon = true
                name = "m2m-watch-${sanitize(artifacts.candidate.name)}"
                start()
            }
            running
        }
    }

    fun stop(expectedGeneration: Long? = null): String? = synchronized(lifecycleLock) {
        stopLocked(expectedGeneration)
    }

    private fun stopLocked(expectedGeneration: Long?): String? {
        val current = runningCore
        if (expectedGeneration != null) {
            if (current != null && current.generation != expectedGeneration) {
                return null
            }
            if (current == null && generationCounter.get() != expectedGeneration) {
                return null
            }
        }
        // 递增代次，令任何在途 start() 感知并主动回滚，避免并发停机扑空留下孤儿核心
        generationCounter.incrementAndGet()
        if (current == null) return null
        current.stopping = true
        runningCore = null
        LogManager.logInfo("VPN", "Stopping m2m for ${current.candidateName}")
        closeAllConnectionsIfReady(current.apiPort, current.apiSecret)
        current.core.stop()
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline && current.core.isRunning()) {
            Thread.sleep(100)
        }
        return current.candidateName
    }

    internal fun closeAllConnectionsIfReady(apiPort: Int, apiSecret: String) {
        if (apiPort <= 0) return
        closeAllConnectionsHook(apiPort, apiSecret)
            .onSuccess { LogManager.logInfo("VPN", "Closed all active m2m connections before core stop") }
            .onFailure { e -> LogManager.logWarn("VPN", "Failed to close active m2m connections before stop: ${e.message}") }
    }

    internal fun buildArgs(workDir: File, profileFile: File): List<String> {
        return listOf(
            "-d",
            workDir.absolutePath,
            "-f",
            profileFile.absolutePath,
        )
    }

    private fun readFailureOutput(stdoutLog: File, stderrLog: File, maxChars: Int = 1200): String {
        val merged = buildString {
            append(stdoutLog.readTailOrEmpty(maxChars))
            if (isNotBlank() && stderrLog.length() > 0) {
                append('\n')
            }
            append(stderrLog.readTailOrEmpty(maxChars))
        }.trim()
        return merged.ifBlank { "no output" }
    }

    private fun File.readTailOrEmpty(maxChars: Int = 1200): String {
        if (!exists()) return ""
        return runCatching {
            val maxBytes = (maxChars * 4L).coerceAtLeast(4096L)
            java.io.RandomAccessFile(this, "r").use { raf ->
                val len = raf.length()
                val start = (len - maxBytes).coerceAtLeast(0L)
                val toRead = (len - start).toInt()
                val buf = ByteArray(toRead)
                raf.seek(start)
                raf.readFully(buf)
                val content = String(buf, Charsets.UTF_8)
                if (content.length <= maxChars) content else content.takeLast(maxChars)
            }
        }.getOrDefault("")
    }

    private fun sanitize(value: String): String =
        info.loveyu.mfca.util.SensitiveRedactor.sanitizeSafeFileName(value)

    private fun waitForPortsReady(
        core: M2mPluginCore,
        proxyPort: Int,
        apiPort: Int,
        startGen: Long,
        stdoutLog: File,
        stderrLog: File,
    ) {
        val deadline = System.currentTimeMillis() + 15_000
        var proxyReady = false
        var apiReady = apiPort <= 0
        while (System.currentTimeMillis() < deadline) {
            if (generationCounter.get() != startGen) {
                throw IllegalStateException("m2m startup cancelled by concurrent stop")
            }
            if (!core.isRunning()) {
                throw IllegalStateException(
                    "m2m exited before proxy became ready: ${readFailureOutput(stdoutLog, stderrLog)}",
                )
            }
            if (!proxyReady) {
                detectStartupFatalError(readFailureOutput(stdoutLog, stderrLog, maxChars = 8192))?.let { fatal ->
                    if (fatal.contains("address already in use", ignoreCase = true)) {
                        throw M2mPortConflictException(M2mPortDiagnostics.diagnosePortConflict(proxyPort))
                    }
                    throw IllegalStateException("m2m local proxy listen failed: $fatal")
                }
                proxyReady = M2mPortDiagnostics.canConnectAvoidSelf(proxyPort)
            }
            if (!apiReady) {
                apiReady = M2mPortDiagnostics.canConnectAvoidSelf(apiPort)
            }
            if (proxyReady && apiReady) {
                return
            }
            Thread.sleep(150)
        }
        if (!proxyReady) {
            if (!M2mPortDiagnostics.isPortBindable(proxyPort)) {
                throw M2mPortConflictException(M2mPortDiagnostics.diagnosePortConflict(proxyPort))
            }
            throw IllegalStateException("Timed out waiting for local proxy 127.0.0.1:$proxyPort")
        }
        // 本地代理已就绪但随机 API 端口迟迟未监听时仅告警不阻塞启动，兼容异常外部配置
        LogManager.logWarn("VPN", "Local proxy 127.0.0.1:$proxyPort ready, but API port $apiPort timed out")
    }

    /** 检测 m2m 启动日志中的本地代理监听致命错误（如端口占用），避免端口不可用时白等 15 秒超时。 */
    internal fun detectStartupFatalError(logText: String): String? {
        if (logText.isBlank()) return null
        val fatalLine =
            logText
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { line ->
                    val lower = line.lowercase()
                    (lower.contains("start mixed") || lower.contains("start http") || lower.contains("start socks")) &&
                        lower.contains("error:") ||
                        lower.contains("bind: address already in use")
                }
        return fatalLine?.take(240)
    }

    private fun copyGeoFiles(context: Context, workDir: File) {
        val geoDir = File(context.filesDir, "vpn/geo")
        if (!geoDir.isDirectory) return
        val cachedFiles = geoDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".hash") } ?: return
        val processed = mutableSetOf<String>()
        for (source in cachedFiles) {
            val target = File(workDir, source.name)
            // Use pre-computed hash from download time; auto-generate if missing (backward compat)
            var sourceHash = GeoFileManager.readSavedHash(source)
            if (sourceHash == null) {
                sourceHash = source.md5()
                val hashFile = File(geoDir, "${source.name}.hash")
                runCatching { hashFile.writeText(sourceHash) }
            }
            val storedHash = target.readSavedHash()
            if (sourceHash == storedHash && target.exists() && target.length() == source.length()) {
                LogManager.logDebug("VPN", "Skipping ${source.name}, hash unchanged")
            } else {
                runCatching {
                    // 先写入同目录临时文件再原子替换，避免中途异常留下截断的 geo 数据文件
                    atomicCopyFile(source, target)
                    val sourceHashFile = File(geoDir, "${source.name}.hash")
                    if (sourceHashFile.exists()) {
                        atomicCopyFile(sourceHashFile, File(workDir, "${source.name}.hash"))
                    }
                    LogManager.logDebug("VPN", "Copied geo file ${source.name} to working directory")
                }
            }
            processed.add(source.name)
        }
        // Clean stale runtime files and their .hash sidecars
        workDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in processed && !file.name.endsWith(".hash")) {
                runCatching {
                    file.delete()
                    File(workDir, "${file.name}.hash").delete()
                }
            }
        }
    }

    private fun atomicCopyFile(source: File, target: File) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.absolutePath}")
        val tmp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            source.inputStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (!tmp.renameTo(target)) {
                throw IOException("Failed to rename ${tmp.name} to ${target.name}")
            }
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    private fun File.md5(): String {
        val md = MessageDigest.getInstance("MD5")
        inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun File.readSavedHash(): String? {
        val hashFile = File(parentFile, "${name}.hash")
        return if (hashFile.exists()) hashFile.readText().trim() else null
    }
}

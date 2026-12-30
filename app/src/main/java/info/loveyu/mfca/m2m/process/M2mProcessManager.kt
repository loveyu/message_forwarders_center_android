package info.loveyu.mfca.m2m.process

import android.content.Context
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.geo.GeoFileManager
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.util.M2mPortConflictDiagnosis
import info.loveyu.mfca.m2m.util.M2mPortConflictException
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import info.loveyu.mfca.plugin.M2mPluginCore
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

object M2mProcessManager {
    internal const val MAX_CORE_LOG_BYTES = 10L * 1024L * 1024L
    data class RunningCore(
        val candidateName: String,
        val core: M2mPluginCore,
        val generation: Long,
        val apiPort: Int,
        val apiSecret: String,
        val vpnInternalPort: Int = 0,
        val activeExternalProxyPorts: List<Int> = emptyList(),
        val portConflictDiagnosis: M2mPortConflictDiagnosis? = null,
        val workingDirectory: File,
        val stdoutLogFile: File,
        val stderrLogFile: File,
        val effectiveDnsFingerprint: String = "",
        @Volatile var stopping: Boolean = false,
    )

    @Volatile private var runningCore: RunningCore? = null
    @Volatile private var lastLogFiles: Pair<File, File>? = null
    private val lifecycleLock = Any()
    // 串行化全局 libm2m_plugin.so 的启动与失败回滚，避免旧实例 catch { core.stop() } 误杀新实例核心
    private val coreStartLock = Any()
    private val startingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val generationCounter = AtomicLong(0L)
    @Volatile
    internal var closeAllConnectionsHook: (Int, String) -> Result<Unit> = { port, secret ->
        M2mRuntimeApiClient.closeAllConnections(port, secret)
    }

    fun getLastLogFiles(): Pair<File, File>? = lastLogFiles
    fun isRunning(): Boolean = current() != null
    fun isStarting(): Boolean = startingFlag.get()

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
            synchronized(coreStartLock) {
                startingFlag.set(true)
                try {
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
                    val stdoutLog = File(logDir, "m2m.stdout.log").also {
                        truncateLogIfOversized(it)
                        it.writeText("")
                    }
                    val stderrLog = File(logDir, "m2m.stderr.log").also {
                        truncateLogIfOversized(it)
                        it.writeText("")
                    }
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
                    val readyPorts =
                        try {
                            // Enable socket protector AFTER start so the hook survives nativeStart() reinitialization
                            if (M2mPluginCore.socketProtector != null) {
                                core.setSocketProtector(true)
                            }
                            Thread.sleep(300)
                            if (!core.isRunning()) {
                                throw IllegalStateException("m2m exited immediately: ${readFailureOutput(stdoutLog, stderrLog)}")
                            }
                            waitForPortsReady(
                                core = core,
                                vpnInternalPort = artifacts.localProxyPort,
                                externalProxyPorts = artifacts.externalProxyPorts,
                                apiPort = artifacts.apiPort,
                                startGen = startGen,
                                stdoutLog = stdoutLog,
                                stderrLog = stderrLog,
                            )
                        } catch (t: Throwable) {
                            // 启动后等待就绪失败（含 LinkageError）时务必停止已启动的 native core，防止端口被永久占用
                            runCatching { closeAllConnectionsIfReady(artifacts.apiPort, artifacts.apiSecret) }
                            runCatching { core.stop() }
                            throw t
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
                                vpnInternalPort = artifacts.localProxyPort,
                                activeExternalProxyPorts = readyPorts.activeExternalPorts,
                                portConflictDiagnosis = readyPorts.conflictDiagnosis,
                                workingDirectory = workDir,
                                stdoutLogFile = stdoutLog,
                                stderrLogFile = stderrLog,
                                effectiveDnsFingerprint = artifacts.effectiveDnsFingerprint,
                            ).also { runningCore = it }
                        }

                    Thread {
                        var tickCount = 0
                        while (!running.stopping && core.isRunning()) {
                            Thread.sleep(1000)
                            tickCount++
                            // 周期检查原生日志体积，避免长时间运行后 stdout.log 无限膨胀
                            if (tickCount % 30 == 0) {
                                truncateLogIfOversized(stdoutLog)
                            }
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
                } finally {
                    startingFlag.set(false)
                }
            }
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
        val deadline = MonotonicClock.elapsedRealtimeMs() + 1500
        while (MonotonicClock.elapsedRealtimeMs() < deadline && current.core.isRunning()) {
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
        return info.loveyu.mfca.util.SensitiveRedactor.redactText(merged).ifBlank { "no output" }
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

    private data class ReadyPortsResult(
        val activeExternalPorts: List<Int>,
        val conflictDiagnosis: M2mPortConflictDiagnosis?,
    )

    private fun waitForPortsReady(
        core: M2mPluginCore,
        vpnInternalPort: Int,
        externalProxyPorts: List<Int>,
        apiPort: Int,
        startGen: Long,
        stdoutLog: File,
        stderrLog: File,
    ): ReadyPortsResult {
        val deadline = MonotonicClock.elapsedRealtimeMs() + 15_000
        val hasVpnInternal = vpnInternalPort > 0
        var vpnInternalReady = !hasVpnInternal
        var apiReady = apiPort <= 0
        val readyExternalPorts = linkedSetOf<Int>()
        val failedExternalPorts = linkedSetOf<Int>()

        while (MonotonicClock.elapsedRealtimeMs() < deadline) {
            if (generationCounter.get() != startGen) {
                throw IllegalStateException("m2m startup cancelled by concurrent stop")
            }
            if (!core.isRunning()) {
                throw IllegalStateException(
                    "m2m exited before proxy became ready: ${readFailureOutput(stdoutLog, stderrLog)}",
                )
            }
            val logText = readFailureOutput(stdoutLog, stderrLog, maxChars = 8192)
            if (!vpnInternalReady) {
                detectStartupFatalError(logText)?.let { fatal ->
                    if (fatal.contains("address already in use", ignoreCase = true)) {
                        throw M2mPortConflictException(M2mPortDiagnostics.diagnosePortConflict(vpnInternalPort))
                    }
                    throw IllegalStateException("m2m local proxy listen failed: $fatal")
                }
                vpnInternalReady = M2mPortDiagnostics.canConnectAvoidSelf(vpnInternalPort)
            }
            // 先按 mihomo 日志识别明确监听失败的对外口，防止 canConnect 误连上其他占口进程
            for (port in externalProxyPorts) {
                if (isExternalListenerFailedInLog(logText, port)) {
                    failedExternalPorts.add(port)
                    readyExternalPorts.remove(port)
                } else if (port !in readyExternalPorts && M2mPortDiagnostics.canConnectAvoidSelf(port)) {
                    readyExternalPorts.add(port)
                }
            }
            if (!apiReady) {
                apiReady = M2mPortDiagnostics.canConnectAvoidSelf(apiPort)
            }
            val externalSatisfied =
                if (hasVpnInternal) true else externalProxyPorts.isEmpty() || readyExternalPorts.isNotEmpty()
            if (vpnInternalReady && externalSatisfied && apiReady) {
                break
            }
            // 纯代理模式下若全部对外固定端口都已在日志中报监听失败，立刻快速失败，不干等 15 秒
            if (!hasVpnInternal && externalProxyPorts.isNotEmpty() && externalProxyPorts.all { it in failedExternalPorts }) {
                val primaryFailed = externalProxyPorts.first()
                throw M2mPortConflictException(
                    M2mPortDiagnostics.diagnosePortConflict(
                        port = primaryFailed,
                        excludeSuggestedPorts = externalProxyPorts.toSet(),
                    ),
                )
            }
            Thread.sleep(150)
        }

        if (!vpnInternalReady) {
            if (!M2mPortDiagnostics.isPortBindable(vpnInternalPort)) {
                throw M2mPortConflictException(M2mPortDiagnostics.diagnosePortConflict(vpnInternalPort))
            }
            throw IllegalStateException("Timed out waiting for VPN internal proxy 127.0.0.1:$vpnInternalPort")
        }
        // 最终复核日志，消除“日志尚未落盘前瞬时连到其他进程占口”的竞态
        val postCheckLog = readFailureOutput(stdoutLog, stderrLog, maxChars = 8192)
        for (port in externalProxyPorts) {
            if (isExternalListenerFailedInLog(postCheckLog, port)) {
                failedExternalPorts.add(port)
                readyExternalPorts.remove(port)
            }
        }
        if (!hasVpnInternal && externalProxyPorts.isNotEmpty() && readyExternalPorts.isEmpty()) {
            val firstPort = externalProxyPorts.first()
            if (firstPort in failedExternalPorts || !M2mPortDiagnostics.isPortBindable(firstPort)) {
                throw M2mPortConflictException(
                    M2mPortDiagnostics.diagnosePortConflict(
                        port = firstPort,
                        excludeSuggestedPorts = externalProxyPorts.toSet(),
                    ),
                )
            }
            throw IllegalStateException("Timed out waiting for local proxy 127.0.0.1:$firstPort")
        }
        if (!apiReady) {
            LogManager.logWarn("VPN", "m2m proxy ready, but API port $apiPort timed out")
        }

        // TUN 模式内部随机口已就绪后，仅对尚未明确报错的对外固定端口做短探测；已报 listen err 的端口立即跳过
        val pendingExternal = externalProxyPorts.filter { it !in readyExternalPorts && it !in failedExternalPorts }
        if (pendingExternal.isNotEmpty()) {
            val extraDeadline = MonotonicClock.elapsedRealtimeMs() + 600
            while (MonotonicClock.elapsedRealtimeMs() < extraDeadline) {
                val latestLog = readFailureOutput(stdoutLog, stderrLog, maxChars = 8192)
                var allSettled = true
                for (port in pendingExternal) {
                    if (port in readyExternalPorts || port in failedExternalPorts) continue
                    if (isExternalListenerFailedInLog(latestLog, port)) {
                        failedExternalPorts.add(port)
                    } else if (M2mPortDiagnostics.canConnectAvoidSelf(port)) {
                        readyExternalPorts.add(port)
                    } else {
                        allSettled = false
                    }
                }
                if (allSettled) break
                Thread.sleep(100)
            }
        }
        val finalFailedPorts = externalProxyPorts.filter { it !in readyExternalPorts }
        val diagnosis =
            finalFailedPorts.firstOrNull()?.let { failedPort ->
                val diag =
                    M2mPortDiagnostics.diagnosePortConflict(
                        port = failedPort,
                        excludeSuggestedPorts = (externalProxyPorts + vpnInternalPort).toSet(),
                    )
                LogManager.logWarn(
                    "VPN",
                    "External proxy port(s) unavailable ($finalFailedPorts) while VPN stays healthy: ${diag.reason} (suggested=${diag.suggestedPort})",
                )
                diag
            }
        return ReadyPortsResult(
            activeExternalPorts = externalProxyPorts.filter { it in readyExternalPorts },
            conflictDiagnosis = diagnosis,
        )
    }

    /** 检测 m2m 启动日志中的内部主 mixed-port 监听致命错误（避免端口不可用时白等 15 秒超时）。 */
    internal fun detectStartupFatalError(logText: String): String? {
        if (logText.isBlank()) return null
        val fatalLine =
            logText
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { line ->
                    val lower = line.lowercase()
                    (lower.contains("start mixed") || lower.contains("start http") || lower.contains("start socks")) &&
                        lower.contains("error:")
                }
        return fatalLine?.take(240)
    }

    /** 检测指定对外固定 listener (`fg-proxy-<port>`) 是否已在 mihomo 日志中明确监听失败。 */
    internal fun isExternalListenerFailedInLog(logText: String, port: Int): Boolean {
        if (logText.isBlank()) return false
        val marker = "listener fg-proxy-$port listen err:"
        return logText.lineSequence().any { it.contains(marker, ignoreCase = true) }
    }

    internal fun copyGeoFiles(context: Context, workDir: File) {
        GeoFileManager.syncGeoFilesToWorkDir(context, workDir)
    }

    /** 若原生核心日志文件超过上限，原地截断清空（保留 inode 兼容活跃 O_APPEND 句柄）。 */
    internal fun truncateLogIfOversized(logFile: File, maxBytes: Long = MAX_CORE_LOG_BYTES): Boolean {
        if (!logFile.exists() || logFile.length() <= maxBytes) return false
        return runCatching {
            RandomAccessFile(logFile, "rw").use { it.setLength(0L) }
            true
        }.getOrDefault(false)
    }
}

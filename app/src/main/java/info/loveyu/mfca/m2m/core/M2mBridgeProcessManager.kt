package info.loveyu.mfca.m2m.core

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class BridgeTrafficStats(
    val txPackets: Long,
    val txBytes: Long,
    val rxPackets: Long,
    val rxBytes: Long,
)

object M2mBridgeProcessManager {
    data class RunningProcess(
        val candidateName: String,
        val generation: Long,
        val process: Process,
        val controlServer: LocalServerSocket,
        val controlSocket: LocalSocket,
        val workingDirectory: File,
        val stdoutLogFile: File,
        val stderrLogFile: File,
        @Volatile var stopping: Boolean = false,
    )

    @Volatile private var runningProcess: RunningProcess? = null
    @Volatile private var lastLogFiles: Pair<File, File>? = null
    private val generationCounter = AtomicLong(0L)

    fun getLastLogFiles(): Pair<File, File>? = lastLogFiles

    fun isRunning(): Boolean = current() != null

    /**
     * Query bridge traffic stats via the control socket.
     * Sends command byte 0x01 and reads back 4 × uint64_t:
     * [tx_packets, tx_bytes, rx_packets, rx_bytes].
     * Returns null if the bridge is not running or the query fails.
     */
    private val statsLock = Any()
    private val lifecycleLock = Any()

    fun queryStats(): BridgeTrafficStats? {
        val current = runningProcess ?: return null
        if (!current.process.isAlive) return null
        return synchronized(statsLock) {
            try {
                current.controlSocket.soTimeout = 1500
                val os = current.controlSocket.outputStream
                val input = current.controlSocket.inputStream
                os.write(byteArrayOf(0x01))
                os.flush()
                val buf = ByteArray(32)
                var offset = 0
                while (offset < 32) {
                    val n = input.read(buf, offset, 32 - offset)
                    if (n < 0) throw IOException("Unexpected EOF reading stats")
                    offset += n
                }
                val bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                BridgeTrafficStats(
                    txPackets = bb.long,
                    txBytes = bb.long,
                    rxPackets = bb.long,
                    rxBytes = bb.long,
                )
            } catch (e: Exception) {
                Log.w("VPN", "queryStats failed: ${e.message}")
                null
            }
        }
    }

    fun current(): RunningProcess? {
        val current = runningProcess ?: return null
        if (current.process.isAlive) {
            return current
        }
        synchronized(lifecycleLock) {
            if (runningProcess === current) {
                runningProcess = null
            }
            closeControlSockets(current)
        }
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
        tunInterface: ParcelFileDescriptor,
        generation: Long? = null,
        onUnexpectedExit: (exitCode: Int, tail: String) -> Unit,
    ): Result<RunningProcess> {
        return runCatching {
            val startGen =
                generation ?: synchronized(lifecycleLock) {
                    stopLocked(expectedGeneration = null)
                    generationCounter.incrementAndGet()
                }
            if (generationCounter.get() != startGen) {
                throw IllegalStateException("VPN bridge startup cancelled by concurrent stop")
            }

            val bridgeBinary = ensureBridgeBinary(context)
            val workDir = File(context.filesDir, "vpn/runtime/${sanitize(artifacts.candidate.name)}/bridge").apply {
                mkdirs()
            }
            val logDir = File(context.cacheDir, "vpn/${sanitize(artifacts.candidate.name)}/bridge").apply {
                mkdirs()
            }
            val stdoutLog = File(logDir, "bridge.stdout.log").apply { writeText("") }
            val stderrLog = File(logDir, "bridge.stderr.log").apply { writeText("") }
            lastLogFiles = Pair(stdoutLog, stderrLog)
            val controlName = "mfca_vpn_${UUID.randomUUID().toString().replace("-", "")}"
            val controlServer = LocalServerSocket(controlName)
            LogManager.logInfo(
                "VPN",
                "Starting VPN bridge for ${artifacts.candidate.name}: binary=${bridgeBinary.absolutePath}, workDir=${workDir.absolutePath}, socks=127.0.0.1:${artifacts.localProxyPort}, udpRelay=${artifacts.udpRelay}, dnsHijack=${artifacts.dnsHijack}",
            )

            val command = buildList {
                    add(bridgeBinary.absolutePath)
                    add("--control-socket")
                    add(controlName)
                    add("--config")
                    add(writeConfigFile(workDir, artifacts).absolutePath)
                }
            LogManager.logDebug("VPN", "Bridge command: ${command.joinToString(" ")}")
            val process = ProcessBuilder(command)
                .directory(workDir)
                .apply {
                    environment()["HOME"] = workDir.absolutePath
                }
                .start()

            val candidateTag = sanitize(artifacts.candidate.name)
            Thread({
                pumpStream(process.inputStream, stdoutLog, false)
            }, "bridge-out-$candidateTag").apply { isDaemon = true; start() }
            Thread({
                pumpStream(process.errorStream, stderrLog, true)
            }, "bridge-err-$candidateTag").apply { isDaemon = true; start() }

            var controlSocket: LocalSocket? = null
            try {
                // Accept with timeout: close the server socket to unblock accept() if needed
                val acceptResult = acceptWithTimeout(controlServer, 10_000L)
                if (acceptResult == null) {
                    throw IllegalStateException(
                        "VPN bridge did not connect to control socket within timeout: ${readFailureOutput(stdoutLog, stderrLog)}",
                    )
                }
                controlSocket = acceptResult
                controlSocket.soTimeout = 1500
                controlSocket.setFileDescriptorsForSend(arrayOf(tunInterface.fileDescriptor))
                controlSocket.outputStream.write(byteArrayOf(1))
                controlSocket.outputStream.flush()

                if (process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException(
                        "VPN bridge exited immediately (${process.exitValue()}): ${readFailureOutput(stdoutLog, stderrLog)}",
                    )
                }
            } catch (t: Throwable) {
                // 任意启动失败分支（含 LinkageError）彻底回收子进程（含 SIGKILL 兜底）与控制套接字，防止孤儿进程
                runCatching { controlSocket?.close() }
                runCatching { controlServer.close() }
                runCatching {
                    process.destroy()
                    if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(1500, TimeUnit.MILLISECONDS)
                    }
                }
                throw t
            }

            val acceptedControlSocket = controlSocket
            val running =
                synchronized(lifecycleLock) {
                    if (generationCounter.get() != startGen) {
                        runCatching { acceptedControlSocket.close() }
                        runCatching { controlServer.close() }
                        runCatching {
                            process.destroy()
                            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                                process.destroyForcibly()
                                process.waitFor(1500, TimeUnit.MILLISECONDS)
                            }
                        }
                        throw IllegalStateException("VPN bridge startup cancelled by concurrent stop")
                    }
                    RunningProcess(
                        candidateName = artifacts.candidate.name,
                        generation = startGen,
                        process = process,
                        controlServer = controlServer,
                        controlSocket = acceptedControlSocket,
                        workingDirectory = workDir,
                        stdoutLogFile = stdoutLog,
                        stderrLogFile = stderrLog,
                    ).also { runningProcess = it }
                }
            Thread {
                val exitCode = process.waitFor()
                val tail = readFailureOutput(stdoutLog, stderrLog)
                if (!running.stopping) {
                    synchronized(lifecycleLock) {
                        if (runningProcess === running) {
                            runningProcess = null
                        }
                        closeControlSockets(running)
                    }
                    onUnexpectedExit(exitCode, tail)
                }
            }.apply {
                isDaemon = true
                name = "vpn-bridge-watch-${sanitize(artifacts.candidate.name)}"
                start()
            }
            running
        }
    }

    /**
     * Accept a connection on [controlServer] with a timeout of [timeoutMs] milliseconds.
     * Uses a dedicated thread so the caller is not blocked indefinitely and [stop] can close
     * the server socket to unblock the accept if the bridge process fails to connect.
     */
    private fun acceptWithTimeout(
        controlServer: LocalServerSocket,
        timeoutMs: Long,
    ): LocalSocket? {
        var socket: LocalSocket? = null
        var error: Exception? = null
        val thread = Thread({
            try {
                socket = controlServer.accept()
            } catch (e: Exception) {
                error = e
            }
        }, "vpn-bridge-accept").apply { isDaemon = true; start() }
        thread.join(timeoutMs)
        if (thread.isAlive) {
            // Timeout: close the server socket to unblock accept()
            runCatching { controlServer.close() }
            thread.join(1500)
            return null
        }
        error?.let { throw it }
        return socket
    }

    fun stop(expectedGeneration: Long? = null): String? = synchronized(lifecycleLock) {
        stopLocked(expectedGeneration)
    }

    private fun stopLocked(expectedGeneration: Long?): String? {
        val current = runningProcess
        if (expectedGeneration != null) {
            if (current != null && current.generation != expectedGeneration) {
                return null
            }
            if (current == null && generationCounter.get() != expectedGeneration) {
                return null
            }
        }
        // 递增代次，令在途 start() 感知并回收子进程，避免并发停机遗留孤儿 bridge
        generationCounter.incrementAndGet()
        if (current == null) return null
        current.stopping = true
        runningProcess = null
        LogManager.logInfo("VPN", "Stopping VPN bridge for ${current.candidateName}")
        closeControlSockets(current)
        current.process.destroy()
        if (!current.process.waitFor(1500, TimeUnit.MILLISECONDS)) {
            current.process.destroyForcibly()
            current.process.waitFor(1500, TimeUnit.MILLISECONDS)
        }
        return current.candidateName
    }

    private fun pumpStream(input: java.io.InputStream, logFile: File, isStderr: Boolean) {
        val maxLogBytes = 10L * 1024L * 1024L
        val flushIntervalMs = 200L
        var writtenBytes = 0L
        var lastFlushMs = System.currentTimeMillis()
        var reader: BufferedReader? = null
        var writer: BufferedWriter? = null
        try {
            reader = BufferedReader(input.reader())
            writer = BufferedWriter(FileWriter(logFile, true))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line!!
                if (writtenBytes > maxLogBytes) {
                    writer?.close()
                    writer = BufferedWriter(FileWriter(logFile, false))
                    writtenBytes = 0L
                }
                val activeWriter = writer ?: break
                activeWriter.write(l)
                activeWriter.newLine()
                val nowMs = System.currentTimeMillis()
                // 仅在 stderr、超时或无更多可读缓冲时 flush，减少高日志量下的 syscall 放大
                if (isStderr || nowMs - lastFlushMs >= flushIntervalMs || !reader.ready()) {
                    activeWriter.flush()
                    lastFlushMs = nowMs
                }
                writtenBytes += l.length + 1
                if (isStderr) {
                    Log.w("M2MB", l)
                } else {
                    Log.i("M2MB", l)
                }
            }
        } catch (_: IOException) {
            // Stream closed when process exits
        } finally {
            runCatching { writer?.flush() }
            runCatching { writer?.close() }
            runCatching { reader?.close() }
        }
    }

    private fun ensureBridgeBinary(context: Context): File {
        val lib = File(context.applicationInfo.nativeLibraryDir, "libvpnbridge.so")
        require(lib.exists()) { "内置 vpnbridge 不存在: ${lib.absolutePath}" }
        val symlink = File(context.filesDir, "vpn/core/vpnbridge")
        symlink.parentFile?.mkdirs()
        // 目标一致时直接复用，避免无意义删除重建；不一致时通过临时符号链接原子替换
        val currentTarget = runCatching { Os.readlink(symlink.absolutePath) }.getOrNull()
        if (currentTarget == lib.absolutePath) {
            return symlink
        }
        val tmpLink = File(symlink.parentFile, ".vpnbridge.${System.nanoTime()}.tmp")
        try {
            Os.symlink(lib.absolutePath, tmpLink.absolutePath)
            Os.rename(tmpLink.absolutePath, symlink.absolutePath)
        } finally {
            if (tmpLink.exists()) {
                runCatching { tmpLink.delete() }
            }
        }
        return symlink
    }

    private fun readFailureOutput(stdoutLog: File, stderrLog: File): String {
        val merged = buildString {
            append(stdoutLog.readTailOrEmpty())
            if (isNotBlank() && stderrLog.length() > 0) {
                append('\n')
            }
            append(stderrLog.readTailOrEmpty())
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

    private fun closeControlSockets(running: RunningProcess) {
        runCatching { running.controlSocket.close() }
        runCatching { running.controlServer.close() }
    }

    internal fun buildConfigContent(artifacts: PreparedM2mArtifacts): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: ${MfcaM2mService.TUN_MTU}")
        appendLine("  ipv4: '${MfcaM2mService.TUN_GATEWAY}'")
        if (artifacts.ipv6) {
            appendLine("  ipv6: '${MfcaM2mService.TUN_GATEWAY_IPV6}'")
        }
        appendLine("socks5:")
        appendLine("  port: ${artifacts.localProxyPort}")
        appendLine("  address: '127.0.0.1'")
        if (artifacts.udpRelay) {
            appendLine("  udp: 'udp'")
        }
        if (artifacts.dnsHijack) {
            appendLine("mapdns:")
            appendLine("  address: '${MfcaM2mService.TUN_DNS_PRIMARY}'")
            appendLine("  port: 53")
            appendLine("  network: '${MfcaM2mService.MAPDNS_NETWORK}'")
            appendLine("  netmask: '${MfcaM2mService.MAPDNS_NETMASK}'")
            appendLine("  cache-size: ${MfcaM2mService.MAPDNS_CACHE_SIZE}")
        }
        appendLine("misc:")
        val bridgeLogLevel = when (artifacts.logLevel) {
            M2mLogLevel.debug -> "debug"
            M2mLogLevel.info -> "info"
            M2mLogLevel.warning -> "warn"
            M2mLogLevel.error -> "error"
            M2mLogLevel.silent -> "off"
            null -> "warn"
        }
        appendLine("  log-level: '$bridgeLogLevel'")
    }

    private fun writeConfigFile(workDir: File, artifacts: PreparedM2mArtifacts): File {
        val configFile = File(workDir, "config.yml")
        configFile.writeText(buildConfigContent(artifacts))
        return configFile
    }
}

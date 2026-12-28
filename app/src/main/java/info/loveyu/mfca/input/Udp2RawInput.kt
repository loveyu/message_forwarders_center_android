package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.Udp2RawInputConfig
import info.loveyu.mfca.plugin.PluginCore
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.input.udp2raw.Udp2RawPluginCore
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

class Udp2RawInput(
    private val context: Context,
    private val config: Udp2RawInputConfig,
    private val pluginUrl: String? = null,
    private val downloadProxy: String? = null,
) : InputSource {
    override val inputName: String = config.name
    override val inputType: InputType = InputType.udp2raw

    @Volatile private var running = false
    @Volatile private var fatalError: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var resolvedRemote: String? = null
    @Volatile private var nextRetryAllowedMs = 0L
    @Volatile private var consecutiveFailures = 0
    private val starting = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lifecycleEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val lock = Any()

    private val plugin: PluginCore = Udp2RawPluginCore()

    override fun start() {
        val myEpoch: Long
        synchronized(lock) {
            if (running) return
            val now = System.currentTimeMillis()
            if (now < nextRetryAllowedMs) return
            if (!starting.compareAndSet(false, true)) return
            myEpoch = lifecycleEpoch.incrementAndGet()
        }
        // 异步执行 DNS、.so 下载与 1.2s 就绪探测，绝不阻塞 ForwardService.appScheduler 单线程
        Thread({
            try {
                startInternal(myEpoch)
            } catch (t: Throwable) {
                if (lifecycleEpoch.get() == myEpoch) {
                    consecutiveFailures++
                    val backoffMs = (30_000L * (1L shl (consecutiveFailures - 1).coerceAtMost(2))).coerceAtMost(120_000L)
                    nextRetryAllowedMs = System.currentTimeMillis() + backoffMs
                    if (lastError == null && fatalError == null) {
                        lastError = t.message ?: t::class.java.simpleName
                    }
                    LogManager.logWarn("UDP2RAW", "udp2raw '${config.name}' 启动失败（${backoffMs / 1000}s 后重试）: ${getError()}")
                }
            } finally {
                starting.set(false)
            }
        }, "udp2raw-start-${sanitize(config.name)}").apply {
            isDaemon = true
            start()
        }
    }

    private fun startInternal(myEpoch: Long) {
        val effectiveArgs = resolveEffectiveArgs()
        if (effectiveArgs.isEmpty()) {
            fatalError = "udp2raw: no args and no valid dsn configured"
            throw IllegalArgumentException(fatalError)
        }
        val resolvedArgs = resolveDomainsInArgs(effectiveArgs)
        val soFile =
            try {
                ensurePlugin()
            } catch (e: Exception) {
                lastError = "udp2raw plugin not available: ${e.message}"
                throw IllegalStateException(lastError, e)
            }

        synchronized(lock) {
            if (running || lifecycleEpoch.get() != myEpoch) return
            if (!plugin.isLoaded()) {
                try {
                    plugin.load(soFile.absolutePath)
                } catch (e: LinkageError) {
                    fatalError = "udp2raw native library load failed: ${e.message}"
                    throw IllegalStateException(fatalError, e)
                } catch (e: Exception) {
                    fatalError = "udp2raw plugin load failed: ${e.message}"
                    throw IllegalStateException(fatalError, e)
                }
            }

            val workDir = File(context.filesDir, "udp2raw/runtime/${sanitize(config.name)}").apply { mkdirs() }
            val logFile = File(workDir, "udp2raw.log").apply {
                if (!exists()) createNewFile()
                else if (length() > 10L * 1024L * 1024L) writeText("")
            }
            registry[config.name] = logFile

            // 若前一次 stop() 正在锁外等待旧进程退出，此处先短等旧进程彻底退出再启动，防原生单实例库返回 -2
            val waitOldEnd = System.currentTimeMillis() + 1500L
            while (plugin.isRunning() && lifecycleEpoch.get() == myEpoch && System.currentTimeMillis() < waitOldEnd) {
                Thread.sleep(100)
            }
            if (lifecycleEpoch.get() != myEpoch) return

            LogManager.logInfo("UDP2RAW", "Starting udp2raw '${config.name}': ${info.loveyu.mfca.util.SensitiveRedactor.redactCliArgs(resolvedArgs)}")

            val ret = plugin.start(resolvedArgs, logFile.absolutePath)
            if (ret != 0) {
                lastError = if (ret == -2) "udp2raw 原生库仅支持单实例运行（已有实例在运行中）" else "udp2raw plugin start failed (code $ret)"
                throw IllegalStateException(lastError)
            }

            // 短探测启动稳定态；若期间收到 stop() 则立即退出
            val probeEnd = System.currentTimeMillis() + 1200L
            while (System.currentTimeMillis() < probeEnd && lifecycleEpoch.get() == myEpoch) {
                Thread.sleep(100)
                if (!plugin.isRunning()) break
            }
            if (lifecycleEpoch.get() != myEpoch) {
                plugin.stop()
                return
            }
            if (!plugin.isRunning()) {
                val tail = logFile.readTailOrEmpty()
                lastError = "udp2raw exited immediately: $tail"
                throw IllegalStateException(lastError)
            }

            running = true
            consecutiveFailures = 0
            nextRetryAllowedMs = 0L
            activeInstances.add(config.name)
            val runStopped = java.util.concurrent.atomic.AtomicBoolean(false)
            currentRunStopped = runStopped
            lastError = null

            // Watch for unexpected exit（try/finally 确保任意异常均复位 running 与 activeInstances）
            Thread {
                try {
                    while (plugin.isRunning()) Thread.sleep(500)
                } catch (_: Throwable) {
                } finally {
                    synchronized(lock) {
                        if (!runStopped.get()) {
                            val tail = logFile.readTailOrEmpty()
                            lastError = "udp2raw exited unexpectedly: $tail"
                            LogManager.logError("UDP2RAW", "udp2raw '${config.name}' exited unexpectedly: $lastError")
                        } else {
                            LogManager.logDebug("UDP2RAW", "udp2raw '${config.name}' stopped")
                        }
                        if (currentRunStopped === runStopped) {
                            running = false
                            activeInstances.remove(config.name)
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "udp2raw-watch-${sanitize(config.name)}"
                start()
            }
        }
    }

    @Volatile
    private var currentRunStopped: java.util.concurrent.atomic.AtomicBoolean? = null

    override fun stop() {
        val stopEpoch = lifecycleEpoch.incrementAndGet()
        synchronized(lock) {
            currentRunStopped?.set(true)
            running = false
            activeInstances.remove(config.name)
            plugin.stop()
        }
        // 在锁外短等待进程退出，并按 lifecycleEpoch 守卫避免与并发重新 start() 撞车
        val deadline = System.currentTimeMillis() + 1500
        while (lifecycleEpoch.get() == stopEpoch && plugin.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
    }

    override fun isRunning(): Boolean = running && plugin.isRunning()

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) = Unit

    override fun getError(): String? = fatalError ?: lastError

    override fun hasFatalError(): Boolean = fatalError != null

    fun getResolvedRemote(): String? = resolvedRemote

    /** Ensure the plugin .so exists in internal storage and return its path. */
    private fun ensurePlugin(): File {
        val url = pluginUrl
        if (!url.isNullOrBlank() && PluginManager.isInstalledFrom(context, "udp2raw", url)) {
            return PluginManager.getInstalledPath(context, "udp2raw")
        }
        // Not installed or URL changed — download if URL is provided
        if (!url.isNullOrBlank()) {
            return PluginManager.installFromUrl(context, "udp2raw", url, proxyAddress = downloadProxy?.ifBlank { null })
        }
        // No URL — check if manually installed
        if (PluginManager.isInstalled(context, "udp2raw")) {
            return PluginManager.getInstalledPath(context, "udp2raw")
        }
        throw IllegalStateException(
            "libudp2raw_plugin.so is not installed. " +
                "Install it via PluginManager or set plugin.udp2rawCore in the config."
        )
    }

    /**
     * Returns effective args: explicit args take precedence over DSN.
     */
    private fun resolveEffectiveArgs(): List<String> {
        if (config.args.isNotEmpty()) return config.args
        val dsn = config.dsn ?: return emptyList()
        return parseDsnToArgs(dsn)
    }

    /**
     * Parses a udp2raw DSN into command-line args.
     *
     * Format:
     *   udp2raw://[key@]remoteHost:remotePort?listen=localHost:localPort[&rawMode=faketcp][&role=client|server]
     *
     * Parameters:
     *   role     = client|server        (program role; default: client)
     *   rawMode  = faketcp|udp|icmp    (raw packet mode; default: faketcp)
     */
    private fun parseDsnToArgs(dsn: String): List<String> {
        return try {
            val uri = URI(dsn)
            require(uri.scheme == "udp2raw") { "DSN scheme must be 'udp2raw', got '${uri.scheme}'" }

            val key = uri.rawUserInfo?.let { decodeDsnComponent(it) }
            val remoteHost = uri.host ?: error("missing remote host in DSN")
            val remotePort = if (uri.port > 0) uri.port else error("missing remote port in DSN")

            val queryParams = parseQueryParams(uri.rawQuery)
            val listen = queryParams["listen"] ?: error("missing 'listen' query param in DSN")

            val rawMode: String = queryParams["rawMode"] ?: "faketcp"
            val programRole: String = queryParams["role"] ?: "client"

            buildList {
                add(if (programRole == "server") "-s" else "-c")
                add("-l$listen")
                add("-r$remoteHost:$remotePort")
                add("--raw-mode")
                add(rawMode)
                if (!key.isNullOrBlank()) {
                    add("-k")
                    add(key)
                }
            }
        } catch (e: Exception) {
            fatalError = "udp2raw DSN parse failed: ${info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)}"
            emptyList()
        }
    }

    /**
     * Scans args for -r host:port entries and resolves any domain names to IPs.
     */
    private fun resolveDomainsInArgs(args: List<String>): List<String> {
        val result = args.toMutableList()
        var i = 0
        while (i < result.size) {
            val arg = result[i]
            val hostPort = when {
                arg == "-r" && i + 1 < result.size -> {
                    val next = result[i + 1]
                    Pair(i + 1, next)
                }
                arg.startsWith("-r") && arg.length > 2 -> Pair(i, arg.substring(2))
                else -> null
            }
            if (hostPort != null) {
                val (idx, value) = hostPort
                val resolved = resolveHostPort(value)
                if (resolved != value) {
                    result[idx] = if (arg == "-r") resolved else "-r$resolved"
                    LogManager.logInfo("UDP2RAW", "'${config.name}' resolved remote $value -> $resolved")
                }
                resolvedRemote = resolved
            }
            i++
        }
        return result
    }

    private fun resolveHostPort(hostPort: String): String {
        val lastColon = hostPort.lastIndexOf(':')
        if (lastColon < 0) return hostPort
        val host = hostPort.substring(0, lastColon)
        val port = hostPort.substring(lastColon + 1)
        if (host.isEmpty() || isIpAddress(host)) return hostPort
        return try {
            val ip = InetAddress.getByName(host).hostAddress ?: return hostPort
            "$ip:$port"
        } catch (_: Exception) {
            LogManager.logWarn("UDP2RAW", "'${config.name}' DNS lookup failed for $host, using original")
            hostPort
        }
    }

    private fun isIpAddress(host: String): Boolean {
        if (host.startsWith('[') && host.endsWith(']')) return true
        if (host.contains(':')) return true
        return host.split('.').all { part -> part.all { it.isDigit() } }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { kv ->
            val eq = kv.indexOf('=')
            if (eq < 0) null
            else decodeDsnComponent(kv.substring(0, eq)) to decodeDsnComponent(kv.substring(eq + 1))
        }.toMap()
    }

    private fun decodeDsnComponent(raw: String): String =
        URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")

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

    companion object {
        /** Maps instance name → log file for the log viewer. */
        private val registry = ConcurrentHashMap<String, File>()
        private val activeInstances = ConcurrentHashMap.newKeySet<String>()

        fun getLogFile(name: String): File? = registry[name]

        fun isInstanceRunning(name: String): Boolean = activeInstances.contains(name)

        fun getActiveLogFiles(): Set<File> = activeInstances.mapNotNull { registry[it] }.toSet()
    }
}

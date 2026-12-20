package info.loveyu.mfca.tools

import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** 共享单线程取消执行器，避免取消逻辑依赖易被销毁的 Compose scope 或反复创建裸线程。 */
internal object ProbeCancelExecutor {
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fg-net-probe-cancel").apply { isDaemon = true }
        }

    fun submit(action: () -> Unit) {
        executor.execute { runCatching(action) }
    }
}

/** 探测任务取消句柄：用于立即中断阻塞中的子进程（ping/traceroute）或 Socket。 */
internal class ProbeHandle {
    @Volatile
    var cancelled: Boolean = false
        private set

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeSocket: Socket? = null

    fun attachProcess(process: Process?) {
        activeProcess = process
        if (cancelled && process != null) {
            destroyProcess(process)
        }
    }

    fun attachSocket(socket: Socket?) {
        activeSocket = socket
        if (cancelled && socket != null) {
            runCatching { socket.close() }
        }
    }

    fun cancel() {
        cancelled = true
        activeProcess?.let { destroyProcess(it) }
        activeSocket?.let { runCatching { it.close() } }
    }

    private fun destroyProcess(process: Process) {
        runCatching { process.destroy() }
        runCatching { process.destroyForcibly() }
    }
}

internal enum class PingMode(val label: String) {
    ICMP("ICMP Ping"),
    TCP("TCPing"),
}

internal data class TraceHop(
    val ttl: Int,
    val ip: String?,
    val rttMs: Double?,
    val reachedTarget: Boolean = false,
)

internal data class MtrHopStat(
    val ttl: Int,
    val ip: String? = null,
    val sent: Int = 0,
    val received: Int = 0,
    val lastMs: Double? = null,
    val bestMs: Double? = null,
    val worstMs: Double? = null,
    val totalMs: Double = 0.0,
) {
    val lossPercent: Double
        get() = if (sent <= 0) 0.0 else ((sent - received) * 100.0 / sent)

    val avgMs: Double?
        get() = if (received <= 0) null else totalMs / received
}

/** Ping / TCPing / Traceroute / MTR 探测工具。 */
internal object NetProbeTools {
    private const val MAX_HOP_OUTPUT_BYTES = 16 * 1024
    private val pingBinary by lazy {
        listOf("/system/bin/ping", "/bin/ping", "ping").firstOrNull { File(it).canExecute() } ?: "ping"
    }

    private val ping6Binary by lazy {
        listOf("/system/bin/ping6", "/bin/ping6").firstOrNull { File(it).canExecute() }
    }

    private val tracerouteBinary by lazy {
        listOf("/system/bin/traceroute", "/system/xbin/traceroute", "/usr/bin/traceroute")
            .firstOrNull { File(it).canExecute() }
    }

    private val fromIpRegex = Regex("""from\s+([0-9a-fA-F.:]+)(?:\s|:|,|\))""")
    private val timeMsRegex = Regex("""time[=<]\s*([0-9.]+)\s*ms""")
    private val ipv4Regex = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\b""")

    /** 校验并规范化主机名/IP，防止以 `-` 开头的参数注入。 */
    fun sanitizeHost(raw: String): Result<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("目标主机不能为空"))
        if (trimmed.startsWith("-")) return Result.failure(IllegalArgumentException("目标主机格式无效"))
        if (trimmed.any { it.isWhitespace() || it == ';' || it == '|' || it == '&' }) {
            return Result.failure(IllegalArgumentException("目标主机包含非法字符"))
        }
        return Result.success(trimmed)
    }

    /** 流式执行 ICMP Ping。 */
    suspend fun runIcmpPing(
        hostRaw: String,
        count: Int,
        timeoutSec: Int,
        packetSize: Int,
        handle: ProbeHandle? = null,
        onLine: (String) -> Unit,
    ): Result<Int> = runCatching {
        val host = sanitizeHost(hostRaw).getOrThrow()
        val safeCount = count.coerceIn(1, 100)
        val safeTimeout = timeoutSec.coerceIn(1, 10)
        val safeSize = packetSize.coerceIn(16, 1472)
        val bin = if (host.contains(':') && ping6Binary != null) ping6Binary!! else pingBinary
        val cmd = listOf(bin, "-c", safeCount.toString(), "-W", safeTimeout.toString(), "-s", safeSize.toString(), host)
        val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
        handle?.attachProcess(process)
        try {
            val reader = process.inputStream.bufferedReader()
            while (currentCoroutineContext().isActive && handle?.cancelled != true) {
                val line = reader.readLine() ?: break
                onLine(line)
            }
            if (handle?.cancelled == true || !currentCoroutineContext().isActive) {
                runCatching { process.destroy() }
                runCatching { process.destroyForcibly() }
            }
            process.waitFor()
        } finally {
            handle?.attachProcess(null)
            runCatching { process.destroy() }
            runCatching { process.destroyForcibly() }
        }
    }

    /** 流式执行 TCPing，支持直连或经 HTTP CONNECT / SOCKS5 代理建连。 */
    suspend fun runTcpPing(
        hostRaw: String,
        port: Int,
        count: Int,
        timeoutMs: Int,
        proxyConfig: NetProxyConfig,
        handle: ProbeHandle? = null,
        onLine: (String) -> Unit,
    ): Result<String> = runCatching {
        val host = sanitizeHost(hostRaw).getOrThrow()
        require(port in 1..65535) { "端口无效（1-65535）：$port" }
        val safeCount = count.coerceIn(1, 100)
        val safeTimeout = timeoutMs.coerceIn(500, 15_000)
        val proxy = NetProxyResolver.resolve(proxyConfig).getOrThrow()
        val modeDesc = if (proxy != null) "经代理 ${proxy.summary()}" else "直连"
        onLine("TCPING $host:$port ($modeDesc) count=$safeCount timeout=${safeTimeout}ms")

        var okCount = 0
        var sentCount = 0
        var minMs = Double.MAX_VALUE
        var maxMs = 0.0
        var sumMs = 0.0

        for (seq in 1..safeCount) {
            if (!currentCoroutineContext().isActive || handle?.cancelled == true) break
            sentCount++
            val startNs = System.nanoTime()
            val res =
                runCatching {
                    val socket =
                        NetProxyResolver.connectTcp(host, port, proxy, safeTimeout) { created ->
                            handle?.attachSocket(created)
                        }
                    try {
                        socket.close()
                    } finally {
                        handle?.attachSocket(null)
                    }
                }
            if (handle?.cancelled == true || !currentCoroutineContext().isActive) break
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            res.onSuccess {
                okCount++
                if (elapsedMs < minMs) minMs = elapsedMs
                if (elapsedMs > maxMs) maxMs = elapsedMs
                sumMs += elapsedMs
                onLine("seq=$seq connected $host:$port time=${"%.2f".format(elapsedMs)} ms")
            }.onFailure { err ->
                onLine("seq=$seq failed: ${err.message ?: err.javaClass.simpleName}")
            }
            if (seq < safeCount && currentCoroutineContext().isActive && handle?.cancelled != true) {
                delay(500)
            }
        }
        val summary =
            if (handle?.cancelled == true) {
                "--- $host:$port TCPing 已停止 (sent=$sentCount ok=$okCount) ---"
            } else if (okCount > 0) {
                val avg = sumMs / okCount
                val loss = if (sentCount > 0) (sentCount - okCount) * 100.0 / sentCount else 0.0
                "--- $host:$port TCPing 统计: sent=$sentCount ok=$okCount loss=${"%.1f".format(loss)}% " +
                    "rtt min/avg/max=${"%.2f".format(minMs)}/${"%.2f".format(avg)}/${"%.2f".format(maxMs)} ms ---"
            } else {
                "--- $host:$port TCPing 统计: 全部失败 ---"
            }
        onLine(summary)
        summary
    }

    /**
     * 执行 Traceroute：若系统存在 traceroute 二进制则直接运行，否则使用 ping -t 逐跳探测。
     */
    suspend fun runTraceroute(
        hostRaw: String,
        maxHops: Int,
        timeoutSec: Int,
        handle: ProbeHandle? = null,
        onLine: (String) -> Unit,
    ): Result<String> = runCatching {
        val host = sanitizeHost(hostRaw).getOrThrow()
        val safeMax = maxHops.coerceIn(1, 64)
        val safeTimeout = timeoutSec.coerceIn(1, 5)
        val sysBin = tracerouteBinary
        if (sysBin != null) {
            onLine("使用系统命令: $sysBin -m $safeMax -w $safeTimeout $host")
            val process =
                ProcessBuilder(sysBin, "-n", "-m", safeMax.toString(), "-w", safeTimeout.toString(), host)
                    .redirectErrorStream(true)
                    .start()
            handle?.attachProcess(process)
            try {
                val reader = process.inputStream.bufferedReader()
                while (currentCoroutineContext().isActive && handle?.cancelled != true) {
                    val line = reader.readLine() ?: break
                    onLine(line)
                }
                if (handle?.cancelled == true || !currentCoroutineContext().isActive) {
                    runCatching { process.destroy() }
                    runCatching { process.destroyForcibly() }
                }
                process.waitFor()
            } finally {
                handle?.attachProcess(null)
                runCatching { process.destroy() }
                runCatching { process.destroyForcibly() }
            }
            return@runCatching if (handle?.cancelled == true) "已停止" else "完成"
        }

        val targetIp = runCatching { InetAddress.getByName(host).hostAddress }.getOrNull()
        onLine("系统无 traceroute 命令，使用 ICMP TTL 逐跳探测")
        onLine("traceroute to $host (${targetIp ?: "?"}), $safeMax hops max")
        for (ttl in 1..safeMax) {
            if (!currentCoroutineContext().isActive || handle?.cancelled == true) break
            val hop = probeSingleHop(host, targetIp, ttl, safeTimeout, handle)
            if (handle?.cancelled == true || !currentCoroutineContext().isActive) break
            val ipText = hop.ip ?: "*"
            val rttText = hop.rttMs?.let { "${"%.2f".format(it)} ms" } ?: "*"
            onLine("${ttl.toString().padStart(2)}  $ipText  $rttText")
            if (hop.reachedTarget) break
        }
        if (handle?.cancelled == true) {
            onLine("--- 已停止 ---")
            "已停止"
        } else {
            "完成"
        }
    }

    /** 持续运行 MTR 风格逐跳统计，每完成一轮通过 [onUpdate] 回调完整表格快照。 */
    suspend fun runMtr(
        hostRaw: String,
        maxHops: Int,
        rounds: Int,
        timeoutSec: Int,
        handle: ProbeHandle? = null,
        onStatus: (String) -> Unit,
        onUpdate: (List<MtrHopStat>) -> Unit,
    ): Result<Unit> = runCatching {
        val host = sanitizeHost(hostRaw).getOrThrow()
        val safeMax = maxHops.coerceIn(1, 30)
        val safeRounds = rounds.coerceIn(1, 200)
        val safeTimeout = timeoutSec.coerceIn(1, 3)
        val targetIp = runCatching { InetAddress.getByName(host).hostAddress }.getOrNull()
        onStatus("MTR 目标: $host (${targetIp ?: "?"}) · 最多 $safeMax 跳 · $safeRounds 轮")

        val stats = linkedMapOf<Int, MtrHopStat>()
        var discoveredEnd = safeMax

        for (round in 1..safeRounds) {
            if (!currentCoroutineContext().isActive || handle?.cancelled == true) break
            onStatus("第 $round/$safeRounds 轮 · 目标 $host (${targetIp ?: "?"})")
            for (ttl in 1..discoveredEnd) {
                if (!currentCoroutineContext().isActive || handle?.cancelled == true) break
                val hop = probeSingleHop(host, targetIp, ttl, safeTimeout, handle)
                if (handle?.cancelled == true || !currentCoroutineContext().isActive) break
                val prev = stats[ttl] ?: MtrHopStat(ttl = ttl)
                val ok = hop.ip != null && hop.rttMs != null
                val next =
                    MtrHopStat(
                        ttl = ttl,
                        ip = hop.ip ?: prev.ip,
                        sent = prev.sent + 1,
                        received = prev.received + if (ok) 1 else 0,
                        lastMs = if (ok) hop.rttMs else prev.lastMs,
                        bestMs =
                            if (ok) {
                                val v = hop.rttMs!!
                                if (prev.bestMs == null || v < prev.bestMs) v else prev.bestMs
                            } else {
                                prev.bestMs
                            },
                        worstMs =
                            if (ok) {
                                val v = hop.rttMs!!
                                if (prev.worstMs == null || v > prev.worstMs) v else prev.worstMs
                            } else {
                                prev.worstMs
                            },
                        totalMs = prev.totalMs + if (ok) hop.rttMs!! else 0.0,
                    )
                stats[ttl] = next
                if (hop.reachedTarget) {
                    discoveredEnd = ttl
                    onUpdate(stats.values.filter { it.ttl <= discoveredEnd })
                    break
                }
                onUpdate(stats.values.filter { it.ttl <= discoveredEnd })
            }
            if (round < safeRounds && currentCoroutineContext().isActive && handle?.cancelled != true) {
                delay(400)
            }
        }
        onStatus(if (handle?.cancelled == true) "MTR 已停止" else "MTR 已完成（共 $discoveredEnd 跳）")
    }

    /** 使用 ping -t <ttl> 探测单跳路由器 IP 与 RTT。 */
    private fun probeSingleHop(
        host: String,
        targetIp: String?,
        ttl: Int,
        timeoutSec: Int,
        handle: ProbeHandle? = null,
    ): TraceHop {
        if (handle?.cancelled == true) return TraceHop(ttl = ttl, ip = null, rttMs = null)
        val cmd = listOf(pingBinary, "-n", "-c", "1", "-W", timeoutSec.toString(), "-t", ttl.toString(), host)
        val startNs = System.nanoTime()
        val output =
            runCatching {
                val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
                handle?.attachProcess(p)
                try {
                    val (bytes, truncated) = NetProxyResolver.readCappedBytes(p.inputStream, MAX_HOP_OUTPUT_BYTES)
                    if (truncated) {
                        runCatching { p.destroyForcibly() }
                    }
                    p.waitFor()
                    String(bytes, Charsets.UTF_8)
                } finally {
                    handle?.attachProcess(null)
                    runCatching { p.destroy() }
                    runCatching { p.destroyForcibly() }
                }
            }.getOrDefault("")
        val fallbackMs = (System.nanoTime() - startNs) / 1_000_000.0
        val ip =
            fromIpRegex.find(output)?.groupValues?.getOrNull(1)
                ?: if (output.contains("Time to live exceeded", ignoreCase = true) ||
                    output.contains("time=", ignoreCase = true)
                ) {
                    ipv4Regex.findAll(output).map { it.value }.firstOrNull { it != targetIp }
                } else {
                    null
                }
        val rtt =
            timeMsRegex.find(output)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                ?: if (ip != null) fallbackMs else null
        val reached =
            targetIp != null && ip == targetIp ||
                (output.contains("1 received", ignoreCase = true) || output.contains("1 packets received", ignoreCase = true))
        return TraceHop(ttl = ttl, ip = ip, rttMs = rtt, reachedTarget = reached)
    }
}

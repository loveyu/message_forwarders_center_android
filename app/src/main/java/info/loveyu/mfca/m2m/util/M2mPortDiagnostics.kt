package info.loveyu.mfca.m2m.util

import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** 本地代理端口冲突诊断结果。 */
data class M2mPortConflictDiagnosis(
    val port: Int,
    val reason: String,
    val suggestedPort: Int?,
)

/** 启动阶段捕获到明确本地代理端口冲突时抛出的结构化异常。 */
internal class M2mPortConflictException(
    val diagnosis: M2mPortConflictDiagnosis,
) : IllegalStateException(
        buildString {
            append(diagnosis.reason)
            diagnosis.suggestedPort?.let { append("，建议改用端口 $it") }
        },
    )

/**
 * 本地代理端口诊断工具：
 * 1. 读取本机内核临时端口区间，识别高风险端口；
 * 2. 区分“被其他进程活跃监听占用”与“临时端口区间 TCP 自连/TIME-WAIT 占口”；
 * 3. 实测并推荐一个当前空闲、且避开临时端口区间的安全端口。
 */
internal object M2mPortDiagnostics {
    private val DEFAULT_EPHEMERAL_RANGE = 32768..60999
    private val PREFERRED_SAFE_PORTS = listOf(17890, 27890, 17891, 17892, 27891, 18890, 19890, 20890, 28890)
    private const val FALLBACK_SCAN_START = 17900
    private const val FALLBACK_SCAN_END = 17999

    /** 读取系统临时端口区间，无法读取时回退为标准 Linux 默认区间 32768..60999。 */
    fun readEphemeralPortRange(
        procFile: File = File("/proc/sys/net/ipv4/ip_local_port_range"),
    ): IntRange {
        val text = runCatching { procFile.readText().trim() }.getOrNull() ?: return DEFAULT_EPHEMERAL_RANGE
        return parseEphemeralPortRange(text) ?: DEFAULT_EPHEMERAL_RANGE
    }

    internal fun parseEphemeralPortRange(raw: String): IntRange? {
        val parts = raw.trim().split(Regex("\\s+"))
        if (parts.size < 2) return null
        val start = parts[0].toIntOrNull() ?: return null
        val end = parts[1].toIntOrNull() ?: return null
        if (start !in 1024..65535 || end !in start..65535) return null
        return start..end
    }

    /** 检查端口是否处于指定临时端口区间内。 */
    fun isInEphemeralRange(port: Int, range: IntRange = readEphemeralPortRange()): Boolean = port in range

    /** 探测本机端口当前是否可直接绑定监听（不启用 SO_REUSEADDR，以与真实 bind 冲突一致）。 */
    fun isPortBindable(port: Int): Boolean {
        if (port !in 1024..65535) return false
        return try {
            ServerSocket().use { ss ->
                ss.reuseAddress = false
                ss.bind(InetSocketAddress("127.0.0.1", port))
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** 探测 127.0.0.1:[port] 是否有活跃监听；先绑定随机源端口并避开目标端口，物理杜绝 TCP Self-Connect。 */
    fun canConnectAvoidSelf(port: Int, timeoutMs: Int = 300): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { socket ->
                socket.bind(InetSocketAddress("127.0.0.1", 0))
                if (socket.localPort == port) return false
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** 在系统临时端口区间之外实测并返回一个当前可绑定的安全端口。 */
    fun suggestSafeAvailablePort(
        excludePort: Int? = null,
        ephemeralRange: IntRange = readEphemeralPortRange(),
        bindProbe: (Int) -> Boolean = ::isPortBindable,
    ): Int? {
        val candidates =
            sequence {
                yieldAll(PREFERRED_SAFE_PORTS)
                for (p in FALLBACK_SCAN_START..FALLBACK_SCAN_END) yield(p)
            }
        return candidates.firstOrNull { port ->
            port != excludePort && port !in ephemeralRange && bindProbe(port)
        }
    }

    /**
     * 诊断指定本地端口绑定失败的原因并给出立即可用的安全建议端口。
     */
    fun diagnosePortConflict(
        port: Int,
        ephemeralRange: IntRange = readEphemeralPortRange(),
        connectProbe: (Int) -> Boolean = ::canConnectAvoidSelf,
        bindProbe: (Int) -> Boolean = ::isPortBindable,
        selfConnectTimeWaitDetected: Boolean = hasSelfConnectTimeWait(port),
    ): M2mPortConflictDiagnosis {
        val suggested = suggestSafeAvailablePort(excludePort = port, ephemeralRange = ephemeralRange, bindProbe = bindProbe)
        val reason =
            when {
                connectProbe(port) ->
                    "本地端口 $port 已被其他进程监听占用（如正式版或其他代理应用）"
                selfConnectTimeWaitDetected ->
                    "本地端口 $port 发生 TCP 自连占口（TIME-WAIT），位于系统临时端口区间（${ephemeralRange.first}–${ephemeralRange.last}）"
                port in ephemeralRange ->
                    "本地端口 $port 位于系统临时端口区间（${ephemeralRange.first}–${ephemeralRange.last}），重连时易触发自连/TIME-WAIT 占口"
                else ->
                    "本地端口 $port 当前不可用（可能处于 TIME-WAIT 或被其他进程占用）"
            }
        return M2mPortConflictDiagnosis(
            port = port,
            reason = reason,
            suggestedPort = suggested,
        )
    }

    /** 尽力检查 `/proc/net/tcp` 是否存在 `127.0.0.1:port <-> 127.0.0.1:port` 的 TIME-WAIT 记录（无权限时返回 false）。 */
    internal fun hasSelfConnectTimeWait(
        port: Int,
        procNetTcp: File = File("/proc/net/tcp"),
    ): Boolean {
        val hexPort = "%04X".format(port)
        val selfPair = "0100007F:$hexPort 0100007F:$hexPort 06"
        return runCatching {
            procNetTcp.useLines { lines -> lines.any { it.contains(selfPair, ignoreCase = true) } }
        }.getOrDefault(false)
    }
}

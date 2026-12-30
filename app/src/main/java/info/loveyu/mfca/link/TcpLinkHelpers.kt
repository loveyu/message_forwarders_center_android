package info.loveyu.mfca.link

import android.content.Context
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.util.network.NetworkChecker
import java.net.Socket
import java.net.URLDecoder

/** 解析 TCP DSN 查询参数，保留密码/参数中的 `+` 号。 */
internal fun parseTcpUrlParams(url: String): Pair<String, Map<String, String>> {
    val params = mutableMapOf<String, String>()
    val queryStart = url.indexOf('?')
    if (queryStart == -1) return Pair(url, params)
    val queryString = url.substring(queryStart + 1)
    val cleanUrl = url.substring(0, queryStart)
    queryString.split('&').forEach { param ->
        val kv = param.split('=', limit = 2)
        if (kv.size == 2) {
            params[URLDecoder.decode(kv[0].replace("+", "%2B"), "UTF-8")] =
                URLDecoder.decode(kv[1].replace("+", "%2B"), "UTF-8")
        }
    }
    return Pair(cleanUrl, params)
}

/** 构造 TCP 连接展示详情。 */
internal fun buildTcpConnectionDetails(
    dsn: String?,
    host: String,
    port: Int,
    frameProtocolName: String,
    maxLength: Int,
    readTimeoutMs: Long,
    writeTimeoutMs: Long,
    splitDelimiterHex: String?,
    resolvedIp: String?,
): Map<String, String> {
    val details = mutableMapOf<String, String>()
    details["protocol"] = if (dsn?.startsWith("ssl://") == true) "SSL/TCP" else "TCP"
    details["host"] = host
    details["port"] = port.toString()
    details["frameProtocol"] = frameProtocolName
    details["maxLength"] = maxLength.toString()
    details["readTimeout"] = "${readTimeoutMs}ms"
    details["writeTimeout"] = "${writeTimeoutMs}ms"
    if (frameProtocolName == "split") {
        splitDelimiterHex?.let { details["split"] = it }
    }
    resolvedIp?.let { if (it != host) details["resolved_ip"] = it }
    return details
}

/** 连接失败后核对链路网络条件是否已失配（切网瞬态中断不记为链路故障）。 */
internal fun isTcpConditionMismatchAfterFailure(context: Context, config: LinkConfig): Boolean {
    if (config.whenCondition == null && config.deny == null) return false
    return runCatching {
        NetworkChecker.invalidateCache()
        !NetworkChecker.shouldEnable(context, config.whenCondition, config.deny)
    }.getOrDefault(false)
}

internal fun closeTcpSocketQuietly(s: Socket?) {
    runCatching { s?.close() }
}

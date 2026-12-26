package info.loveyu.mfca.tools

import info.loveyu.mfca.m2m.core.M2mManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLEncoder
import kotlin.random.Random
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject

/** DNS 查询模式。 */
internal enum class DnsQueryMode(val label: String) {
    SYSTEM("系统 DNS"),
    UDP("UDP 服务器"),
    DOH("DoH (HTTPS)"),
    M2M("M2M API"),
}

internal data class DnsRecordItem(
    val name: String,
    val type: String,
    val ttl: Long?,
    val data: String,
)

internal data class DnsLookupResult(
    val modeLabel: String,
    val server: String,
    val domain: String,
    val recordType: String,
    val status: String,
    val latencyMs: Long,
    val records: List<DnsRecordItem>,
)

/** 网络调试用 DNS 查询工具：支持系统 DNS、指定 UDP DNS、DoH（可选代理）和 M2M 本地 API。 */
internal object NetDnsTool {
    val RECORD_TYPES = listOf("A", "AAAA", "CNAME", "TXT", "MX", "NS")
    const val DEFAULT_UDP_SERVER = "223.5.5.5"
    const val DEFAULT_DOH_URL = "https://dns.alidns.com/resolve"

    private const val MAX_DOH_BODY_BYTES = 64 * 1024

    fun query(
        domain: String,
        recordType: String,
        mode: DnsQueryMode,
        server: String,
        proxyConfig: NetProxyConfig,
        timeoutMs: Int = 5_000,
        onCancelAttach: ((cancelAction: () -> Unit) -> Unit)? = null,
    ): Result<DnsLookupResult> {
        val target = domain.trim()
        if (target.isEmpty()) return Result.failure(IllegalArgumentException("域名不能为空"))
        val type = recordType.uppercase()
        return when (mode) {
            DnsQueryMode.SYSTEM -> querySystem(target, type)
            DnsQueryMode.UDP -> queryUdp(target, type, server.ifBlank { DEFAULT_UDP_SERVER }, timeoutMs, onCancelAttach)
            DnsQueryMode.DOH ->
                queryDoh(target, type, server.ifBlank { DEFAULT_DOH_URL }, proxyConfig, timeoutMs, onCancelAttach)
            DnsQueryMode.M2M -> queryM2m(target, type)
        }
    }

    private fun querySystem(domain: String, recordType: String): Result<DnsLookupResult> = runCatching {
        val start = System.currentTimeMillis()
        val addrs = InetAddress.getAllByName(domain)
        val latency = System.currentTimeMillis() - start
        val filtered =
            addrs.filter { addr ->
                when (recordType) {
                    "A" -> addr.address.size == 4
                    "AAAA" -> addr.address.size == 16
                    else -> true
                }
            }
        val items =
            filtered.map { addr ->
                DnsRecordItem(
                    name = domain,
                    type = if (addr.address.size == 4) "A" else "AAAA",
                    ttl = null,
                    data = addr.hostAddress ?: "",
                )
            }
        DnsLookupResult(
            modeLabel = DnsQueryMode.SYSTEM.label,
            server = "系统默认",
            domain = domain,
            recordType = recordType,
            status = "NOERROR",
            latencyMs = latency,
            records = items,
        )
    }

    private fun queryM2m(domain: String, recordType: String): Result<DnsLookupResult> {
        val start = System.currentTimeMillis()
        return M2mManager.queryDns(domain, recordType).map { res ->
            DnsLookupResult(
                modeLabel = DnsQueryMode.M2M.label,
                server = "mihomo /dns/query",
                domain = res.questionName,
                recordType = res.questionType,
                status = if (res.status == 0) "NOERROR" else "RCODE=${res.status}",
                latencyMs = System.currentTimeMillis() - start,
                records =
                    res.answers.map { ans ->
                        DnsRecordItem(
                            name = ans.name,
                            type = typeCodeToName(ans.type),
                            ttl = ans.ttl.toLong(),
                            data = ans.data,
                        )
                    },
            )
        }
    }

    private fun queryDoh(
        domain: String,
        recordType: String,
        dohUrl: String,
        proxyConfig: NetProxyConfig,
        timeoutMs: Int,
        onCancelAttach: ((cancelAction: () -> Unit) -> Unit)? = null,
    ): Result<DnsLookupResult> = runCatching {
        val proxy = NetProxyResolver.resolve(proxyConfig).getOrThrow()
        val sep = if (dohUrl.contains('?')) "&" else "?"
        val url =
            "${dohUrl.trim()}${sep}name=${URLEncoder.encode(domain, "UTF-8")}&type=${URLEncoder.encode(recordType, "UTF-8")}"
        val client = NetProxyResolver.buildOkHttpClient(proxy = proxy, timeoutMs = timeoutMs.toLong())
        val req =
            Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .get()
                .build()
        val start = System.currentTimeMillis()
        val call: Call = client.newCall(req)
        onCancelAttach?.invoke { call.cancel() }
        call.execute().use { resp ->
            val latency = System.currentTimeMillis() - start
            val respBody = resp.body
            val body =
                if (respBody != null) {
                    val (bytes, truncated) = NetProxyResolver.readCappedBytes(respBody.byteStream(), MAX_DOH_BODY_BYTES)
                    if (truncated) error("DoH 响应超过 ${MAX_DOH_BODY_BYTES / 1024} KB 上限")
                    String(bytes, Charsets.UTF_8)
                } else {
                    ""
                }
            if (!resp.isSuccessful) {
                error("DoH HTTP ${resp.code}: ${body.take(200)}")
            }
            val json = JSONObject(body)
            val statusCode = json.optInt("Status", -1)
            val answers = json.optJSONArray("Answer")
            val records = mutableListOf<DnsRecordItem>()
            if (answers != null) {
                for (i in 0 until answers.length()) {
                    val obj = answers.optJSONObject(i) ?: continue
                    records.add(
                        DnsRecordItem(
                            name = obj.optString("name", domain).trimEnd('.'),
                            type = typeCodeToName(obj.optInt("type", 0)),
                            ttl = if (obj.has("TTL")) obj.optLong("TTL") else null,
                            data = obj.optString("data", "").trimEnd('.'),
                        ),
                    )
                }
            }
            val viaText = if (proxy != null) "$dohUrl (经 ${proxy.summary()})" else dohUrl
            DnsLookupResult(
                modeLabel = DnsQueryMode.DOH.label,
                server = viaText,
                domain = domain,
                recordType = recordType,
                status = rcodeToName(statusCode),
                latencyMs = latency,
                records = records,
            )
        }
    }

    private fun queryUdp(
        domain: String,
        recordType: String,
        serverRaw: String,
        timeoutMs: Int,
        onCancelAttach: ((cancelAction: () -> Unit) -> Unit)? = null,
    ): Result<DnsLookupResult> = runCatching {
        val (host, port) = parseHostPort(serverRaw.trim(), 53)
        val qtype = typeNameToCode(recordType)
        val txId = Random.nextInt(1, 65535)
        val queryBytes = buildDnsQuery(txId, domain, qtype)
        val serverAddr = InetAddress.getByName(host)

        val start = System.currentTimeMillis()
        val respBytes =
            DatagramSocket().use { socket ->
                onCancelAttach?.invoke { runCatching { socket.close() } }
                socket.soTimeout = timeoutMs.coerceIn(1_000, 15_000)
                socket.send(DatagramPacket(queryBytes, queryBytes.size, serverAddr, port))
                val buf = ByteArray(4096)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                buf.copyOf(packet.length)
            }
        val latency = System.currentTimeMillis() - start
        val (status, records) = parseDnsResponse(respBytes, expectedTxId = txId)
        DnsLookupResult(
            modeLabel = DnsQueryMode.UDP.label,
            server = "$host:$port",
            domain = domain,
            recordType = recordType,
            status = status,
            latencyMs = latency,
            records = records,
        )
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int> {
        if (raw.startsWith("[")) {
            val end = raw.indexOf(']')
            if (end > 0) {
                val host = raw.substring(1, end)
                val rest = raw.substring(end + 1)
                val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: defaultPort else defaultPort
                return host to port
            }
        }
        val colonIdx = raw.lastIndexOf(':')
        if (colonIdx > 0 && raw.indexOf(':') == colonIdx) {
            val port = raw.substring(colonIdx + 1).toIntOrNull()
            if (port != null) return raw.substring(0, colonIdx) to port
        }
        return raw to defaultPort
    }

    private fun buildDnsQuery(txId: Int, domain: String, qtype: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // Header (12 bytes)
        out.write((txId shr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01) // RD = 1
        out.write(0x00)
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        repeat(6) { out.write(0x00) } // ANCOUNT / NSCOUNT / ARCOUNT = 0
        // QNAME
        domain.trimEnd('.').split('.').filter { it.isNotEmpty() }.forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0x00)
        // QTYPE & QCLASS (IN = 1)
        out.write((qtype shr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write(0x00)
        out.write(0x01)
        return out.toByteArray()
    }

    internal fun parseDnsResponse(
        data: ByteArray,
        expectedTxId: Int? = null,
    ): Pair<String, List<DnsRecordItem>> {
        if (data.size < 12) return "FORMERR" to emptyList()
        if (expectedTxId != null) {
            val actualTxId = readU16(data, 0)
            if (actualTxId != expectedTxId) {
                throw IOException("DNS 响应事务 ID 不匹配 (expected=$expectedTxId, actual=$actualTxId)")
            }
        }
        val rcode = data[3].toInt() and 0x0F
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)
        var offset = 12
        repeat(qdCount) {
            val (_, next) = readName(data, offset)
            if (next + 4 > data.size) return "FORMERR" to emptyList()
            offset = next + 4
        }
        val records = mutableListOf<DnsRecordItem>()
        for (i in 0 until anCount) {
            if (offset >= data.size) break
            val (name, afterName) = readName(data, offset)
            if (afterName + 10 > data.size) break
            val type = readU16(data, afterName)
            val ttl = readU32(data, afterName + 4)
            val rdLength = readU16(data, afterName + 8)
            val rdataStart = afterName + 10
            if (rdataStart + rdLength > data.size) break
            val rdataEnd = rdataStart + rdLength
            val value =
                when (type) {
                    1 -> if (rdLength == 4) InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataEnd)).hostAddress ?: "" else ""
                    28 -> if (rdLength == 16) InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataEnd)).hostAddress ?: "" else ""
                    2, 5 -> readName(data, rdataStart).first
                    15 -> {
                        if (rdLength >= 3) {
                            val pref = readU16(data, rdataStart)
                            val exchange = readName(data, rdataStart + 2).first
                            "$pref $exchange"
                        } else {
                            ""
                        }
                    }
                    16 -> parseTxtRdata(data, rdataStart, rdataEnd)
                    else -> "${rdLength} bytes"
                }
            records.add(DnsRecordItem(name = name, type = typeCodeToName(type), ttl = ttl, data = value))
            offset = rdataEnd
        }
        return rcodeToName(rcode) to records
    }

    private fun parseTxtRdata(data: ByteArray, start: Int, end: Int): String {
        val sb = StringBuilder()
        var pos = start
        while (pos < end) {
            val len = data[pos].toInt() and 0xFF
            pos++
            if (pos + len > end) break
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(String(data, pos, len, Charsets.UTF_8))
            pos += len
        }
        return sb.toString()
    }

    private fun readName(data: ByteArray, start: Int): Pair<String, Int> {
        val parts = mutableListOf<String>()
        var pos = start
        var jumped = false
        var endPos = start
        var guard = 0
        while (pos < data.size && guard < 64) {
            guard++
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                if (!jumped) endPos = pos + 1
                break
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= data.size) break
                val pointer = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (!jumped) endPos = pos + 2
                jumped = true
                pos = pointer
                continue
            }
            pos++
            if (pos + len > data.size) break
            parts.add(String(data, pos, len, Charsets.US_ASCII))
            pos += len
            if (!jumped) endPos = pos
        }
        return parts.joinToString(".") to endPos
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun typeNameToCode(type: String): Int =
        when (type.uppercase()) {
            "A" -> 1
            "NS" -> 2
            "CNAME" -> 5
            "MX" -> 15
            "TXT" -> 16
            "AAAA" -> 28
            else -> 1
        }

    private fun typeCodeToName(code: Int): String =
        when (code) {
            1 -> "A"
            2 -> "NS"
            5 -> "CNAME"
            15 -> "MX"
            16 -> "TXT"
            28 -> "AAAA"
            else -> "TYPE$code"
        }

    private fun rcodeToName(code: Int): String =
        when (code) {
            0 -> "NOERROR"
            1 -> "FORMERR"
            2 -> "SERVFAIL"
            3 -> "NXDOMAIN"
            5 -> "REFUSED"
            else -> "RCODE=$code"
        }
}

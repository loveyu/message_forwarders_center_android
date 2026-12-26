package info.loveyu.mfca.m2m.config

import android.util.Log
import info.loveyu.mfca.m2m.models.M2mConnectionItem
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.models.M2mDnsAnswer
import info.loveyu.mfca.m2m.models.M2mDnsQueryResult
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyDelayRecord
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import info.loveyu.mfca.m2m.models.M2mSubscriptionInfo
import info.loveyu.mfca.m2m.models.M2mVehicleType
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

/** mihomo 本地 REST API 运行时状态与操作客户端（代理/策略组/Provider 明细/活跃连接）。 */
internal object M2mRuntimeApiClient {
    const val DEFAULT_DELAY_TEST_URL = "https://www.gstatic.com/generate_204"
    const val DEFAULT_DELAY_TIMEOUT_MS = 5000

    // ── Proxies ──

    fun fetchProxies(apiPort: Int, apiSecret: String): Result<List<M2mProxyInfo>> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return runCatching {
            val body = request(apiPort, apiSecret, "GET", "/proxies")
            val json = JSONObject(body)
            val proxiesObj = json.optJSONObject("proxies") ?: return@runCatching emptyList()
            val list = mutableListOf<M2mProxyInfo>()
            for (key in proxiesObj.keys()) {
                val obj = proxiesObj.optJSONObject(key) ?: continue
                list.add(parseProxyObject(key, obj))
            }
            list
        }.onFailure { e ->
            Log.w("VPN", "Failed to fetch proxies: ${e.message}")
        }
    }

    fun selectProxy(
        apiPort: Int,
        apiSecret: String,
        groupName: String,
        proxyName: String,
    ): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val encodedGroup = encodeSegment(groupName)
        val payload = JSONObject().put("name", proxyName).toString()
        return runCatching {
            request(apiPort, apiSecret, "PUT", "/proxies/$encodedGroup", body = payload)
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to select proxy $proxyName in $groupName: ${e.message}")
        }
    }

    fun testProxyDelay(
        apiPort: Int,
        apiSecret: String,
        name: String,
        url: String = DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = DEFAULT_DELAY_TIMEOUT_MS,
    ): Result<Int> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val encodedName = encodeSegment(name)
        val encodedUrl = URLEncoder.encode(url, "UTF-8")
        val path = "/proxies/$encodedName/delay?timeout=$timeoutMs&url=$encodedUrl"
        return runCatching {
            val body =
                request(
                    apiPort,
                    apiSecret,
                    "GET",
                    path,
                    readTimeoutMs = (timeoutMs + 3000).coerceAtLeast(5000),
                )
            val json = JSONObject(body)
            val delay = json.optInt("delay", -1)
            if (delay <= 0) {
                error(json.optString("message", "测速失败"))
            }
            delay
        }.onFailure { e ->
            Log.w("VPN", "Failed to test delay for $name: ${e.message}")
        }
    }

    // ── Proxy Providers ──

    fun fetchProviderDetails(apiPort: Int, apiSecret: String): Result<List<M2mProviderDetail>> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return runCatching {
            val result = mutableListOf<M2mProviderDetail>()

            val proxyBody = request(apiPort, apiSecret, "GET", "/providers/proxies")
            val proxyProviders = JSONObject(proxyBody).optJSONObject("providers")
            if (proxyProviders != null) {
                for (key in proxyProviders.keys()) {
                    val obj = proxyProviders.optJSONObject(key) ?: continue
                    val proxiesArray = obj.optJSONArray("proxies")
                    val proxies = mutableListOf<M2mProxyInfo>()
                    if (proxiesArray != null) {
                        for (i in 0 until proxiesArray.length()) {
                            val p = proxiesArray.optJSONObject(i) ?: continue
                            proxies.add(parseProxyObject(p.optString("name", ""), p))
                        }
                    }
                    val subObj = obj.optJSONObject("subscriptionInfo")
                    val subInfo =
                        subObj?.let {
                            M2mSubscriptionInfo(
                                upload = it.optLong("Upload", 0L),
                                download = it.optLong("Download", 0L),
                                total = it.optLong("Total", 0L),
                                expire = it.optLong("Expire", 0L),
                            )
                        }
                    result.add(
                        M2mProviderDetail(
                            name = obj.optString("name", key),
                            type = M2mProviderType.Proxy,
                            vehicleType = parseVehicleType(obj.optString("vehicleType", "")),
                            updatedAt = obj.optString("updatedAt", ""),
                            proxyCount = proxies.size,
                            ruleCount = 0,
                            subscriptionUrl = subObj?.optString("URL", "") ?: "",
                            subscriptionInfo = subInfo,
                            proxies = proxies,
                        ),
                    )
                }
            }

            val ruleBody = request(apiPort, apiSecret, "GET", "/providers/rules")
            val ruleProviders = JSONObject(ruleBody).optJSONObject("providers")
            if (ruleProviders != null) {
                for (key in ruleProviders.keys()) {
                    val obj = ruleProviders.optJSONObject(key) ?: continue
                    result.add(
                        M2mProviderDetail(
                            name = obj.optString("name", key),
                            type = M2mProviderType.Rule,
                            vehicleType = parseVehicleType(obj.optString("vehicleType", "")),
                            updatedAt = obj.optString("updatedAt", ""),
                            proxyCount = 0,
                            ruleCount = obj.optInt("ruleCount", 0),
                        ),
                    )
                }
            }

            result.sortedWith(compareBy({ it.type.ordinal }, { it.name.lowercase() }))
        }.onFailure { e ->
            Log.w("VPN", "Failed to fetch provider details: ${e.message}")
        }
    }

    fun healthcheckProvider(
        apiPort: Int,
        apiSecret: String,
        name: String,
    ): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val encodedName = encodeSegment(name)
        return runCatching {
            request(
                apiPort,
                apiSecret,
                "GET",
                "/providers/proxies/$encodedName/healthcheck",
                readTimeoutMs = 30_000,
            )
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to healthcheck provider $name: ${e.message}")
        }
    }

    // ── Connections ──

    fun fetchConnections(apiPort: Int, apiSecret: String): Result<M2mConnectionsSnapshot> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return runCatching {
            val body = request(apiPort, apiSecret, "GET", "/connections")
            val json = JSONObject(body)
            val arr = json.optJSONArray("connections")
            val items = mutableListOf<M2mConnectionItem>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val meta = obj.optJSONObject("metadata")
                    val chainsArr = obj.optJSONArray("chains")
                    val chains = mutableListOf<String>()
                    if (chainsArr != null) {
                        for (j in 0 until chainsArr.length()) {
                            chainsArr.optString(j).takeIf { it.isNotEmpty() }?.let(chains::add)
                        }
                    }
                    items.add(
                        M2mConnectionItem(
                            id = obj.optString("id", ""),
                            host = meta?.optString("host", "") ?: "",
                            destinationIp = meta?.optString("destinationIP", "") ?: "",
                            destinationPort = meta?.optString("destinationPort", "") ?: "",
                            sourceIp = meta?.optString("sourceIP", "") ?: "",
                            sourcePort = meta?.optString("sourcePort", "") ?: "",
                            network = meta?.optString("network", "") ?: "",
                            type = meta?.optString("type", "") ?: "",
                            rule = obj.optString("rule", ""),
                            rulePayload = obj.optString("rulePayload", ""),
                            chains = chains,
                            upload = obj.optLong("upload", 0L),
                            download = obj.optLong("download", 0L),
                            start = obj.optString("start", ""),
                            process = meta?.optString("process", "") ?: "",
                        ),
                    )
                }
            }
            M2mConnectionsSnapshot(
                downloadTotal = json.optLong("downloadTotal", 0L),
                uploadTotal = json.optLong("uploadTotal", 0L),
                memory = json.optLong("memory", 0L),
                connections = items,
            )
        }.onFailure { e ->
            Log.w("VPN", "Failed to fetch connections: ${e.message}")
        }
    }

    fun closeConnection(apiPort: Int, apiSecret: String, id: String): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val encodedId = encodeSegment(id)
        return runCatching {
            request(apiPort, apiSecret, "DELETE", "/connections/$encodedId")
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to close connection $id: ${e.message}")
        }
    }

    fun closeAllConnections(
        apiPort: Int,
        apiSecret: String,
        connectTimeoutMs: Int = 1500,
        readTimeoutMs: Int = 2000,
    ): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return runCatching {
            request(
                apiPort = apiPort,
                apiSecret = apiSecret,
                method = "DELETE",
                path = "/connections",
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
            )
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to close all connections: ${e.message}")
        }
    }

    /** 清空 mihomo 内存 DNS 缓存（切网或重启时防止复用旧网卡解析结果）。 */
    fun flushDnsCache(
        apiPort: Int,
        apiSecret: String,
        connectTimeoutMs: Int = 1500,
        readTimeoutMs: Int = 2000,
    ): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return runCatching {
            request(
                apiPort = apiPort,
                apiSecret = apiSecret,
                method = "POST",
                path = "/cache/dns/flush",
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
            )
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to flush DNS cache: ${e.message}")
        }
    }

    // ── DNS Query & Log Level ──

    fun queryDns(
        apiPort: Int,
        apiSecret: String,
        name: String,
        type: String = "A",
    ): Result<M2mDnsQueryResult> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val encodedName = URLEncoder.encode(name.trim(), "UTF-8")
        val encodedType = URLEncoder.encode(type.trim().ifEmpty { "A" }.uppercase(), "UTF-8")
        val path = "/dns/query?name=$encodedName&type=$encodedType"
        return runCatching {
            val body = request(apiPort, apiSecret, "GET", path, readTimeoutMs = 10_000)
            val json = JSONObject(body)
            val arr = json.optJSONArray("Answer")
            val answers = mutableListOf<M2mDnsAnswer>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    answers.add(
                        M2mDnsAnswer(
                            name = obj.optString("name", ""),
                            type = obj.optInt("type", 0),
                            ttl = obj.optInt("TTL", obj.optInt("ttl", 0)),
                            data = obj.optString("data", ""),
                        ),
                    )
                }
            }
            M2mDnsQueryResult(
                status = json.optInt("Status", 0),
                questionName = name.trim(),
                questionType = type.trim().ifEmpty { "A" }.uppercase(),
                answers = answers,
            )
        }.onFailure { e ->
            Log.w("VPN", "Failed to query DNS for $name ($type): ${e.message}")
        }
    }

    fun patchLogLevel(
        apiPort: Int,
        apiSecret: String,
        level: M2mLogLevel,
    ): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val payload = JSONObject().put("log-level", level.name).toString()
        return runCatching {
            request(apiPort, apiSecret, "PATCH", "/configs", body = payload)
            Unit
        }.onFailure { e ->
            Log.w("VPN", "Failed to patch log-level to ${level.name}: ${e.message}")
        }
    }

    // ── Helpers ──

    private fun parseProxyObject(fallbackName: String, obj: JSONObject): M2mProxyInfo {
        val allArr = obj.optJSONArray("all")
        val all = mutableListOf<String>()
        if (allArr != null) {
            for (i in 0 until allArr.length()) {
                allArr.optString(i).takeIf { it.isNotEmpty() }?.let(all::add)
            }
        }
        val historyArr = obj.optJSONArray("history")
        val history = mutableListOf<M2mProxyDelayRecord>()
        if (historyArr != null) {
            for (i in 0 until historyArr.length()) {
                val h = historyArr.optJSONObject(i) ?: continue
                history.add(
                    M2mProxyDelayRecord(
                        time = h.optString("time", ""),
                        delay = h.optInt("delay", 0),
                    ),
                )
            }
        }
        return M2mProxyInfo(
            name = obj.optString("name", fallbackName).ifBlank { fallbackName },
            type = obj.optString("type", ""),
            alive = obj.optBoolean("alive", true),
            now = obj.optString("now", ""),
            all = all,
            udp = obj.optBoolean("udp", false),
            history = history,
        )
    }

    private fun parseVehicleType(raw: String): M2mVehicleType =
        when (raw.lowercase()) {
            "http" -> M2mVehicleType.HTTP
            "file" -> M2mVehicleType.File
            "compatible" -> M2mVehicleType.Compatible
            else -> M2mVehicleType.HTTP
        }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun request(
        apiPort: Int,
        apiSecret: String,
        method: String,
        path: String,
        body: String? = null,
        connectTimeoutMs: Int = 2500,
        readTimeoutMs: Int = 5000,
    ): String {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://127.0.0.1:$apiPort$path")
            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            if (apiSecret.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiSecret")
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrNull()
                error(msg?.takeIf { it.isNotBlank() } ?: "HTTP $code")
            }
            return text
        } finally {
            conn?.disconnect()
        }
    }
}

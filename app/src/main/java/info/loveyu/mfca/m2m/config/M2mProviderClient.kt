package info.loveyu.mfca.m2m.config

import android.util.Log
import info.loveyu.mfca.m2m.models.M2mProviderInfo
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mVehicleType
import info.loveyu.mfca.util.LogManager
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import org.json.JSONObject

internal object M2mProviderClient {
    fun fetchProviders(apiPort: Int, apiSecret: String): Result<Map<String, M2mProviderInfo>> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        return try {
            val providers = mutableMapOf<String, M2mProviderInfo>()

            val proxyBody = getLocalJson(apiPort, apiSecret, "/providers/proxies")
            val proxyJson = JSONObject(proxyBody)
            val proxyProviders = proxyJson.optJSONObject("providers")
            if (proxyProviders != null) {
                for (key in proxyProviders.keys()) {
                    val obj = proxyProviders.getJSONObject(key)
                    val subInfo = obj.optJSONObject("subscriptionInfo")
                    providers[key] = M2mProviderInfo(
                        name = obj.optString("name", key),
                        type = M2mProviderType.Proxy,
                        vehicleType = parseVehicleType(obj.optString("vehicleType", "")),
                        updatedAt = obj.optString("updatedAt", ""),
                        proxyCount = obj.optJSONArray("proxies")?.length() ?: 0,
                        ruleCount = 0,
                        subscriptionUrl = subInfo?.optString("URL", "") ?: "",
                    )
                }
            }

            val ruleBody = getLocalJson(apiPort, apiSecret, "/providers/rules")
            val ruleJson = JSONObject(ruleBody)
            val ruleProviders = ruleJson.optJSONObject("providers")
            if (ruleProviders != null) {
                for (key in ruleProviders.keys()) {
                    val obj = ruleProviders.getJSONObject(key)
                    providers[key] = M2mProviderInfo(
                        name = obj.optString("name", key),
                        type = M2mProviderType.Rule,
                        vehicleType = parseVehicleType(obj.optString("vehicleType", "")),
                        updatedAt = obj.optString("updatedAt", ""),
                        proxyCount = 0,
                        ruleCount = obj.optInt("ruleCount", 0),
                    )
                }
            }

            Result.success(providers)
        } catch (e: Exception) {
            Log.w("VPN", "Failed to fetch providers: ${e.message}")
            Result.failure(e)
        }
    }

    fun updateProvider(apiPort: Int, apiSecret: String, name: String, type: M2mProviderType): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val endpoint = when (type) {
            M2mProviderType.Proxy -> "proxies"
            M2mProviderType.Rule -> "rules"
        }
        val encodedName = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        return putLocal(apiPort, apiSecret, "/providers/$endpoint/$encodedName", readTimeoutMs = 30_000)
    }

    fun updateAllProviders(apiPort: Int, apiSecret: String, type: M2mProviderType): Result<Unit> {
        if (apiPort == 0) return Result.failure(IllegalStateException("API not ready"))
        val endpoint = when (type) {
            M2mProviderType.Proxy -> "proxies"
            M2mProviderType.Rule -> "rules"
        }
        return putLocal(apiPort, apiSecret, "/providers/$endpoint", readTimeoutMs = 30_000)
    }

    private fun getLocalJson(apiPort: Int, apiSecret: String, path: String): String {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://127.0.0.1:$apiPort$path")
            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 2000
            conn.readTimeout = 5000
            if (apiSecret.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiSecret")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn?.disconnect()
        }
    }

    private fun putLocal(apiPort: Int, apiSecret: String, path: String, readTimeoutMs: Int): Result<Unit> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://127.0.0.1:$apiPort$path")
            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = 5000
            conn.readTimeout = readTimeoutMs
            if (apiSecret.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiSecret")
            }
            conn.outputStream.use { it.write("{}".toByteArray()) }
            val code = conn.responseCode
            runCatching { (if (code in 200..299) conn.inputStream else conn.errorStream)?.close() }
            if (code in 200..299) Result.success(Unit) else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Log.w("VPN", "Failed to PUT $path: ${e.message}")
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseVehicleType(raw: String): M2mVehicleType {
        return when (raw.lowercase()) {
            "http" -> M2mVehicleType.HTTP
            "file" -> M2mVehicleType.File
            "compatible" -> M2mVehicleType.Compatible
            else -> M2mVehicleType.HTTP
        }
    }
}

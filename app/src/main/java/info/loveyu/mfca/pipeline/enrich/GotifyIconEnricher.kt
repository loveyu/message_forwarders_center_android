package info.loveyu.mfca.pipeline.enrich

import android.content.Context
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.util.CertResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.http.GotifyApiConfig
import info.loveyu.mfca.util.http.GotifyApiSupport
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Gotify 应用图标丰富器
 *
 * 通过 Gotify REST API 获取应用图标 URL 并注入到消息 JSON 的 icon 字段。
 * 使用内存缓存减少 API 调用，缓存 24 小时后自动失效。
 *
 * Gotify 消息格式: {"id":1, "appid":5, "message":"...", "title":"...", ...}
 * Gotify 应用 API: GET /application (Header: X-Gotify-Key: <token>)
 * 应用响应: [{"id":5, "image":"image/image.jpeg", ...}, ...]
 */
class GotifyIconEnricher(private val context: Context?) : Enricher {

    override val type = "gotifyIcon"

    private val client: OkHttpClient by lazy {
        info.loveyu.mfca.output.http.HttpOutput.newSharedClientBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // 内存缓存: linkId -> (appid -> iconUrl)
    private val appIconCache = ConcurrentHashMap<String, Pair<Long, Map<Int, String>>>()
    // 按 linkId 缓存继承 TLS/insecure 后的 OkHttpClient（共享全局连接池）
    private val linkClients = ConcurrentHashMap<String, OkHttpClient>()
    // 失败冷却负缓存：避免 Gotify 接口不可用时突发消息串行超时雪崩
    private val failureCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val fetchLocks = Array(16) { Mutex() }

    private fun lockFor(key: String): Mutex =
        fetchLocks[(key.hashCode() and Int.MAX_VALUE) % fetchLocks.size]

    companion object {
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L // 24 hours
        private const val FAILURE_COOLDOWN_MS = 30_000L
    }

    override suspend fun enrich(json: JSONObject, parameter: String): JSONObject? {
        val appid = json.optInt("appid", -1)
        if (appid == -1) {
            LogManager.logDebug("ENRICH", "No appid found in message, skipping gotifyIcon enrich")
            return null
        }

        // Get icon URL from cache or API
        val iconUrl = getAppIconUrl(parameter, appid)
        if (iconUrl == null) {
            LogManager.logDebug("ENRICH", "No icon URL found for appid=$appid on parameter=$parameter")
            return null
        }

        // Inject icon field
        json.put("icon", iconUrl)
        LogManager.logDebug(
            "ENRICH",
            "Injected icon URL for appid=$appid: ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(iconUrl)}",
        )
        return json
    }

    /**
     * 获取应用图标 URL，优先从缓存读取
     */
    private suspend fun getAppIconUrl(parameter: String, appid: Int): String? {
        // Check memory cache
        val cached = appIconCache[parameter]
        if (cached != null) {
            val (cachedAt, iconMap) = cached
            if (System.currentTimeMillis() - cachedAt < CACHE_TTL_MS) {
                return iconMap[appid]
            }
            appIconCache.remove(parameter, cached)
        }

        // Fetch from API
        val iconMap = fetchAppIcons(parameter) ?: return null
        return iconMap[appid]
    }

    /**
     * 调用 Gotify REST API 获取应用列表并构建 appid -> iconUrl 映射。
     *
     * 参数 [parameter] 可以是：
     * - input 名称（inputId）：从该 input 的 replayConfig 中读取 baseUrl/token
     * - link ID（linkId）：从 link DSN 中解析 baseUrl/token（适用于 WebSocket link）
     */
    private suspend fun fetchAppIcons(parameter: String): Map<Int, String>? {
        val (linkId, apiConfig) = resolveApiConfig(parameter) ?: return null
        if ((failureCooldownUntilMs[parameter] ?: 0L) > MonotonicClock.elapsedRealtimeMs()) {
            return null
        }

        return try {
            lockFor(parameter).withLock {
                // 锁内双重检查缓存与失败冷却，使用协程 Mutex 挂起不占 Dispatchers.IO 线程
                appIconCache[parameter]?.let { (cachedAt, iconMap) ->
                    if (System.currentTimeMillis() - cachedAt < CACHE_TTL_MS) {
                        return@withLock iconMap
                    }
                }
                if ((failureCooldownUntilMs[parameter] ?: 0L) > MonotonicClock.elapsedRealtimeMs()) {
                    return@withLock null
                }
                val parsed =
                    withContext(Dispatchers.IO) {
                        val url = "${apiConfig.baseUrl}/application"
                        val request =
                            Request.Builder()
                                .url(url)
                                .addHeader("X-Gotify-Key", apiConfig.token)
                                .get()
                                .build()
                        resolveHttpClient(linkId).newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                LogManager.logWarn(
                                    "ENRICH",
                                    "Gotify API returned ${response.code} for ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url)}",
                                )
                                return@use null
                            }
                            val (bytes, truncated) =
                                response.body?.byteStream()?.use { stream ->
                                    info.loveyu.mfca.tools.NetProxyResolver.readCappedBytes(stream, 2 * 1024 * 1024)
                                } ?: return@use null
                            if (truncated) return@use null
                            parseAppList(apiConfig.baseUrl, bytes.toString(Charsets.UTF_8))
                        }
                    }
                if (parsed != null) {
                    failureCooldownUntilMs.remove(parameter)
                    appIconCache[parameter] = System.currentTimeMillis() to parsed
                    LogManager.logDebug("ENRICH", "Cached ${parsed.size} app icons for parameter=$parameter")
                } else {
                    failureCooldownUntilMs[parameter] = MonotonicClock.elapsedRealtimeMs() + FAILURE_COOLDOWN_MS
                }
                parsed
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failureCooldownUntilMs[parameter] = MonotonicClock.elapsedRealtimeMs() + FAILURE_COOLDOWN_MS
            LogManager.logWarn(
                "ENRICH",
                "Failed to fetch Gotify apps: ${info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message.orEmpty())}",
            )
            null
        }
    }

    /** 继承对应 Link 的 TLS / insecure 配置（与 GotifyReplayClient 保持一致，避免自签证书拉取图标失败）。 */
    private fun resolveHttpClient(linkId: String?): OkHttpClient {
        if (linkId.isNullOrBlank()) return client
        val appCtx = context?.applicationContext ?: return client
        val linkConfig = LinkManager.getLinkConfig(linkId) ?: return client
        val isInsecure =
            linkConfig.dsn?.contains("insecure=true", ignoreCase = true) == true ||
                linkConfig.tls?.insecure == true
        if (!isInsecure && linkConfig.tls == null) return client
        linkClients[linkId]?.let { return it }
        val ssl = CertResolver.createSslConfig(linkConfig.tls, appCtx, "ENRICH", isInsecure)
            ?: return client
        val built =
            client
                .newBuilder()
                .sslSocketFactory(ssl.socketFactory, ssl.trustManager)
                .apply { if (isInsecure) hostnameVerifier { _, _ -> true } }
                .build()
        linkClients[linkId] = built
        return built
    }

    /**
     * 根据参数解析 Gotify API 配置：
     * 1. 若 parameter 是 input 名称且该 input 有 replayConfig，从 replayConfig 读取
     * 2. 否则将 parameter 视为 linkId，从 link DSN 解析（WebSocket link）
     */
    private fun resolveApiConfig(parameter: String): Pair<String, GotifyApiConfig>? {
        val inputConfig = InputManager.getLinkInputConfigByName(parameter)
        if (inputConfig?.replay != null) {
            val apiConfig = GotifyApiSupport.resolveApiConfig(inputConfig.linkId, inputConfig.replay)
            if (apiConfig == null) {
                LogManager.logWarn("ENRICH", "No Gotify API config in replay config for input=$parameter")
                return null
            }
            return inputConfig.linkId to apiConfig
        }

        if (LinkManager.getLinkConfig(parameter) == null) {
            LogManager.logWarn("ENRICH", "Neither input nor link found for parameter=$parameter")
            return null
        }
        val apiConfig = GotifyApiSupport.resolveApiConfig(parameter)
        if (apiConfig == null) {
            LogManager.logWarn("ENRICH", "No Gotify API config found for link=$parameter")
            return null
        }
        return parameter to apiConfig
    }

    /**
     * 解析 Gotify 应用列表 API 响应
     * 响应格式: [{"id":5, "image":"image/image.jpeg", "name":"MyApp", ...}, ...]
     */
    private fun parseAppList(baseUrl: String, responseBody: String): Map<Int, String>? {
        val iconMap = mutableMapOf<Int, String>()
        return try {
            val apps = org.json.JSONArray(responseBody)
            for (i in 0 until apps.length()) {
                val app = apps.getJSONObject(i)
                val id = app.getInt("id")
                val image = app.optString("image", "")
                if (image.isNotEmpty()) {
                    iconMap[id] = "$baseUrl/$image"
                }
            }
            iconMap
        } catch (e: Exception) {
            LogManager.logWarn("ENRICH", "Failed to parse Gotify app list: ${e.message}")
            // 解析异常返回 null，禁止把空结果缓存 24 小时
            null
        }
    }

    /**
     * 清理内存缓存
     */
    fun clearCache() {
        appIconCache.clear()
        linkClients.clear()
        failureCooldownUntilMs.clear()
        LogManager.logDebug("ENRICH", "GotifyIconEnricher cache cleared")
    }

    /** 共享 HttpOutput 连接池与 Dispatcher 由全局管理，此处不再销毁共享线程池。 */
    fun shutdown() {
    }
}

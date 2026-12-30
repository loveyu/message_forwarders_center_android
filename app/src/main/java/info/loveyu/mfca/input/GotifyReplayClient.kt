package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.tools.NetProxyResolver
import info.loveyu.mfca.util.CertResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.http.GotifyApiConfig
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal data class GotifyReplayPayload(
    val id: Long,
    val json: String,
)

internal data class GotifyMessagePage(
    val messages: List<GotifyReplayPayload>,
    val nextSince: Long?,
)

/**
 * 负责 Gotify REST API 分页拉取、TLS 继承、单页体积上限与可取消调用，供 [GotifyReplaySupport] 复用。
 */
internal class GotifyReplayClient(
    private val appContext: Context,
    private val config: LinkInputConfig,
    private val isRunning: () -> Boolean,
    private val extractIdFromJson: (JSONObject) -> Long?,
) {
    @Volatile private var activeCall: Call? = null
    @Volatile private var customClient: OkHttpClient? = null

    fun cancelActiveCall() {
        runCatching { activeCall?.cancel() }
        activeCall = null
    }

    /** 拉取大于 [lastProcessedId] 的全部缺失消息；任意分页请求失败返回 null，防止倒序分页截断丢旧消息。 */
    fun fetchMissingMessages(
        apiConfig: GotifyApiConfig,
        lastProcessedId: Long,
        rawPageSize: Int,
        rawMaxPages: Int,
        rawMaxMessages: Int,
    ): List<GotifyReplayPayload>? {
        val result = mutableListOf<GotifyReplayPayload>()
        val pageSize = rawPageSize.coerceIn(1, MAX_PAGE_SIZE)
        val maxPages = rawMaxPages.coerceIn(1, MAX_ALLOWED_PAGES)
        val maxMessages = rawMaxMessages.coerceIn(1, MAX_ALLOWED_MESSAGES)
        var since: Long? = null
        var pageCount = 0
        var truncated = false

        while (pageCount < maxPages && result.size < maxMessages) {
            val page = fetchPage(apiConfig, pageSize, since) ?: return null
            if (page.messages.isEmpty()) break

            val filtered = page.messages.filter { it.id > lastProcessedId }
            if (filtered.isEmpty()) break

            val remaining = maxMessages - result.size
            if (filtered.size > remaining) {
                result.addAll(filtered.take(remaining))
                truncated = true
                break
            }
            result.addAll(filtered)
            pageCount++

            if (filtered.size != page.messages.size || page.nextSince == null) {
                break
            }
            if (pageCount >= maxPages || result.size >= maxMessages) {
                truncated = true
                break
            }
            since = page.nextSince
        }

        if (truncated) {
            LogManager.logWarn(
                "REPLAY",
                "Gotify replay truncated for ${config.name}: capped at ${result.size} messages (maxMessages=$maxMessages, maxPages=$maxPages)",
            )
        }
        return result.asReversed()
    }

    fun fetchPage(apiConfig: GotifyApiConfig, limit: Int, since: Long?): GotifyMessagePage? {
        val url = buildMessagesUrl(apiConfig, limit, since) ?: return null
        val call =
            resolveHttpClient().newCall(
                Request.Builder()
                    .url(url)
                    .addHeader("X-Gotify-Key", apiConfig.token)
                    .get()
                    .build(),
            )
        activeCall = call
        if (!isRunning()) {
            runCatching { call.cancel() }
            if (activeCall === call) activeCall = null
            return null
        }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    LogManager.logWarn("REPLAY", "Gotify API returned ${response.code} for ${url.encodedPath}")
                    return null
                }
                val (bytes, truncated) =
                    response.body?.byteStream()?.use { stream ->
                        NetProxyResolver.readCappedBytes(stream, MAX_PAGE_BYTES)
                    } ?: return null
                if (truncated) {
                    LogManager.logWarn("REPLAY", "Gotify API response exceeded ${MAX_PAGE_BYTES}B limit for ${config.name}")
                    return null
                }
                parsePage(bytes.toString(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            if (isRunning()) {
                LogManager.logWarn("REPLAY", "Failed to call Gotify API for ${config.name}: ${e.message}")
            }
            null
        } finally {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    private fun resolveHttpClient(): OkHttpClient {
        val linkConfig = LinkManager.getLinkConfig(config.linkId)
        val isInsecure =
            linkConfig?.dsn?.contains("insecure=true", ignoreCase = true) == true ||
                linkConfig?.tls?.insecure == true
        if (!isInsecure && linkConfig?.tls == null) {
            return sharedClient
        }
        customClient?.let { return it }
        val built =
            CertResolver.createSslConfig(linkConfig.tls, appContext, "REPLAY", isInsecure)?.let { ssl ->
                sharedClient
                    .newBuilder()
                    .sslSocketFactory(ssl.socketFactory, ssl.trustManager)
                    .apply { if (isInsecure) hostnameVerifier { _, _ -> true } }
                    .build()
            } ?: sharedClient
        customClient = built
        return built
    }

    private fun buildMessagesUrl(apiConfig: GotifyApiConfig, limit: Int, since: Long?) =
        apiConfig.baseUrl.toHttpUrlOrNull()?.newBuilder()?.apply {
            apiConfig.applicationId?.let {
                addPathSegment("application")
                addPathSegment(it.toString())
            }
            addPathSegment("message")
            addQueryParameter("limit", limit.toString())
            if (since != null && since > 0L) {
                addQueryParameter("since", since.toString())
            }
        }?.build()

    private fun parsePage(body: String): GotifyMessagePage {
        val root = JSONObject(body)
        val messagesJson = root.optJSONArray("messages")
        val messages = mutableListOf<GotifyReplayPayload>()
        if (messagesJson != null) {
            for (index in 0 until messagesJson.length()) {
                val message = messagesJson.optJSONObject(index) ?: continue
                val id = extractIdFromJson(message) ?: continue
                messages.add(GotifyReplayPayload(id = id, json = message.toString()))
            }
        }

        val paging = root.optJSONObject("paging")
        val nextSince =
            if (paging != null && paging.optString("next").isNotBlank()) {
                paging.optLong("since").takeIf { it > 0L }
            } else {
                null
            }
        return GotifyMessagePage(messages = messages, nextSince = nextSince)
    }

    companion object {
        private const val MAX_PAGE_SIZE = 200
        private const val MAX_ALLOWED_PAGES = 50
        private const val MAX_ALLOWED_MESSAGES = 1000
        private const val MAX_PAGE_BYTES = 8 * 1024 * 1024

        private val sharedClient: OkHttpClient by lazy {
            info.loveyu.mfca.output.http.HttpOutput.newSharedClientBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}

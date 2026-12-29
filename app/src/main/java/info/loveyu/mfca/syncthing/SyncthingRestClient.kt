package info.loveyu.mfca.syncthing

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 轻量本地 Syncthing REST API 客户端（直连 `127.0.0.1:<guiPort>`，显式绕过系统代理）。
 * 同时提供路径段安全编码的通用 GET/POST/PUT/PATCH/DELETE 底层原语供管理模块复用。
 */
internal object SyncthingRestClient {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val FOLDER_SUMMARY_BUDGET_MS = 3_000L
    private const val MAX_PING_BODY_BYTES = 4 * 1024
    private const val MAX_JSON_BODY_BYTES = 4 * 1024 * 1024

    internal val client: OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

    // 通过 newBuilder() 共享连接池与调度线程池，避免维护两套独立 OkHttpClient 资源
    internal val pingClient: OkHttpClient =
        client.newBuilder()
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(1200, TimeUnit.MILLISECONDS)
            .writeTimeout(1200, TimeUnit.MILLISECONDS)
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .build()

    /** 构造路径段与查询参数均安全编码的本地 REST URL（支持含中文或空格的目录 ID）。 */
    internal fun buildUrl(
        guiPort: Int,
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
    ): HttpUrl =
        HttpUrl.Builder()
            .scheme("http")
            .host("127.0.0.1")
            .port(guiPort)
            .apply {
                segments.forEach { addPathSegment(it) }
                query.forEach { (k, v) -> addQueryParameter(k, v) }
            }
            .build()

    /** 检测本地 Syncthing REST API 是否可响应。 */
    fun isAlive(guiPort: Int, apiKey: String): Boolean {
        val req =
            Request.Builder()
                .url(buildUrl(guiPort, listOf("rest", "system", "ping")))
                .header("X-API-Key", apiKey)
                .get()
                .build()
        return runCatching {
            pingClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val text = readBoundedUtf8(resp.body.byteStream(), MAX_PING_BODY_BYTES) ?: return@use false
                text.contains("pong")
            }
        }.getOrDefault(false)
    }

    /** 读取系统状态中的 Device ID。 */
    fun fetchDeviceId(guiPort: Int, apiKey: String): String? {
        val obj = getJsonObject(guiPort, apiKey, listOf("rest", "system", "status")) ?: return null
        return obj.optString("myID").takeIf { it.isNotBlank() }
    }

    /** 查询连接摘要：返回 `(已连接远端设备数, 配置总远端设备数)`。 */
    fun fetchConnectionCounts(guiPort: Int, apiKey: String): Pair<Int, Int> {
        val obj = getJsonObject(guiPort, apiKey, listOf("rest", "system", "connections")) ?: return 0 to 0
        val conns = obj.optJSONObject("connections") ?: return 0 to 0
        var connected = 0
        var total = 0
        val keys = conns.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = conns.optJSONObject(id) ?: continue
            total++
            if (entry.optBoolean("connected", false)) {
                connected++
            }
        }
        return connected to total
    }

    /** 查询所有已配置目录及其当前状态摘要（带总时间预算上限，防止高负载扫描期串行阻塞过久）。 */
    fun fetchFolderSummaries(guiPort: Int, apiKey: String): List<SyncthingFolderSummary> {
        val foldersArr = getJsonArray(guiPort, apiKey, listOf("rest", "config", "folders")) ?: return emptyList()
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FOLDER_SUMMARY_BUDGET_MS)
        val result = mutableListOf<SyncthingFolderSummary>()
        for (i in 0 until foldersArr.length()) {
            val f = foldersArr.optJSONObject(i) ?: continue
            val id = f.optString("id").takeIf { it.isNotBlank() } ?: continue
            val label = f.optString("label").takeIf { it.isNotBlank() } ?: id
            val path = f.optString("path", "")
            val paused = f.optBoolean("paused", false)

            var state = if (paused) "paused" else "unknown"
            var needItems = 0L
            var globalFiles = 0L
            if (!paused && System.nanoTime() < deadlineNs) {
                val dbStatus =
                    getJsonObject(
                        guiPort,
                        apiKey,
                        listOf("rest", "db", "status"),
                        query = mapOf("folder" to id),
                        httpClient = pingClient,
                    )
                if (dbStatus != null) {
                    state = dbStatus.optString("state", "unknown")
                    needItems = dbStatus.optLong("needTotalItems", 0L)
                    globalFiles = dbStatus.optLong("globalFiles", 0L)
                }
            }
            result.add(
                SyncthingFolderSummary(
                    id = id,
                    label = label,
                    path = path,
                    paused = paused,
                    state = state,
                    needItems = needItems,
                    globalFiles = globalFiles,
                ),
            )
        }
        return result
    }

    /** 通过 REST API 请求暂停或恢复全部设备同步。 */
    fun setPausedAll(guiPort: Int, apiKey: String, paused: Boolean): Boolean {
        val segs = listOf("rest", "system", if (paused) "pause" else "resume")
        return request(guiPort, apiKey, "POST", segs, bodyJson = "").isSuccess
    }

    /** 通过 REST API 触发优雅停机。 */
    fun requestShutdown(guiPort: Int, apiKey: String): Boolean =
        request(guiPort, apiKey, "POST", listOf("rest", "system", "shutdown"), bodyJson = "").isSuccess

    // ── 通用内部 JSON HTTP 原语 ────────────────────────────────────────────────

    internal fun getJsonObject(
        guiPort: Int,
        apiKey: String,
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
        httpClient: OkHttpClient = client,
    ): JSONObject? {
        val text = request(guiPort, apiKey, "GET", segments, query, null, httpClient).getOrNull()?.trim() ?: return null
        return if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null
    }

    internal fun getJsonArray(
        guiPort: Int,
        apiKey: String,
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
        httpClient: OkHttpClient = client,
    ): JSONArray? {
        val text = request(guiPort, apiKey, "GET", segments, query, null, httpClient).getOrNull()?.trim() ?: return null
        return if (text.startsWith("[")) runCatching { JSONArray(text) }.getOrNull() else null
    }

    internal fun request(
        guiPort: Int,
        apiKey: String,
        method: String,
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
        bodyJson: String? = null,
        httpClient: OkHttpClient = client,
    ): Result<String> =
        runCatching {
            val url = buildUrl(guiPort, segments, query)
            val body =
                when {
                    bodyJson != null -> bodyJson.toRequestBody(JSON_MEDIA)
                    method == "POST" || method == "PUT" || method == "PATCH" -> "".toRequestBody(JSON_MEDIA)
                    else -> null
                }
            val req =
                Request.Builder()
                    .url(url)
                    .header("X-API-Key", apiKey)
                    .method(method, body)
                    .build()
            httpClient.newCall(req).execute().use { resp ->
                val text = readBoundedUtf8(resp.body.byteStream(), MAX_JSON_BODY_BYTES).orEmpty()
                if (!resp.isSuccessful) {
                    val detail = text.trim().take(240).ifEmpty { "HTTP ${resp.code}" }
                    throw IllegalStateException(detail)
                }
                text
            }
        }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

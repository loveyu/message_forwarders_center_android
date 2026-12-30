package info.loveyu.mfca.pipeline.enrich

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import info.loveyu.mfca.config.models.IconUploadConfig
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 通用通知图标上传 Enricher（`enrich: "iconUpload:<notificationInputName>"`）。
 *
 * 三级去重：本地内存 + SQLite MD5 缓存 → 远程 checkEndpoint → 远程 uploadEndpoint。
 * 成功后注入 `iconUrl` 并移除 `iconBase64`，避免大体积 Base64 经由 MQTT 传输。
 */
class IconUploadEnricher(private val context: Context?) : Enricher {

    override val type: String = "iconUpload"
    override val hasWriteSideEffect: Boolean = true

    private val client: OkHttpClient by lazy {
        info.loveyu.mfca.output.http.HttpOutput.newSharedClientBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val memoryCache = ConcurrentHashMap<String, String>()
    private val failureCooldownUntilMs = ConcurrentHashMap<String, Long>()
    // 协程条纹 Mutex：挂起排队避免并发上传失败阻塞全局 Dispatchers.IO 线程池
    private val stripedLocks = Array(64) { Mutex() }
    private val dbHelperLazy = lazy { context?.let { IconUploadCacheDbHelper.getInstance(it.applicationContext) } }
    private val dbHelper get() = dbHelperLazy.value

    private fun lockFor(key: String): Mutex =
        stripedLocks[(key.hashCode() and Int.MAX_VALUE) % stripedLocks.size]

    override suspend fun enrich(json: JSONObject, parameter: String): JSONObject? {
        if (json.optString("iconUrl", "").isNotBlank()) {
            return if (json.has("iconBase64")) {
                json.remove("iconBase64")
                json
            } else {
                null
            }
        }
        val iconMd5 = json.optString("iconMd5", "").trim()
        val iconBase64 = json.optString("iconBase64", "").trim()
        if (iconMd5.isEmpty() || iconBase64.isEmpty()) return null

        val uploadCfg = InputManager.getNotificationInputConfigByName(parameter)?.iconUpload
        if (uploadCfg == null || !uploadCfg.enabled || uploadCfg.baseUrl.isBlank()) {
            return null
        }

        val appName = json.optString("appName", json.optString("appname", "app"))
        val resolvedUrl = resolveOrUpload(uploadCfg, iconBase64, iconMd5, appName)
        if (!resolvedUrl.isNullOrBlank()) {
            json.put("iconUrl", resolvedUrl)
        }
        // 启用 iconUpload 时始终移除大体积 iconBase64，避免上传异常时通过公网 MQTT 发送大包
        json.remove("iconBase64")
        return json
    }

    private suspend fun resolveOrUpload(
        cfg: IconUploadConfig,
        iconBase64: String,
        iconMd5: String,
        appName: String,
    ): String? {
        // 缓存键纳入 baseUrl 与 tag，避免切换上传目标或资源标签时命中陈旧 URL
        val cacheKey = "${cfg.baseUrl.trimEnd('/')}|${cfg.tag}|$iconMd5"
        memoryCache[cacheKey]?.let { return it }
        if ((failureCooldownUntilMs[cacheKey] ?: 0L) > MonotonicClock.elapsedRealtimeMs()) {
            return null
        }

        return lockFor(cacheKey).withLock {
            memoryCache[cacheKey]?.let { return@withLock it }
            if ((failureCooldownUntilMs[cacheKey] ?: 0L) > MonotonicClock.elapsedRealtimeMs()) {
                return@withLock null
            }
            try {
                withContext(Dispatchers.IO) {
                    dbHelper?.get(cacheKey)?.let {
                        cacheMemoryOnly(cacheKey, it)
                        return@withContext it
                    }

                    val existing = checkRemote(client, cfg, iconMd5)
                    if (existing != null) {
                        failureCooldownUntilMs.remove(cacheKey)
                        cacheUrl(cacheKey, existing)
                        return@withContext existing
                    }

                    val bytes = Base64.decode(iconBase64, Base64.DEFAULT)
                    val uploaded = uploadRemote(client, cfg, bytes, "icon_$iconMd5.png", "$appName-通知图标")
                    if (uploaded != null) {
                        failureCooldownUntilMs.remove(cacheKey)
                        cacheUrl(cacheKey, uploaded)
                        return@withContext uploaded
                    }
                    recordFailureCooldown(cacheKey)
                    null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                recordFailureCooldown(cacheKey)
                LogManager.logWarn(
                    "ENRICH",
                    "iconUpload failed for md5=$iconMd5: ${info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message.orEmpty())}",
                )
                null
            }
        }
    }

    private fun recordFailureCooldown(cacheKey: String) {
        val now = MonotonicClock.elapsedRealtimeMs()
        if (failureCooldownUntilMs.size >= 512) {
            failureCooldownUntilMs.entries.removeIf { it.value <= now }
            if (failureCooldownUntilMs.size >= 512) {
                failureCooldownUntilMs.clear()
            }
        }
        failureCooldownUntilMs[cacheKey] = now + 30_000L
    }

    private fun cacheMemoryOnly(md5: String, url: String) {
        if (memoryCache.size >= 1000) {
            memoryCache.clear()
        }
        memoryCache[md5] = url
    }

    private fun cacheUrl(md5: String, url: String) {
        cacheMemoryOnly(md5, url)
        dbHelper?.put(md5, url)
    }

    fun clearCache() {
        memoryCache.clear()
        failureCooldownUntilMs.clear()
        dbHelper?.clear()
    }

    /** 共享 HttpOutput 连接池与缓存 DB 生命周期由全局管理，此处不再销毁共享线程池。 */
    fun shutdown() {
    }

    internal companion object {
        internal fun checkRemote(client: OkHttpClient, cfg: IconUploadConfig, md5: String): String? {
            val url = buildUrl(cfg.baseUrl, cfg.checkEndpoint)
            val bodyJson =
                JSONObject().apply {
                    put(
                        "resources",
                        JSONArray().put(
                            JSONObject().apply {
                                put("tag", cfg.tag)
                                put("md5", md5)
                            },
                        ),
                    )
                }
            val req =
                Request.Builder()
                    .url(url)
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .apply {
                        if (cfg.token.isNotBlank()) header(cfg.headerAuthToken, cfg.token)
                    }
                    .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val (bytes, truncated) =
                    resp.body?.byteStream()?.use { stream ->
                        info.loveyu.mfca.tools.NetProxyResolver.readCappedBytes(stream, 2 * 1024 * 1024)
                    } ?: return null
                if (truncated) return null
                val obj = JSONObject(bytes.toString(Charsets.UTF_8))
                if (!obj.optBoolean("success", false)) return null
                val resources = obj.optJSONObject("data")?.optJSONArray("resources") ?: return null
                if (resources.length() == 0) return null
                val first = resources.optJSONObject(0) ?: return null
                if (first.optString("status") == "exists") {
                    return first.optString("url", "").takeIf { it.isNotBlank() }
                }
                return null
            }
        }

        internal fun uploadRemote(
            client: OkHttpClient,
            cfg: IconUploadConfig,
            bytes: ByteArray,
            fileName: String,
            description: String,
        ): String? {
            val url = buildUrl(cfg.baseUrl, cfg.uploadEndpoint)
            val mime = detectMimeType(bytes)
            val desc = URLEncoder.encode(description, "UTF-8")
            val req =
                Request.Builder()
                    .url(url)
                    .post(bytes.toRequestBody(mime.toMediaType()))
                    .header("x-upload-tag", cfg.tag)
                    .header("x-upload-filename", fileName)
                    .header("x-upload-filesize", bytes.size.toString())
                    .header("x-upload-source", cfg.source)
                    .header("x-upload-description", desc)
                    .header("x-upload-mime", mime)
                    .apply {
                        if (cfg.token.isNotBlank()) header(cfg.headerAuthToken, cfg.token)
                    }
                    .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val (bytes, truncated) =
                    resp.body?.byteStream()?.use { stream ->
                        info.loveyu.mfca.tools.NetProxyResolver.readCappedBytes(stream, 2 * 1024 * 1024)
                    } ?: return null
                if (truncated) return null
                val obj = JSONObject(bytes.toString(Charsets.UTF_8))
                if (obj.optInt("code", -1) != 0) return null
                return obj.optJSONObject("data")
                    ?.optJSONObject("result")
                    ?.optJSONObject("resource")
                    ?.optString("url", "")
                    ?.takeIf { it.isNotBlank() }
            }
        }

        internal fun detectMimeType(data: ByteArray): String {
            if (data.size < 12) return "image/png"
            return when {
                data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte() -> "image/jpeg"
                data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() && data[2] == 'N'.code.toByte() -> "image/png"
                data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() -> "image/gif"
                data[0] == 'R'.code.toByte() && data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() -> "image/webp"
                else -> "image/png"
            }
        }

        private fun buildUrl(base: String, endpoint: String): String =
            "${base.trimEnd('/')}/${endpoint.trimStart('/')}"

        /** 关闭共享上传缓存 SQLite 连接（供全量备份恢复前释放 WAL 文件句柄）。 */
        fun closeCacheDb() {
            IconUploadCacheDbHelper.closeInstance()
        }
    }
}

private class IconUploadCacheDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, 1) {

    companion object {
        const val DATABASE_NAME = "icon_upload_url_cache.db"

        @Volatile
        private var instance: IconUploadCacheDbHelper? = null

        fun getInstance(context: Context): IconUploadCacheDbHelper =
            instance ?: synchronized(this) {
                instance ?: IconUploadCacheDbHelper(context.applicationContext).also { instance = it }
            }

        fun closeInstance() {
            synchronized(this) {
                runCatching { instance?.close() }
                instance = null
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS icon_url_cache (
                md5 TEXT PRIMARY KEY,
                url TEXT NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_icon_url_cache_updated ON icon_url_cache(updatedAt DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS icon_url_cache")
        onCreate(db)
    }

    fun get(md5: String): String? {
        readableDatabase
            .query("icon_url_cache", arrayOf("url"), "md5 = ?", arrayOf(md5), null, null, null)
            .use { c -> return if (c.moveToFirst()) c.getString(0) else null }
    }

    private val writeCounter = AtomicInteger(0)

    fun put(md5: String, url: String) {
        val cv =
            ContentValues().apply {
                put("md5", md5)
                put("url", url)
                put("updatedAt", System.currentTimeMillis())
            }
        val db = writableDatabase
        db.insertWithOnConflict("icon_url_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        // 每 50 次写入裁剪一次，避免每次写入都做全表子查询删除
        if (writeCounter.incrementAndGet() % 50 == 0) {
            db.delete(
                "icon_url_cache",
                "md5 NOT IN (SELECT md5 FROM icon_url_cache ORDER BY updatedAt DESC LIMIT 5000)",
                null,
            )
        }
    }

    fun clear() {
        writableDatabase.delete("icon_url_cache", null, null)
    }
}

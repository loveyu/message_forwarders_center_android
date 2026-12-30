package info.loveyu.mfca.util.cache

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.StoragePathResolver
import info.loveyu.mfca.util.http.HttpDownloader
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 图标缓存管理器
 * 负责下载、缓存和清理图标
 */
class IconCacheManager private constructor(private val context: Context) {

    private val dbHelper = IconCacheDbHelper(context.applicationContext)
    private val cacheDir: File by lazy {
        File(context.cacheDir, "icons").apply { mkdirs() }
    }
    private val downloadLocks = Array(16) { ReentrantLock() }

    // 4MB 内存 Bitmap 缓存，避免突发通知并发重复从磁盘解码同一图标
    private val memoryCache =
        object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
        }

    private fun lockFor(key: String): ReentrantLock =
        downloadLocks[(key.hashCode() and Int.MAX_VALUE) % downloadLocks.size]

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 10000
        private const val MAX_ICON_SIZE = 100 * 1024 // 100KB
        private const val MAX_ICON_PX = 256

        @Volatile
        private var instance: IconCacheManager? = null

        fun getInstance(context: Context): IconCacheManager {
            return instance ?: synchronized(this) {
                instance ?: IconCacheManager(context.applicationContext).also { instance = it }
            }
        }
    }

    /** 关闭底层 SQLite 连接（供全量备份恢复前释放 WAL 文件句柄）。 */
    fun closeDb() {
        runCatching { dbHelper.close() }
    }

    /**
     * 获取图标位图，如果缓存存在且有效则直接返回，否则下载并缓存
     * @param iconUrl 图标 URL，可以是网络 URL 或本地路径
     * @param fixedIconId 固定图标 ID（如配置中指定的图标资源）
     * @return 图标位图或 null
     */
    suspend fun getIcon(iconUrl: String?, fixedIconId: String?): Bitmap? = withContext(Dispatchers.IO) {
        // 如果配置了固定图标，优先使用固定图标
        if (fixedIconId != null) {
            val fixedKey = "fixed:$fixedIconId"
            memoryCache.get(fixedKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }
            getFixedIcon(fixedIconId)?.let {
                memoryCache.put(fixedKey, it)
                return@withContext it
            }
        }

        // 如果没有图标 URL，返回 null
        if (iconUrl.isNullOrBlank()) {
            return@withContext null
        }

        memoryCache.get(iconUrl)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        // 检查是否是 URL
        if (!iconUrl.startsWith("http://") && !iconUrl.startsWith("https://")) {
            // 假设是本地路径，尝试加载
            return@withContext loadLocalIcon(iconUrl)?.also { memoryCache.put(iconUrl, it) }
        }

        // 检查缓存
        dbHelper.getCache(iconUrl)?.let { cachedPath ->
            val file = File(cachedPath)
            if (file.exists()) {
                return@withContext loadBitmapFromFile(file)?.also { memoryCache.put(iconUrl, it) }
            }
        }

        // 下载图标
        downloadAndCacheIcon(iconUrl)?.also { memoryCache.put(iconUrl, it) }
    }

    /**
     * 获取固定图标（通过图标 ID）
     */
    private fun getFixedIcon(iconId: String): Bitmap? {
        return try {
            val resourceId = when (iconId.lowercase()) {
                "clipboard" -> android.R.drawable.ic_menu_edit
                "share" -> android.R.drawable.ic_menu_share
                "send" -> android.R.drawable.ic_menu_send
                "info" -> android.R.drawable.ic_menu_info_details
                "warning" -> android.R.drawable.ic_dialog_alert
                "error" -> android.R.drawable.ic_delete
                "star" -> android.R.drawable.btn_star_big_on
                "email" -> android.R.drawable.ic_dialog_email
                "call" -> android.R.drawable.ic_menu_call
                else -> null
            }
            resourceId?.let { ContextCompat.getDrawable(context, it)?.toBitmap() }
        } catch (e: Exception) {
            LogManager.logWarn("ICON_CACHE", "Failed to load fixed icon $iconId: ${e.message}")
            null
        }
    }

    private fun android.graphics.drawable.Drawable.toBitmap(): Bitmap {
        val width = if (intrinsicWidth > 0) intrinsicWidth else 48
        val height = if (intrinsicHeight > 0) intrinsicHeight else 48
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        setBounds(0, 0, canvas.width, canvas.height)
        draw(canvas)
        return bitmap
    }

    /**
     * 从本地路径加载图标（仅允许受控沙箱协议 `data://` / `cache://`，禁止任意本地原始路径探测）。
     */
    private fun loadLocalIcon(path: String): Bitmap? {
        if (!path.startsWith("data://") && !path.startsWith("cache://")) {
            LogManager.logWarn("ICON_CACHE", "Rejected unsupported local icon path protocol")
            return null
        }
        return try {
            val file = StoragePathResolver.resolveFile(context, path, allowRawPath = false)
            if (file.exists()) {
                loadBitmapFromFile(file)
            } else {
                null
            }
        } catch (e: Exception) {
            LogManager.logWarn("ICON_CACHE", "Failed to load local icon: ${e.message}")
            null
        }
    }

    /**
     * 从文件安全加载位图（两阶段边界探测 + 动态降采样，防御小体积超大分辨率 PNG 炸弹 OOM）。
     */
    private fun loadBitmapFromFile(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null
            var sampleSize = 1
            val maxSide = maxOf(width, height)
            while (maxSide / sampleSize > MAX_ICON_PX) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (t: Throwable) {
            LogManager.logWarn("ICON_CACHE", "Failed to decode bitmap from ${file.absolutePath}: ${t.message}")
            null
        }
    }

    /**
     * 下载并缓存图标
     */
    private suspend fun downloadAndCacheIcon(url: String): Bitmap? = withContext(Dispatchers.IO) {
        val lock = lockFor(url)
        lock.lock()
        try {
            // 锁内双重检查，避免并发重复下载同一图标
            dbHelper.getCache(url)?.let { cachedPath ->
                val cachedFile = File(cachedPath)
                if (cachedFile.exists()) {
                    return@withContext loadBitmapFromFile(cachedFile)
                }
            }

            val bytes = HttpDownloader.downloadBytes(
                url,
                HttpDownloader.Config(
                    connectTimeoutMs = CONNECT_TIMEOUT_MS.toLong(),
                    readTimeoutMs = READ_TIMEOUT_MS.toLong(),
                    writeTimeoutMs = READ_TIMEOUT_MS.toLong(),
                    callTimeoutMs = (CONNECT_TIMEOUT_MS + READ_TIMEOUT_MS).toLong(),
                    tag = "ICON_CACHE",
                ),
                maxSize = MAX_ICON_SIZE.toLong(),
            )

            // 使用 SHA-256 避免 hashCode 碰撞，临时文件原子写防并发读到半成品
            val fileName = "${sha256Hex(url)}.icon"
            val cacheFile = File(cacheDir, fileName)
            val tmpFile = File(cacheDir, ".$fileName.${System.nanoTime()}.tmp")
            try {
                tmpFile.writeBytes(bytes)
                if (!tmpFile.renameTo(cacheFile)) {
                    tmpFile.copyTo(cacheFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }

            dbHelper.putCache(url, cacheFile.absolutePath)
            loadBitmapFromFile(cacheFile)
        } catch (e: Exception) {
            LogManager.logWarn("ICON_CACHE", "Failed to download icon ${SensitiveRedactor.redactUrl(url)}: ${e.message}")
            null
        } finally {
            lock.unlock()
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 清理过期缓存（同步清理磁盘文件与孤儿图标文件）
     */
    fun cleanupExpired() {
        val expiredPaths = dbHelper.deleteExpiredAndReturnPaths()
        var removedFiles = 0
        for (path in expiredPaths) {
            if (runCatching { File(path).delete() }.getOrDefault(false)) {
                removedFiles++
            }
        }
        // 清理未在 DB 中引用的过期孤儿文件
        val activePaths = dbHelper.getAllActivePaths()
        val cutoff = System.currentTimeMillis() - IconCacheDbHelper.CACHE_VALIDITY_MS
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.absolutePath !in activePaths && file.lastModified() < cutoff) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removedFiles++
                }
            }
        }
        if (expiredPaths.isNotEmpty() || removedFiles > 0) {
            LogManager.logDebug("ICON_CACHE", "Cleaned up ${expiredPaths.size} expired DB entries and $removedFiles icon files")
        }
    }

    /**
     * 清理所有缓存
     */
    fun clearAll() {
        memoryCache.evictAll()
        // 删除缓存目录中的文件
        cacheDir.listFiles()?.forEach { it.delete() }
        // 清理数据库记录
        val db = dbHelper.writableDatabase
        db.delete(IconCacheDbHelper.TABLE_ICON_CACHE, null, null)
        LogManager.logInfo("ICON_CACHE", "Cleared all icon cache")
    }

    /**
     * 获取缓存统计
     */
    fun getCacheStats(): Pair<Int, Long> {
        val count = dbHelper.getCacheCount()
        val size = cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
        return count to size
    }
}

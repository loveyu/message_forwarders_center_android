package info.loveyu.mfca.m2m.geo

import android.content.Context
import info.loveyu.mfca.config.models.GeoConfig
import info.loveyu.mfca.m2m.core.M2mStateStore
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class GeoFileType(
    val key: String,
    val fileName: String,
    val label: String,
) {
    GEOIP("geoip", "geoip.dat", "GeoIP"),
    GEOSITE("geosite", "geosite.dat", "GeoSite"),
    COUNTRY("country", "country.mmdb", "Country"),
    ASN("asn", "ASN.mmdb", "ASN");

    companion object {
        fun fromKey(key: String): GeoFileType? = entries.firstOrNull { it.key == key }

        val all: List<GeoFileType> = entries.toList()
    }
}

data class GeoCacheState(
    val type: GeoFileType,
    val isCached: Boolean,
    val fileSize: Long = 0,
    val lastModified: Long = 0,
)

object GeoFileManager {

    private const val TAG = "GeoFile"
    private const val GEO_DIR = "vpn/geo"

    fun getGeoDir(context: Context): File {
        val dir = File(context.filesDir, GEO_DIR)
        dir.mkdirs()
        return dir
    }

    fun getGeoFile(context: Context, type: GeoFileType): File {
        return File(getGeoDir(context), type.fileName)
    }

    fun getCacheState(context: Context, type: GeoFileType): GeoCacheState {
        val file = getGeoFile(context, type)
        return if (file.exists()) {
            GeoCacheState(type, true, file.length(), file.lastModified())
        } else {
            GeoCacheState(type, false)
        }
    }

    fun getAllCacheStates(context: Context): List<GeoCacheState> {
        return GeoFileType.all.map { getCacheState(context, it) }
    }

    fun deleteCache(context: Context, type: GeoFileType): Boolean {
        val file = getGeoFile(context, type)
        val hashFile = File(file.parentFile, "${file.name}.hash")
        if (hashFile.exists()) runCatching { hashFile.delete() }
        return if (file.exists()) file.delete() else true
    }

    fun deleteAllCache(context: Context): Map<GeoFileType, Boolean> {
        return GeoFileType.all.associateWith { deleteCache(context, it) }
    }

    private val typeLocks = ConcurrentHashMap<GeoFileType, Mutex>()

    suspend fun downloadFile(
        context: Context,
        type: GeoFileType,
        url: String,
        downloadProxy: String? = null,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Result<GeoCacheState> = withContext(Dispatchers.IO) {
        val typeMutex = typeLocks.computeIfAbsent(type) { Mutex() }
        typeMutex.withLock {
            val destFile = getGeoFile(context, type)
            val tmpFile = File(destFile.parentFile, "${type.fileName}.${System.nanoTime()}.tmp")
            destFile.parentFile?.mkdirs()
            val downloadTag = "${TAG}_${type.key}"
            val cancelHandle =
                currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        HttpDownloader.cancel(downloadTag)
                    }
                }

            try {
                if (url.isBlank()) throw IOException("URL is empty")

                when {
                    url.startsWith("http://") || url.startsWith("https://") -> {
                        val config = HttpDownloader.Config(
                            tag = downloadTag,
                            proxyAddress = downloadProxy,
                            connectTimeoutMs = 30_000L,
                            readTimeoutMs = 120_000L,
                            sslRetryCount = 2,
                            progressIntervalMs = 1000L,
                        )
                        val callback = onProgress?.let { callback ->
                            HttpDownloader.ProgressCallback { downloaded, total ->
                                callback(downloaded, total)
                            }
                        }
                        // Download to unique temp file first, then atomically rename
                        HttpDownloader.downloadToFileSuspend(url, tmpFile, config, callback)
                        if (!tmpFile.renameTo(destFile)) {
                            tmpFile.copyTo(destFile, overwrite = true)
                            tmpFile.delete()
                        }
                        LogManager.logInfo(TAG, "Downloaded ${type.fileName} (${destFile.length()} bytes)")
                    }

                    url.startsWith("data://") -> {
                        val relativePath = url.removePrefix("data://")
                        val srcFile = info.loveyu.mfca.util.StoragePathResolver.resolveChildSafely(context.filesDir, relativePath)
                        if (!srcFile.exists()) throw IOException("Source file not found: $url")
                        copyAtomically(srcFile, destFile, tmpFile)
                        LogManager.logInfo(TAG, "Copied from data://: $relativePath")
                    }

                    url.startsWith("cache://") -> {
                        val relativePath = url.removePrefix("cache://")
                        val srcFile = info.loveyu.mfca.util.StoragePathResolver.resolveChildSafely(context.cacheDir, relativePath)
                        if (!srcFile.exists()) throw IOException("Source file not found: $url")
                        copyAtomically(srcFile, destFile, tmpFile)
                        LogManager.logInfo(TAG, "Copied from cache://: $relativePath")
                    }

                    url.startsWith("sdcard://") -> {
                        val relativePath = url.removePrefix("sdcard://")
                        val extBase = context.getExternalFilesDir(null)
                            ?: throw IOException("External files directory unavailable")
                        val srcFile = info.loveyu.mfca.util.StoragePathResolver.resolveChildSafely(extBase, relativePath)
                        if (!srcFile.exists()) throw IOException("Source file not found: $url")
                        copyAtomically(srcFile, destFile, tmpFile)
                        LogManager.logInfo(TAG, "Copied from sdcard://: $relativePath")
                    }

                    url.startsWith("file://") -> {
                        val absolutePath = url.removePrefix("file://")
                        val srcFile = File(absolutePath)
                        if (!srcFile.exists()) throw IOException("Source file not found: $url")
                        copyAtomically(srcFile, destFile, tmpFile)
                        LogManager.logInfo(TAG, "Copied from file://: $absolutePath")
                    }

                    else -> throw IOException("Unsupported protocol in URL: $url")
                }

                onProgress?.invoke(destFile.length(), destFile.length())
                // Compute and cache MD5 hash for fast startup comparison
                computeAndSaveHash(destFile)
                Result.success(getCacheState(context, type))
            } catch (ce: CancellationException) {
                runCatching { tmpFile.delete() }
                throw ce
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                Result.failure(t)
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    /**
     * 将缓存目录中的已知 Geo 数据文件同步至 mihomo 工作目录，并仅清理已删除的已知 Geo 残留，
     * 严禁删除 `cache.db` 等 mihomo 运行态持久化文件。
     */
    internal fun syncGeoFilesToWorkDir(context: Context, workDir: File) {
        val geoDir = File(context.filesDir, GEO_DIR)
        val knownGeoNames = GeoFileType.all.map { it.fileName }.toSet()
        val processed = mutableSetOf<String>()
        if (geoDir.isDirectory) {
            val cachedFiles = geoDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".hash") }.orEmpty()
            for (source in cachedFiles) {
                val target = File(workDir, source.name)
                var sourceHash = readSavedHash(source)
                if (sourceHash == null) {
                    sourceHash = computeMd5(source)
                    runCatching { File(geoDir, "${source.name}.hash").writeText(sourceHash) }
                }
                val storedHash = readSavedHash(target)
                if (sourceHash == storedHash && target.exists() && target.length() == source.length()) {
                    LogManager.logDebug("VPN", "Skipping ${source.name}, hash unchanged")
                } else {
                    runCatching {
                        val tmp = File(workDir, ".${target.name}.${System.nanoTime()}.tmp")
                        copyAtomically(source, target, tmp)
                        val sourceHashFile = File(geoDir, "${source.name}.hash")
                        if (sourceHashFile.exists()) {
                            val hashTmp = File(workDir, ".${source.name}.hash.${System.nanoTime()}.tmp")
                            copyAtomically(sourceHashFile, File(workDir, "${source.name}.hash"), hashTmp)
                        }
                        LogManager.logDebug("VPN", "Copied geo file ${source.name} to working directory")
                    }
                }
                processed.add(source.name)
            }
        }
        // 仅按 GeoFileType 白名单清理已移除的旧 geo 文件，保留 cache.db 等非 geo 运行态文件
        workDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name in knownGeoNames && file.name !in processed) {
                runCatching {
                    file.delete()
                    File(workDir, "${file.name}.hash").delete()
                }
            }
        }
    }

    fun getGeoCacheDir(context: Context): String {
        return getGeoDir(context).absolutePath
    }

    fun getEffectiveUrl(
        type: GeoFileType,
        configUrl: String,
        stateStore: M2mStateStore,
    ): String {
        val override = stateStore.getGeoUrlOverride(type.key)
        if (!override.isNullOrBlank()) return override
        return configUrl
    }

    fun resolveUrl(type: GeoFileType, config: GeoConfig): String {
        return when (type) {
            GeoFileType.GEOIP -> config.geoip
            GeoFileType.GEOSITE -> config.geosite
            GeoFileType.COUNTRY -> config.country
            GeoFileType.ASN -> config.asn
        }
    }

    fun readSavedHash(file: File): String? {
        val hashFile = File(file.parentFile, "${file.name}.hash")
        return if (hashFile.exists()) hashFile.readText().trim() else null
    }

    private fun copyAtomically(srcFile: File, destFile: File, tmpFile: File) {
        try {
            srcFile.copyTo(tmpFile, overwrite = true)
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
    }

    private fun computeMd5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeAndSaveHash(file: File) {
        runCatching {
            val hashFile = File(file.parentFile, "${file.name}.hash")
            hashFile.writeText(computeMd5(file))
        }
    }
}

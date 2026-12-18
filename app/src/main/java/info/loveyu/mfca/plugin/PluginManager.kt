package info.loveyu.mfca.plugin

import android.content.Context
import android.os.Build
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.StoragePathResolver
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Manages plugin .so file installation into the app's private files directory.
 *
 * Plugins are stored at:
 *   <filesDir>/plugins/<pluginName>/<abi>/lib<pluginName>_plugin.so
 *
 * A plugin can be installed from:
 *   - A local [File] (e.g. user-provided via file picker)
 *   - A remote URL (downloaded over HTTPS)
 *   - An [InputStream] (e.g. from an asset or content URI)
 *
 * The installed path is always the canonical path returned by [getInstalledPath].
 */
object PluginManager {
    private const val TAG = "PluginManager"
    private const val MAX_PLUGIN_CONFIG_BYTES = 2L * 1024L * 1024L

    private val downloadLocks = ConcurrentHashMap<String, ReentrantLock>()

    /**
     * The preferred ABI for this device, chosen from [Build.SUPPORTED_ABIS].
     * Matches the subdirectory names used in the jniLibs zip.
     */
    val deviceAbi: String
        get() = Build.SUPPORTED_ABIS.firstOrNull { abi ->
            abi in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        } ?: "arm64-v8a"

    /**
     * Returns the canonical path where the plugin .so should be installed.
     * The file may not exist yet; call one of the install functions first.
     */
    fun getInstalledPath(context: Context, pluginName: String): File {
        return pluginDir(context, pluginName).resolve("lib${pluginName}_plugin.so")
    }

    /**
     * Install a plugin .so from a local [File].
     *
     * @param context     Android context.
     * @param pluginName  Plugin identifier (e.g. "udp2raw").
     * @param source      Source .so file.
     * @param sourceUrl   Optional URL to record as the source (used for cache invalidation).
     * @return The installed [File] path.
     */
    fun installFromFile(
        context: Context,
        pluginName: String,
        source: File,
        sourceUrl: String? = null,
    ): File {
        val dest = getInstalledPath(context, pluginName)
        dest.parentFile?.mkdirs()
        // 写同目录临时文件后 rename 原子替换，避免原地覆写已 dlopen 映射的 .so 触发 SIGBUS/SIGSEGV
        val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
        try {
            source.copyTo(staged, overwrite = true)
            if (!staged.renameTo(dest)) {
                staged.copyTo(dest, overwrite = true)
                staged.delete()
            }
        } catch (e: Exception) {
            runCatching { staged.delete() }
            throw e
        }
        sourceUrl?.let { sourceMarkerFile(context, pluginName).writeText(it) }
        LogManager.logInfo(TAG, "Installed plugin '$pluginName' from ${source.absolutePath}")
        return dest
    }

    /**
     * Install a plugin .so from an [InputStream].
     *
     * @param context     Android context.
     * @param pluginName  Plugin identifier.
     * @param stream      Source stream (closed after reading).
     * @return The installed [File] path.
     */
    fun installFromStream(context: Context, pluginName: String, stream: InputStream): File {
        val dest = getInstalledPath(context, pluginName)
        dest.parentFile?.mkdirs()
        val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
        try {
            stream.use { input ->
                staged.outputStream().buffered().use { out -> input.copyTo(out) }
            }
            if (!staged.renameTo(dest)) {
                staged.copyTo(dest, overwrite = true)
                staged.delete()
            }
        } catch (e: Exception) {
            runCatching { staged.delete() }
            throw e
        }
        LogManager.logInfo(TAG, "Installed plugin '$pluginName' from stream")
        return dest
    }

    /**
     * Download and install a plugin .so from a remote URL.
     *
     * Thread-safe: concurrent calls for the same [pluginName] will block and
     * return the same result without redundant downloads.
     *
     * Supports .gz / .gzip compressed files (auto-detected from URL extension).
     * Logs download progress every ~20 seconds.
     *
     * This is a **blocking** call; run it from a background coroutine/thread.
     *
     * @param context     Android context.
     * @param pluginName  Plugin identifier.
     * @param url         Direct download URL of the .so file (or .so.gz).
     * @return The installed [File] path.
     */
    fun installFromUrl(context: Context, pluginName: String, url: String, proxyAddress: String? = null): File {
        val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
        lock.lock()
        try {
            // Double-check: another thread may have completed the download
            if (isInstalledFrom(context, pluginName, url)) {
                LogManager.logInfo(TAG, "Plugin '$pluginName' already installed by another thread")
                return getInstalledPath(context, pluginName)
            }

            LogManager.logInfo(TAG, "Downloading plugin '$pluginName' from $url")
            val proxy = proxyAddress?.trim()?.takeIf { it.isNotBlank() }?.let {
                HttpDownloader.parseProxy(it)
            }
            val tempFile = File(context.cacheDir, "plugin_download_${pluginName}_${System.currentTimeMillis()}")
            try {
                HttpDownloader.downloadToFile(
                    url,
                    tempFile,
                    HttpDownloader.Config(
                        connectTimeoutMs = 30_000L,
                        readTimeoutMs = 30_000L,
                        proxy = proxy,
                        tag = "plugin_$pluginName",
                    ),
                    progressCallback = HttpDownloader.ProgressCallback { downloaded, total ->
                        logProgress(pluginName, downloaded, total)
                    },
                )

                val isGz = detectFormat(url) == "gz"
                val dest = getInstalledPath(context, pluginName)
                dest.parentFile?.mkdirs()
                val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
                try {
                    if (isGz) {
                        GZIPInputStream(tempFile.inputStream().buffered()).use { gis ->
                            staged.outputStream().buffered().use { out -> gis.copyTo(out) }
                        }
                    } else {
                        tempFile.copyTo(staged, overwrite = true)
                    }
                    if (!staged.renameTo(dest)) {
                        staged.copyTo(dest, overwrite = true)
                        staged.delete()
                    }
                } catch (e: Exception) {
                    runCatching { staged.delete() }
                    throw e
                }

                val sizeKB = dest.length() / 1024
                LogManager.logInfo(TAG, "Installed plugin '$pluginName' from $url (${sizeKB}KB)")
            } finally {
                tempFile.delete()
            }

            sourceMarkerFile(context, pluginName).writeText(url)
            return getInstalledPath(context, pluginName)
        } finally {
            lock.unlock()
        }
    }

    fun cancelInstall(pluginName: String) {
        HttpDownloader.cancel("plugin_$pluginName")
    }

    private fun logProgress(pluginName: String, downloaded: Long, totalSize: Long) {
        val sizeKB = downloaded / 1024
        if (totalSize > 0) {
            val pct = downloaded * 100 / totalSize
            LogManager.logInfo(TAG, "Downloading '$pluginName': ${sizeKB}KB ($pct%)")
        } else {
            LogManager.logInfo(TAG, "Downloading '$pluginName': ${sizeKB}KB")
        }
    }

    /**
     * Returns true if the plugin .so is already installed and non-empty.
     */
    fun isInstalled(context: Context, pluginName: String): Boolean {
        val f = getInstalledPath(context, pluginName)
        return f.exists() && f.length() > 0
    }

    /**
     * Returns true if the plugin is installed **and** the stored source URL
     * matches [url]. Returns false when the URL differs or has never been recorded.
     */
    fun isInstalledFrom(context: Context, pluginName: String, url: String): Boolean {
        if (!isInstalled(context, pluginName)) return false
        val marker = sourceMarkerFile(context, pluginName)
        return marker.exists() && marker.readText().trim() == url.trim()
    }

    private fun sourceMarkerFile(context: Context, pluginName: String): File {
        return pluginDir(context, pluginName).resolve(".source_url")
    }

    /**
     * Delete the installed plugin .so (e.g. to force a fresh download).
     */
    fun uninstall(context: Context, pluginName: String) {
        getInstalledPath(context, pluginName).delete()
        sourceMarkerFile(context, pluginName).delete()
        LogManager.logInfo(TAG, "Uninstalled plugin '$pluginName'")
    }

    // ── 插件配置文件缓存与拉取 ──────────────────────────────────────────────

    /**
     * 返回插件配置文件的本地缓存路径：`<filesDir>/plugins/<pluginName>/config.json`。
     */
    fun getConfigPath(context: Context, pluginName: String): File {
        return pluginRootDir(context, pluginName).resolve("config.json")
    }

    /**
     * 判断本地是否已有匹配 [configUrl] 的非空配置缓存。
     */
    fun isConfigCachedFor(context: Context, pluginName: String, configUrl: String): Boolean {
        val f = getConfigPath(context, pluginName)
        if (!f.exists() || f.length() == 0L) return false
        val marker = configSourceMarkerFile(context, pluginName)
        return marker.exists() && marker.readText().trim() == configUrl.trim()
    }

    /**
     * 读取已缓存的插件配置 JSON 文本，不存在或为空时返回 null。
     */
    fun readCachedConfig(context: Context, pluginName: String): String? {
        val f = getConfigPath(context, pluginName)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * 从远程 URL 或本地协议路径拉取插件 JSON 配置，校验合法性后原子写入私有缓存目录。
     * 失败时保留旧缓存不覆盖。
     */
    fun refreshPluginConfig(
        context: Context,
        pluginName: String,
        configUrl: String,
        headers: Map<String, String> = emptyMap(),
        proxyAddress: String? = null,
    ): Result<String> =
        runCatching {
            val trimmedUrl = configUrl.trim()
            require(trimmedUrl.isNotEmpty()) { "configUrl 为空" }

            val isLocal =
                trimmedUrl.startsWith("data://") || trimmedUrl.startsWith("sdcard://") ||
                    trimmedUrl.startsWith("cache://") || trimmedUrl.startsWith("file://")
            val redactedUrl = SensitiveRedactor.redactUrl(trimmedUrl)

            val rawText =
                if (isLocal) {
                    val file = StoragePathResolver.resolveFile(context, trimmedUrl, allowRawPath = true)
                    require(file.exists() && file.isFile) { "本地配置文件不存在: $redactedUrl" }
                    require(file.length() <= MAX_PLUGIN_CONFIG_BYTES) { "本地配置文件超过 2MB 上限" }
                    file.readText(Charsets.UTF_8)
                } else {
                    require(trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://")) {
                        "不支持的 configUrl 协议: $redactedUrl"
                    }
                    val proxy = proxyAddress?.trim()?.takeIf { it.isNotBlank() }?.let {
                        HttpDownloader.parseProxy(it)
                    }
                    val insecure = Preferences(context).insecureConfigDownload
                    HttpDownloader.downloadString(
                        trimmedUrl,
                        HttpDownloader.Config(
                            connectTimeoutMs = 15_000L,
                            readTimeoutMs = 30_000L,
                            callTimeoutMs = 60_000L,
                            proxy = proxy,
                            sslRetryCount = 2,
                            tag = "plugin_config_$pluginName",
                            userAgent = "FlowGate-Android",
                            insecure = insecure,
                            maxSizeBytes = MAX_PLUGIN_CONFIG_BYTES,
                            headers = headers,
                        ),
                    )
                }

            val normalizedJson = normalizeConfigToJson(rawText)

            val dest = getConfigPath(context, pluginName)
            dest.parentFile?.mkdirs()
            val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
            try {
                staged.writeText(normalizedJson, Charsets.UTF_8)
                if (!staged.renameTo(dest)) {
                    staged.copyTo(dest, overwrite = true)
                    staged.delete()
                }
            } catch (e: Exception) {
                runCatching { staged.delete() }
                throw e
            }
            configSourceMarkerFile(context, pluginName).writeText(trimmedUrl, Charsets.UTF_8)
            LogManager.logInfo(TAG, "Refreshed plugin config '$pluginName' from $redactedUrl (${normalizedJson.length} chars)")
            normalizedJson
        }

    /**
     * 将远程或本地插件配置内容规范化为合法 JSON 文本（支持直接 JSON 或 YAML 对象/数组）。
     */
    internal fun normalizeConfigToJson(rawText: String): String {
        val trimmed = rawText.trim()
        require(trimmed.isNotEmpty()) { "插件配置内容为空" }

        // 优先直接按 JSON 解析，避免不必要重排
        val directJson = runCatching { JSONTokener(trimmed).nextValue() }.getOrNull()
        if (directJson is JSONObject || directJson is JSONArray) {
            return trimmed
        }

        // 回退按 YAML 解析并转换为标准 JSON（兼容配置中心 YAML 子项）
        val yamlObj =
            try {
                Load(LoadSettings.builder().build()).loadFromString(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("插件配置不是合法的 JSON 或 YAML: ${e.message}", e)
            }
        val converted = toJsonValue(yamlObj)
        return when (converted) {
            is JSONObject -> converted.toString()
            is JSONArray -> converted.toString()
            else -> throw IllegalArgumentException("插件配置必须是 JSON/YAML 对象或数组")
        }
    }

    private fun toJsonValue(value: Any?): Any? {
        return when (value) {
            null -> JSONObject.NULL
            is Map<*, *> ->
                JSONObject().apply {
                    value.forEach { (k, v) ->
                        if (k != null) put(k.toString(), toJsonValue(v))
                    }
                }
            is Iterable<*> ->
                JSONArray().apply {
                    value.forEach { put(toJsonValue(it)) }
                }
            is Boolean, is Number, is String -> value
            else -> value.toString()
        }
    }

    /**
     * Download and install a plugin from a URL or local protocol path.
     *
     * Supports:
     * - Remote URLs (http://, https://)
     * - Local protocol paths (data://, sdcard://, cache://, file://)
     * - Archive formats: .zip, .gz, .gzip (extracts first .so file)
     * - Raw .so files
     * - Optional HTTP/SOCKS proxy for remote downloads
     *
     * This is a **suspend** function that respects coroutine cancellation.
     */
    suspend fun installPlugin(
        context: Context,
        pluginName: String,
        url: String,
        proxyAddress: String? = null,
    ): File =
        withContext(Dispatchers.IO) {
            val isLocal =
                url.startsWith("data://") || url.startsWith("sdcard://") ||
                    url.startsWith("cache://") || url.startsWith("file://")
            val format = detectFormat(url)

            val sourceFile =
                if (isLocal) {
                    StoragePathResolver.resolveFile(context, url, allowRawPath = true)
                } else {
                    val tempFile =
                        File(context.cacheDir, "plugin_download_${System.currentTimeMillis()}")
                    try {
                        downloadToTempFile(url, proxyAddress, tempFile)
                    } catch (e: Exception) {
                        tempFile.delete()
                        throw e
                    }
                    tempFile
                }

            ensureActive()

            val extractWorkDir = File(context.cacheDir, "plugin_extract_${System.nanoTime()}")
            try {
                val soFile =
                    when (format) {
                        "so" -> sourceFile
                        "zip" -> extractSoFromZip(sourceFile, extractWorkDir)
                        "gz" -> extractSoFromGzip(sourceFile, extractWorkDir)
                        else -> throw IllegalArgumentException("Unsupported file format: $format")
                    }

                ensureActive()

                installFromFile(context, pluginName, soFile, sourceUrl = url)
            } finally {
                if (!isLocal) runCatching { sourceFile.delete() }
                runCatching { extractWorkDir.deleteRecursively() }
            }
        }

    private fun detectFormat(url: String): String {
        val path = url.substringBefore("?").substringAfterLast("/")
        return when {
            path.endsWith(".zip", ignoreCase = true) -> "zip"
            path.endsWith(".gz", ignoreCase = true) -> "gz"
            path.endsWith(".gzip", ignoreCase = true) -> "gz"
            path.endsWith(".so", ignoreCase = true) -> "so"
            else -> "so"
        }
    }

    private suspend fun downloadToTempFile(url: String, proxyAddress: String?, dest: File) {
        val proxy = proxyAddress?.trim()?.takeIf { it.isNotBlank() }?.let {
            HttpDownloader.parseProxy(it)
        }
        HttpDownloader.downloadToFileSuspend(
            url,
            dest,
            HttpDownloader.Config(
                connectTimeoutMs = 30_000L,
                readTimeoutMs = 30_000L,
                proxy = proxy,
                tag = "plugin_download",
            ),
        )
    }

    private fun extractSoFromZip(zipFile: File, tempDir: File): File {
        tempDir.mkdirs()
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".so")) {
                    val outFile = File(tempDir, File(entry.name).name)
                    outFile.outputStream().use { out -> zis.copyTo(out) }
                    return outFile
                }
                entry = zis.nextEntry
            }
        }
        throw FileNotFoundException("ZIP archive does not contain a .so file")
    }

    private fun extractSoFromGzip(gzFile: File, tempDir: File): File {
        tempDir.mkdirs()
        val outFile = File(tempDir, "extracted.so")
        GZIPInputStream(gzFile.inputStream().buffered()).use { gis ->
            outFile.outputStream().use { out -> gis.copyTo(out) }
        }
        return outFile
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun pluginRootDir(context: Context, pluginName: String): File {
        return File(context.filesDir, "plugins/$pluginName")
    }

    private fun configSourceMarkerFile(context: Context, pluginName: String): File {
        return pluginRootDir(context, pluginName).resolve(".config_source_url")
    }

    private fun pluginDir(context: Context, pluginName: String): File {
        return File(context.filesDir, "plugins/$pluginName/$deviceAbi")
    }
}

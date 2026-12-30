package info.loveyu.mfca.plugin

import android.content.Context
import android.os.Build
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private const val PLUGIN_DOWNLOAD_CALL_TIMEOUT_MS = 120_000L

    private val downloadLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val installMutexes = ConcurrentHashMap<String, Mutex>()

    /**
     * The preferred ABI for this device, chosen from [Build.SUPPORTED_ABIS].
     * Matches the subdirectory names used in the jniLibs zip.
     */
    val deviceAbi: String
        get() = Build.SUPPORTED_ABIS?.firstOrNull { abi ->
            abi in PluginArchiveExtractor.KNOWN_ABIS
        } ?: "arm64-v8a"

    /**
     * Returns the canonical path where the plugin .so should be installed.
     * The file may not exist yet; call one of the install functions first.
     */
    fun getInstalledPath(context: Context, pluginName: String): File {
        return pluginDir(context, pluginName).resolve("lib${pluginName}_plugin.so")
    }

    /** 返回上次替换前自动保留的插件 `.so.bak` 备份路径。 */
    fun getBackupPath(context: Context, pluginName: String): File {
        return pluginDir(context, pluginName).resolve("lib${pluginName}_plugin.so.bak")
    }

    /** 校验文件是否为合法且匹配当前设备 ABI 的 ELF 共享库（ET_DYN、小端、架构一致），拦截错误页面或异构 .so。 */
    fun isValidElfFile(file: File): Boolean = PluginArchiveExtractor.isValidElfFile(file, deviceAbi)

    internal fun isValidElfFile(file: File, expectedAbi: String): Boolean =
        PluginArchiveExtractor.isValidElfFile(file, expectedAbi)

    /** 原子将现有有效 `.so` 备份为 `.bak`，绝不修改正在 mmap 的原 inode。 */
    internal fun backupExistingSharedLibrary(target: File) {
        PluginArchiveExtractor.backupExistingSharedLibrary(target, deviceAbi) { msg ->
            LogManager.logWarn(TAG, msg)
        }
    }

    /** 是否存在可用于回滚的合法 `.so.bak` 备份。 */
    fun hasBackup(context: Context, pluginName: String): Boolean {
        return isValidElfFile(getBackupPath(context, pluginName))
    }

    /** 将插件 `.so` 原子回滚到上次备份的 `.so.bak`。 */
    fun rollbackFromBackup(context: Context, pluginName: String): Result<File> =
        runCatching {
            val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
            lock.lock()
            try {
                val bak = getBackupPath(context, pluginName)
                require(isValidElfFile(bak)) { "插件 '$pluginName' 没有可用的旧版备份" }
                val dest = getInstalledPath(context, pluginName)
                dest.parentFile?.mkdirs()
                val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.rollback.tmp")
                try {
                    bak.copyTo(staged, overwrite = true)
                    // Android 14+ SAFER_DYNAMIC_CODE_LOADING：在原子 rename 前即设为只读，消除可写窗口
                    runCatching { staged.setWritable(false, false) }
                    if (!staged.renameTo(dest)) {
                        throw java.io.IOException("无法原子回滚共享库: ${dest.name}")
                    }
                    runCatching { dest.setWritable(false, false) }
                } catch (e: Exception) {
                    runCatching {
                        staged.setWritable(true, false)
                        staged.delete()
                    }
                    throw e
                }
                // 回滚后清除 .source_url 与已消费的 .bak，避免被误判为当前 URL 缓存或重复回滚循环
                runCatching { sourceMarkerFile(context, pluginName).delete() }
                runCatching { bak.delete() }
                LogManager.logWarn(TAG, "Rolled back plugin '$pluginName' from backup (${dest.length() / 1024}KB)")
                dest
            } finally {
                lock.unlock()
            }
        }

    private fun stageAndReplaceSo(staged: File, dest: File) {
        PluginArchiveExtractor.stageAndReplaceSo(staged, dest, deviceAbi) { msg ->
            LogManager.logWarn(TAG, msg)
        }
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
        val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
        lock.lock()
        try {
            val dest = getInstalledPath(context, pluginName)
            dest.parentFile?.mkdirs()
            // 写同目录临时文件、校验 ELF 并备份旧版后原子 rename，避免原地覆写已 dlopen 映射的 .so
            val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
            try {
                source.inputStream().buffered().use { input ->
                    staged.outputStream().buffered().use { out ->
                        PluginArchiveExtractor.copyBounded(input, out, PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES)
                    }
                }
                stageAndReplaceSo(staged, dest)
            } catch (e: Exception) {
                runCatching {
                    staged.setWritable(true, false)
                    staged.delete()
                }
                throw e
            }
            if (sourceUrl != null) {
                sourceMarkerFile(context, pluginName).writeText(sourceUrl)
            } else {
                // 本地/匿名覆盖安装清除旧远端 .source_url 标记，避免缓存命中旧版本 URL
                runCatching { sourceMarkerFile(context, pluginName).delete() }
            }
            LogManager.logInfo(TAG, "Installed plugin '$pluginName' from ${source.absolutePath}")
            return dest
        } finally {
            lock.unlock()
        }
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
        val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
        lock.lock()
        try {
            val dest = getInstalledPath(context, pluginName)
            dest.parentFile?.mkdirs()
            val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
            try {
                stream.use { input ->
                    staged.outputStream().buffered().use { out ->
                        PluginArchiveExtractor.copyBounded(input, out, PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES)
                    }
                }
                stageAndReplaceSo(staged, dest)
            } catch (e: Exception) {
                runCatching {
                    staged.setWritable(true, false)
                    staged.delete()
                }
                throw e
            }
            runCatching { sourceMarkerFile(context, pluginName).delete() }
            LogManager.logInfo(TAG, "Installed plugin '$pluginName' from stream")
            return dest
        } finally {
            lock.unlock()
        }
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
    fun installFromUrl(
        context: Context,
        pluginName: String,
        url: String,
        proxyAddress: String? = null,
        forceRedownload: Boolean = false,
    ): File {
        val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
        lock.lock()
        try {
            // Double-check: another thread may have completed the download
            if (!forceRedownload && isInstalledFrom(context, pluginName, url)) {
                LogManager.logInfo(TAG, "Plugin '$pluginName' already installed by another thread")
                return getInstalledPath(context, pluginName)
            }

            val redactedUrl = info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url)
            LogManager.logInfo(TAG, "Downloading plugin '$pluginName' from $redactedUrl")
            val tempFile = File(context.cacheDir, "plugin_download_${pluginName}_${System.currentTimeMillis()}")
            try {
                HttpDownloader.downloadToFile(
                    url,
                    tempFile,
                    HttpDownloader.Config(
                        connectTimeoutMs = 30_000L,
                        readTimeoutMs = 30_000L,
                        callTimeoutMs = PLUGIN_DOWNLOAD_CALL_TIMEOUT_MS,
                        maxSizeBytes = PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES,
                        proxyAddress = proxyAddress,
                        tag = "plugin_$pluginName",
                    ),
                    progressCallback = HttpDownloader.ProgressCallback { downloaded, total ->
                        logProgress(pluginName, downloaded, total)
                    },
                )

                val isGz = PluginArchiveExtractor.detectFormat(url) == "gz"
                val dest = getInstalledPath(context, pluginName)
                dest.parentFile?.mkdirs()
                val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
                try {
                    if (isGz) {
                        GZIPInputStream(tempFile.inputStream().buffered()).use { gis ->
                            staged.outputStream().buffered().use { out ->
                                PluginArchiveExtractor.copyBounded(gis, out, PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES)
                            }
                        }
                    } else {
                        tempFile.inputStream().buffered().use { input ->
                            staged.outputStream().buffered().use { out ->
                                PluginArchiveExtractor.copyBounded(input, out, PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES)
                            }
                        }
                    }
                    stageAndReplaceSo(staged, dest)
                } catch (e: Exception) {
                    runCatching {
                        staged.setWritable(true, false)
                        staged.delete()
                    }
                    throw e
                }

                val sizeKB = dest.length() / 1024
                LogManager.logInfo(TAG, "Installed plugin '$pluginName' from $redactedUrl (${sizeKB}KB)")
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
        val lock = downloadLocks.computeIfAbsent(pluginName) { ReentrantLock() }
        lock.lock()
        try {
            getInstalledPath(context, pluginName).delete()
            getBackupPath(context, pluginName).delete()
            sourceMarkerFile(context, pluginName).delete()
            LogManager.logInfo(TAG, "Uninstalled plugin '$pluginName'")
        } finally {
            lock.unlock()
        }
    }

    // ── 插件配置文件缓存与拉取 ──────────────────────────────────────────────

    /** 返回插件配置文件的本地缓存路径：`<filesDir>/plugins/<pluginName>/config.json`。 */
    fun getConfigPath(context: Context, pluginName: String): File =
        PluginConfigStore.getConfigPath(context, pluginName)

    /** 判断本地是否已有匹配 [configUrl] 的非空配置缓存。 */
    fun isConfigCachedFor(context: Context, pluginName: String, configUrl: String): Boolean =
        PluginConfigStore.isConfigCachedFor(context, pluginName, configUrl)

    /** 读取已缓存的插件配置 JSON 文本，不存在或为空时返回 null。 */
    fun readCachedConfig(context: Context, pluginName: String): String? =
        PluginConfigStore.readCachedConfig(context, pluginName)

    /** 从远程 URL 或本地协议路径拉取插件 JSON 配置，校验合法性后原子写入私有缓存目录。 */
    fun refreshPluginConfig(
        context: Context,
        pluginName: String,
        configUrl: String,
        headers: Map<String, String> = emptyMap(),
        proxyAddress: String? = null,
    ): Result<String> =
        PluginConfigStore.refreshPluginConfig(context, pluginName, configUrl, headers, proxyAddress)

    /** 将远程或本地插件配置内容规范化为合法 JSON 文本（支持直接 JSON 或 YAML 对象/数组）。 */
    internal fun normalizeConfigToJson(rawText: String): String =
        PluginConfigStore.normalizeConfigToJson(rawText)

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
            val mutex = installMutexes.computeIfAbsent(pluginName) { Mutex() }
            mutex.withLock {
                if (isInstalledFrom(context, pluginName, url)) {
                    return@withLock getInstalledPath(context, pluginName)
                }
                val isLocal =
                    url.startsWith("data://") || url.startsWith("sdcard://") ||
                        url.startsWith("cache://") || url.startsWith("file://")
                val format = PluginArchiveExtractor.detectFormat(url)

                val sourceFile =
                    if (isLocal) {
                        StoragePathResolver.resolveFile(context, url, allowRawPath = true)
                    } else {
                        val tempFile =
                            File(context.cacheDir, "plugin_download_${pluginName}_${System.nanoTime()}")
                        try {
                            downloadToTempFile(url, pluginName, proxyAddress, tempFile)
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
                            "zip" -> PluginArchiveExtractor.extractSoFromZip(sourceFile, extractWorkDir, deviceAbi)
                            "gz" -> PluginArchiveExtractor.extractSoFromGzip(sourceFile, extractWorkDir)
                            else -> throw IllegalArgumentException("Unsupported file format: $format")
                        }

                    ensureActive()

                    installFromFile(context, pluginName, soFile, sourceUrl = url)
                } finally {
                    if (!isLocal) runCatching { sourceFile.delete() }
                    runCatching { extractWorkDir.deleteRecursively() }
                }
            }
        }

    private suspend fun downloadToTempFile(url: String, pluginName: String, proxyAddress: String?, dest: File) {
        HttpDownloader.downloadToFileSuspend(
            url,
            dest,
            HttpDownloader.Config(
                connectTimeoutMs = 30_000L,
                readTimeoutMs = 30_000L,
                callTimeoutMs = PLUGIN_DOWNLOAD_CALL_TIMEOUT_MS,
                maxSizeBytes = PluginArchiveExtractor.MAX_EXTRACTED_SO_BYTES,
                proxyAddress = proxyAddress,
                tag = "plugin_$pluginName",
            ),
        )
    }

    internal fun extractSoFromZip(zipFile: File, tempDir: File, targetAbi: String = deviceAbi): File =
        PluginArchiveExtractor.extractSoFromZip(zipFile, tempDir, targetAbi)

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun pluginDir(context: Context, pluginName: String): File {
        return File(context.filesDir, "plugins/$pluginName/$deviceAbi")
    }
}

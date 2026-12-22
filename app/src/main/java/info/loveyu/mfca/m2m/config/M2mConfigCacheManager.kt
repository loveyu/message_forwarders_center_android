package info.loveyu.mfca.m2m.config

import info.loveyu.mfca.m2m.models.M2mConfigCacheState

import android.content.Context
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

object M2mConfigCacheManager {

    fun cancelDownload() {
        HttpDownloader.cancel("vpn_config")
    }

    private data class CacheMeta(
        val lastUpdatedMs: Long,
        val contentHash: String,
    )

    fun inspect(context: Context, config: M2mInputConfig): M2mConfigCacheState {
        val source = sourceFile(context, config.name)
        val meta = loadMeta(context, config.name)
        val lastGood = lastGoodSourceFile(context, config.name)
        val lastGoodMeta = loadLastGoodMeta(context, config.name)
        val hasLastGood = lastGood.exists() && lastGood.length() > 0L
        val canRollback =
            hasLastGood && (meta == null || lastGoodMeta == null || meta.contentHash != lastGoodMeta.contentHash)
        val nextRefreshMs =
            if (config.refreshIntervalMs > 0 && meta != null) {
                meta.lastUpdatedMs + config.refreshIntervalMs
            } else {
                null
            }
        return M2mConfigCacheState(
            isCached = source.exists() && meta != null,
            lastUpdatedMs = meta?.lastUpdatedMs,
            nextRefreshMs = nextRefreshMs,
            filePath = source.absolutePath.takeIf { source.exists() },
            hasLastGoodBackup = hasLastGood,
            canRollback = canRollback,
        )
    }

    /**
     * Downloads the remote config and caches it.
     * Returns true if the content changed (or was newly downloaded), false if unchanged.
     */
    fun downloadConfig(context: Context, config: M2mInputConfig): Result<Boolean> {
        return runCatching {
            require(
                config.configUrl.startsWith("http://") ||
                    config.configUrl.startsWith("https://"),
            ) {
                "configUrl 仅支持 http/https"
            }
            cacheDir(context).mkdirs()
            val content = HttpDownloader.downloadString(
                config.configUrl,
                HttpDownloader.Config(
                    connectTimeoutMs = 15_000L,
                    readTimeoutMs = 30_000L,
                    writeTimeoutMs = 15_000L,
                    callTimeoutMs = 60_000L,
                    sslRetryCount = 2,
                    tag = "vpn_config",
                    userAgent = "FlowGate-Android",
                    insecure = config.insecure,
                ),
            )
            // 预检下载内容是否为合法 YAML 映射，避免远端返回 HTML 拦截页或空内容覆盖旧好缓存
            val parsedYaml =
                org.snakeyaml.engine.v2.api.Load(
                    org.snakeyaml.engine.v2.api.LoadSettings.builder().build(),
                ).loadFromString(content)
            require(parsedYaml is Map<*, *> && parsedYaml.isNotEmpty()) {
                "下载的配置不是有效的 YAML 映射"
            }
            val newHash = sha256(content)
            val oldMeta = loadMeta(context, config.name)
            val changed = oldMeta?.contentHash != newHash
            writeTextAtomically(sourceFile(context, config.name), content)
            saveMeta(
                context,
                config.name,
                CacheMeta(lastUpdatedMs = System.currentTimeMillis(), contentHash = newHash),
            )
            if (changed) {
                LogManager.logInfo("VPN", "Config cache updated for ${config.name}: hash=$newHash")
            } else {
                LogManager.logInfo("VPN", "Config cache refreshed (unchanged) for ${config.name}")
            }
            changed
        }
    }

    /** 将当前已成功启动并就绪的候选配置快照保存为 Last-Known-Good 备份。 */
    fun markLastGood(context: Context, candidateName: String): Boolean {
        val source = sourceFile(context, candidateName)
        if (!source.exists() || source.length() == 0L) return false
        return runCatching {
            val content = source.readText()
            val hash = loadMeta(context, candidateName)?.contentHash ?: sha256(content)
            val prevLastGoodMeta = loadLastGoodMeta(context, candidateName)
            val lastGoodFile = lastGoodSourceFile(context, candidateName)
            if (lastGoodFile.exists() && prevLastGoodMeta?.contentHash == hash) {
                return@runCatching false
            }
            writeTextAtomically(lastGoodFile, content)
            saveMetaToFile(
                lastGoodMetaFile(context, candidateName),
                CacheMeta(lastUpdatedMs = System.currentTimeMillis(), contentHash = hash),
            )
            LogManager.logInfo("VPN", "Saved last-known-good config snapshot for $candidateName: hash=$hash")
            true
        }.getOrElse { e ->
            LogManager.logWarn("VPN", "Failed to save last-good snapshot for $candidateName: ${e.message}")
            false
        }
    }

    /** 是否存在与当前缓存内容不同的 Last-Known-Good 配置备份（可用于自动或手动回滚）。 */
    fun hasDifferentLastGood(context: Context, candidateName: String): Boolean {
        val lastGoodFile = lastGoodSourceFile(context, candidateName)
        if (!lastGoodFile.exists() || lastGoodFile.length() == 0L) return false
        val currentMeta = loadMeta(context, candidateName)
        val lastGoodMeta = loadLastGoodMeta(context, candidateName)
        if (currentMeta != null && lastGoodMeta != null) {
            return currentMeta.contentHash != lastGoodMeta.contentHash
        }
        val source = sourceFile(context, candidateName)
        if (!source.exists()) return true
        return runCatching { sha256(source.readText()) != sha256(lastGoodFile.readText()) }.getOrDefault(true)
    }

    /** 将指定候选配置回滚至上次验证可用的 Last-Known-Good 备份。 */
    fun rollbackToLastGood(context: Context, candidateName: String): Result<Boolean> {
        return runCatching {
            val lastGoodFile = lastGoodSourceFile(context, candidateName)
            require(lastGoodFile.exists() && lastGoodFile.length() > 0L) {
                "候选 $candidateName 没有上次可用配置备份"
            }
            val content = lastGoodFile.readText()
            val parsedYaml =
                org.snakeyaml.engine.v2.api.Load(
                    org.snakeyaml.engine.v2.api.LoadSettings.builder().build(),
                ).loadFromString(content)
            require(parsedYaml is Map<*, *> && parsedYaml.isNotEmpty()) {
                "备份配置内容不是有效的 YAML 映射"
            }
            val backupHash = loadLastGoodMeta(context, candidateName)?.contentHash ?: sha256(content)
            val currentHash = loadMeta(context, candidateName)?.contentHash
            if (sourceFile(context, candidateName).exists() && currentHash == backupHash) {
                return@runCatching false
            }
            writeTextAtomically(sourceFile(context, candidateName), content)
            saveMeta(
                context,
                candidateName,
                CacheMeta(lastUpdatedMs = System.currentTimeMillis(), contentHash = backupHash),
            )
            LogManager.logWarn("VPN", "Rolled back m2m config for $candidateName to last-known-good (hash=$backupHash)")
            true
        }
    }

    fun deleteCache(context: Context, candidateName: String): Result<Unit> {
        return runCatching {
            sourceFile(context, candidateName).delete()
            metaFile(context, candidateName).delete()
            lastGoodSourceFile(context, candidateName).delete()
            lastGoodMetaFile(context, candidateName).delete()
            LogManager.logInfo("VPN", "Config cache deleted for $candidateName")
        }
    }

    fun getCachedSourceFile(context: Context, candidateName: String): File? {
        return sourceFile(context, candidateName).takeIf { it.exists() }
    }

    private fun cacheDir(context: Context) = File(context.filesDir, "vpn/config_cache")

    private fun sourceFile(context: Context, name: String) =
        File(cacheDir(context), "${sanitize(name)}.yaml")

    private fun metaFile(context: Context, name: String) =
        File(cacheDir(context), "${sanitize(name)}.meta.json")

    private fun lastGoodSourceFile(context: Context, name: String) =
        File(cacheDir(context), "${sanitize(name)}.last_good.yaml")

    private fun lastGoodMetaFile(context: Context, name: String) =
        File(cacheDir(context), "${sanitize(name)}.last_good.meta.json")

    private fun loadMeta(context: Context, name: String): CacheMeta? = loadMetaFromFile(metaFile(context, name))

    private fun loadLastGoodMeta(context: Context, name: String): CacheMeta? =
        loadMetaFromFile(lastGoodMetaFile(context, name))

    private fun loadMetaFromFile(file: File): CacheMeta? {
        return runCatching {
            val json = JSONObject(file.readText())
            CacheMeta(
                lastUpdatedMs = json.getLong("lastUpdatedMs"),
                contentHash = json.getString("contentHash"),
            )
        }.getOrNull()
    }

    private fun saveMeta(context: Context, name: String, meta: CacheMeta) {
        saveMetaToFile(metaFile(context, name), meta)
    }

    private fun saveMetaToFile(file: File, meta: CacheMeta) {
        val json = JSONObject()
        json.put("lastUpdatedMs", meta.lastUpdatedMs)
        json.put("contentHash", meta.contentHash)
        writeTextAtomically(file, json.toString())
    }

    private fun writeTextAtomically(dest: File, content: String) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeText(content)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    private fun sha256(content: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun sanitize(name: String) =
        info.loveyu.mfca.util.SensitiveRedactor.sanitizeSafeFileName(name)
}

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

    fun deleteCache(context: Context, candidateName: String): Result<Unit> {
        return runCatching {
            sourceFile(context, candidateName).delete()
            metaFile(context, candidateName).delete()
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

    private fun loadMeta(context: Context, name: String): CacheMeta? {
        return runCatching {
            val json = JSONObject(metaFile(context, name).readText())
            CacheMeta(
                lastUpdatedMs = json.getLong("lastUpdatedMs"),
                contentHash = json.getString("contentHash"),
            )
        }.getOrNull()
    }

    private fun saveMeta(context: Context, name: String, meta: CacheMeta) {
        val json = JSONObject()
        json.put("lastUpdatedMs", meta.lastUpdatedMs)
        json.put("contentHash", meta.contentHash)
        writeTextAtomically(metaFile(context, name), json.toString())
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

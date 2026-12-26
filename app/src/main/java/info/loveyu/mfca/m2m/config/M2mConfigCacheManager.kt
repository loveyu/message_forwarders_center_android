package info.loveyu.mfca.m2m.config

import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mRuleMode

import android.content.Context
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object M2mConfigCacheManager {

    private val fallbackRuleModeCache = ConcurrentHashMap<String, Pair<String, M2mRuleMode>>()

    fun cancelDownload() {
        HttpDownloader.cancel("vpn_config")
    }

    private data class CacheMeta(
        val lastUpdatedMs: Long,
        val contentHash: String,
        val configuredRuleMode: M2mRuleMode? = null,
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
        val isCached = source.exists() && meta != null
        val configuredRuleMode =
            if (meta != null && source.exists()) {
                meta.configuredRuleMode ?: resolveRuleModeFromSourceCached(source, meta.contentHash)
            } else {
                null
            }
        return M2mConfigCacheState(
            isCached = isCached,
            lastUpdatedMs = meta?.lastUpdatedMs,
            nextRefreshMs = nextRefreshMs,
            filePath = source.absolutePath.takeIf { source.exists() },
            hasLastGoodBackup = hasLastGood,
            canRollback = canRollback,
            configuredRuleMode = configuredRuleMode,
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
            val configuredRuleMode = resolveYamlRuleMode(parsedYaml)
            val newHash = sha256(content)
            val changed =
                withCandidateLock(config.name) {
                    val oldMeta = loadMeta(context, config.name)
                    val isChanged = oldMeta?.contentHash != newHash
                    writeTextAtomically(sourceFile(context, config.name), content)
                    saveMeta(
                        context,
                        config.name,
                        CacheMeta(
                            lastUpdatedMs = System.currentTimeMillis(),
                            contentHash = newHash,
                            configuredRuleMode = configuredRuleMode,
                        ),
                    )
                    if (isChanged) {
                        clearProviderCaches(context, config.name)
                    }
                    isChanged
                }
            if (changed) {
                LogManager.logInfo("VPN", "Config cache updated for ${config.name}: hash=$newHash")
            } else {
                LogManager.logInfo("VPN", "Config cache refreshed (unchanged) for ${config.name}")
            }
            changed
        }
    }

    private val candidateLocks = ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    private inline fun <T> withCandidateLock(candidateName: String, block: () -> T): T {
        val key = sanitize(candidateName)
        val lock = candidateLocks.computeIfAbsent(key) { java.util.concurrent.locks.ReentrantLock() }
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** 将当前已成功启动并就绪的候选配置快照保存为 Last-Known-Good 备份。 */
    fun markLastGood(context: Context, candidateName: String): Boolean {
        return withCandidateLock(candidateName) {
            val source = sourceFile(context, candidateName)
            if (!source.exists() || source.length() == 0L) return@withCandidateLock false
            runCatching {
                val currentMeta = loadMeta(context, candidateName)
                val prevLastGoodMeta = loadLastGoodMeta(context, candidateName)
                val lastGoodFile = lastGoodSourceFile(context, candidateName)
                // 先按元数据哈希快速短路，避免每轮运行态巡检全量 readText() 读取大订阅 YAML
                if (currentMeta != null &&
                    lastGoodFile.exists() &&
                    prevLastGoodMeta?.contentHash == currentMeta.contentHash
                ) {
                    return@runCatching false
                }
                val content = source.readText()
                val hash = sha256(content)
                val configuredRuleMode = currentMeta?.configuredRuleMode ?: extractRuleModeFromYamlText(content)
                if (lastGoodFile.exists() && prevLastGoodMeta?.contentHash == hash) {
                    return@runCatching false
                }
                writeTextAtomically(lastGoodFile, content)
                saveMetaToFile(
                    lastGoodMetaFile(context, candidateName),
                    CacheMeta(
                        lastUpdatedMs = System.currentTimeMillis(),
                        contentHash = hash,
                        configuredRuleMode = configuredRuleMode,
                    ),
                )
                LogManager.logInfo("VPN", "Saved last-known-good config snapshot for $candidateName: hash=$hash")
                true
            }.getOrElse { e ->
                LogManager.logWarn("VPN", "Failed to save last-good snapshot for $candidateName: ${e.message}")
                false
            }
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
            withCandidateLock(candidateName) {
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
                val configuredRuleMode = resolveYamlRuleMode(parsedYaml)
                val backupHash = loadLastGoodMeta(context, candidateName)?.contentHash ?: sha256(content)
                val currentHash = loadMeta(context, candidateName)?.contentHash
                if (sourceFile(context, candidateName).exists() && currentHash == backupHash) {
                    return@withCandidateLock false
                }
                writeTextAtomically(sourceFile(context, candidateName), content)
                saveMeta(
                    context,
                    candidateName,
                    CacheMeta(
                        lastUpdatedMs = System.currentTimeMillis(),
                        contentHash = backupHash,
                        configuredRuleMode = configuredRuleMode,
                    ),
                )
                clearProviderCaches(context, candidateName)
                LogManager.logWarn("VPN", "Rolled back m2m config for $candidateName to last-known-good (hash=$backupHash)")
                true
            }
        }
    }

    fun deleteCache(context: Context, candidateName: String): Result<Unit> {
        return runCatching {
            withCandidateLock(candidateName) {
                val source = sourceFile(context, candidateName)
                fallbackRuleModeCache.remove(source.absolutePath)
                source.delete()
                metaFile(context, candidateName).delete()
                lastGoodSourceFile(context, candidateName).delete()
                lastGoodMetaFile(context, candidateName).delete()
                runtimeProfileFile(context, candidateName).delete()
                clearProviderCaches(context, candidateName)
                LogManager.logInfo("VPN", "Config cache deleted for $candidateName")
            }
        }
    }

    /** 清理候选运行目录下的 provider 缓存子目录（rules/ruleset/proxies），避免配置更新或回滚后残留旧规则。 */
    internal fun clearProviderCaches(context: Context, candidateName: String) {
        val runtimeDir = File(context.filesDir, "vpn/runtime/${sanitize(candidateName)}")
        if (!runtimeDir.isDirectory) return
        listOf("rules", "ruleset", "proxies").forEach { subName ->
            val subDir = File(runtimeDir, subName)
            if (subDir.exists()) {
                runCatching { subDir.deleteRecursively() }
            }
        }
    }

    private fun runtimeProfileFile(context: Context, name: String) =
        File(context.filesDir, "vpn/profiles/${sanitize(name)}.runtime.yaml")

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
                configuredRuleMode = parseRuleMode(json.optString("configuredRuleMode", "")),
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
        meta.configuredRuleMode?.let { json.put("configuredRuleMode", it.name) }
        writeTextAtomically(file, json.toString())
    }

    private fun resolveRuleModeFromSourceCached(source: File, contentHash: String): M2mRuleMode {
        val key = source.absolutePath
        fallbackRuleModeCache[key]?.let { (cachedHash, cachedMode) ->
            if (cachedHash == contentHash) return cachedMode
        }
        val mode =
            runCatching {
                source.bufferedReader().useLines { lines -> extractRuleModeFromYamlLines(lines) }
            }.getOrDefault(M2mRuleMode.rule)
        fallbackRuleModeCache[key] = contentHash to mode
        return mode
    }

    internal fun resolveYamlRuleMode(yamlRoot: Map<*, *>): M2mRuleMode {
        val raw = yamlRoot["mode"]?.toString()
        return parseRuleMode(raw) ?: M2mRuleMode.rule
    }

    internal fun extractRuleModeFromYamlText(content: String): M2mRuleMode =
        extractRuleModeFromYamlLines(content.lineSequence())

    /**
     * 轻量扫描顶层 `mode:` 标量值，避免在状态刷新时对大配置文件执行全量 YAML AST 解析。
     * 未显式声明时按 mihomo 默认行为回落为 [M2mRuleMode.rule]。
     */
    private fun extractRuleModeFromYamlLines(lines: Sequence<String>): M2mRuleMode {
        var matched: M2mRuleMode? = null
        var isFirstLine = true
        for (rawLine in lines) {
            val line =
                if (isFirstLine) {
                    isFirstLine = false
                    rawLine.removePrefix("\uFEFF")
                } else {
                    rawLine
                }
            if (!line.startsWith("mode")) continue
            val rest = line.substring(4).trimStart(' ', '\t')
            if (!rest.startsWith(':')) continue
            val valuePart = rest.substring(1).trim()
            val cleaned = stripYamlInlineScalar(valuePart)
            parseRuleMode(cleaned)?.let { matched = it }
        }
        return matched ?: M2mRuleMode.rule
    }

    private fun stripYamlInlineScalar(raw: String): String {
        if (raw.isEmpty()) return ""
        val first = raw[0]
        if (first == '"' || first == '\'') {
            val endIdx = raw.indexOf(first, startIndex = 1)
            if (endIdx > 0) return raw.substring(1, endIdx)
        }
        val commentIdx = raw.indexOf('#')
        return (if (commentIdx >= 0) raw.substring(0, commentIdx) else raw).trim()
    }

    private fun parseRuleMode(raw: String?): M2mRuleMode? {
        val normalized = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return M2mRuleMode.entries.firstOrNull { it.name == normalized }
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

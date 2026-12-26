package info.loveyu.mfca.script

import android.content.Context
import info.loveyu.mfca.util.network.NetworkConditionChecker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 独立脚本文件与触发规则注册表。
 *
 * 第一版直接将脚本文本存放于 App 私有目录 `filesDir/scripts/` 下（`.js` 文件），
 * 触发规则保存在同目录 `rules.json`，保持轻量零迁移成本。
 */
internal class ScriptRegistry(
    context: Context,
) {
    private val scriptsDir: File = File(context.filesDir, SCRIPTS_DIR_NAME).apply { mkdirs() }
    private val remoteDir: File = File(scriptsDir, REMOTE_CACHE_DIR_NAME).apply { mkdirs() }
    private val rulesFile: File = File(scriptsDir, RULES_FILE_NAME)

    // ── Script Files ──

    /** 保存脚本文本（自动规范化为 .js 文件）。 */
    @Synchronized
    fun saveScript(
        name: String,
        content: String,
    ) {
        val safeName = sanitizeName(name)
        writeAtomic(File(scriptsDir, "$safeName.js"), content)
    }

    /** 读取脚本文本，不存在则返回 null。 */
    @Synchronized
    fun readScript(name: String): String? {
        val safeName = sanitizeName(name)
        val file = File(scriptsDir, "$safeName.js")
        return if (file.exists()) file.readText() else null
    }

    /** 删除脚本及其对应触发规则。 */
    @Synchronized
    fun deleteScript(name: String): Boolean {
        val safeName = sanitizeName(name)
        val file = File(scriptsDir, "$safeName.js")
        val deleted = file.exists() && file.delete()
        val remaining = loadRules().filterNot { it.name == safeName }
        saveRules(remaining)
        return deleted
    }

    /** 列出所有已保存脚本名称（不含 .js 后缀）。 */
    @Synchronized
    fun listScripts(): List<String> = listScriptSizes().keys.sorted()

    /** 列出所有已保存脚本名称及字节长度（仅查文件元数据，不读取文件内容）。 */
    @Synchronized
    fun listScriptSizes(): Map<String, Long> =
        scriptsDir
            .listFiles { f -> f.isFile && f.extension == "js" }
            ?.sortedBy { it.nameWithoutExtension }
            ?.associate { it.nameWithoutExtension to it.length() }
            ?: emptyMap()

    // ── Remote URL Script Cache ──

    /** 判断远端脚本是否已有匹配 [sourceUrl] 的本地非空缓存。 */
    @Synchronized
    fun isRemoteCachedFor(
        name: String,
        sourceUrl: String,
    ): Boolean {
        val safeName = sanitizeName(name)
        val cacheFile = File(remoteDir, "$safeName.js")
        val marker = File(remoteDir, "$safeName.source_url")
        return cacheFile.isFile &&
            cacheFile.length() > 0L &&
            marker.isFile &&
            runCatching { marker.readText().trim() == sourceUrl.trim() }.getOrDefault(false)
    }

    /** 原子写入远端脚本缓存及来源 URL 标记，返回 (sizeBytes, lastModifiedMs)。 */
    @Synchronized
    fun saveRemoteCache(
        name: String,
        sourceUrl: String,
        content: String,
    ): Pair<Long, Long> {
        val safeName = sanitizeName(name)
        val cacheFile = File(remoteDir, "$safeName.js")
        val marker = File(remoteDir, "$safeName.source_url")
        writeAtomic(cacheFile, content)
        writeAtomic(marker, sourceUrl.trim())
        return cacheFile.length() to cacheFile.lastModified()
    }

    /** 删除指定脚本的远端缓存及来源 URL 标记。 */
    @Synchronized
    fun deleteRemoteCache(name: String) {
        val safeName = sanitizeName(name)
        File(remoteDir, "$safeName.js").delete()
        File(remoteDir, "$safeName.source_url").delete()
    }

    /** 读取远端缓存脚本源码；指定 [expectedSourceUrl] 时仅在来源 URL 匹配时返回。 */
    @Synchronized
    fun readRemoteCache(
        name: String,
        expectedSourceUrl: String? = null,
    ): String? {
        val safeName = sanitizeName(name)
        if (expectedSourceUrl != null && !isRemoteCachedFor(safeName, expectedSourceUrl)) {
            return null
        }
        val cacheFile = File(remoteDir, "$safeName.js")
        return if (cacheFile.isFile && cacheFile.length() > 0L) cacheFile.readText() else null
    }

    /** 获取单个远端缓存文件的元数据 (sizeBytes, lastModifiedMs)；指定 [expectedSourceUrl] 时校验来源 URL。 */
    @Synchronized
    fun getRemoteCacheMeta(
        name: String,
        expectedSourceUrl: String? = null,
    ): Pair<Long, Long>? {
        val safeName = sanitizeName(name)
        if (expectedSourceUrl != null && !isRemoteCachedFor(safeName, expectedSourceUrl)) {
            return null
        }
        val cacheFile = File(remoteDir, "$safeName.js")
        return if (cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.length() to cacheFile.lastModified()
        } else {
            null
        }
    }

    /** 批量列出所有远端缓存脚本元数据 (name -> (sizeBytes, lastModifiedMs))，可选按期望 URL 过滤。 */
    @Synchronized
    fun listRemoteCacheMeta(
        expectedUrls: Map<String, String>? = null,
    ): Map<String, Pair<Long, Long>> =
        remoteDir
            .listFiles { f -> f.isFile && f.extension == "js" && f.length() > 0L }
            ?.filter { f ->
                val expected = expectedUrls?.get(f.nameWithoutExtension)
                expected == null || isRemoteCachedFor(f.nameWithoutExtension, expected)
            }
            ?.associate { it.nameWithoutExtension to (it.length() to it.lastModified()) }
            ?: emptyMap()

    // ── Trigger Rules ──

    /** 读取全部触发规则。 */
    @Synchronized
    fun loadRules(): List<ScriptRule> {
        if (!rulesFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(rulesFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val events = parseJsonStringList(obj.optJSONArray("events"))
                    val ssids =
                        (
                            parseJsonStringList(obj.optJSONArray("ssids")) +
                                splitLegacyCsv(obj.optString("ssid", ""))
                        ).distinct()
                    val wifiGroups =
                        (
                            parseJsonStringList(obj.optJSONArray("wifiGroups")) +
                                splitLegacyCsv(obj.optString("wifiGroup", ""))
                        ).distinct()
                    add(
                        ScriptRule(
                            name = obj.getString("name"),
                            enabled = obj.optBoolean("enabled", true),
                            events = events,
                            ssids = ssids,
                            wifiGroups = wifiGroups,
                            captivePortalOnly = obj.optBoolean("captivePortalOnly", false),
                            timeoutMs = obj.optLong("timeoutMs", 0L).takeIf { it > 0L },
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 更新或新增单条触发规则。 */
    @Synchronized
    fun upsertRule(rule: ScriptRule) {
        val safeRule = rule.copy(name = sanitizeName(rule.name))
        val updated = loadRules().filterNot { it.name == safeRule.name } + safeRule
        saveRules(updated)
    }

    /** 按事件参数筛选命中的启用规则。 */
    @Synchronized
    fun matchRules(
        eventType: String,
        ssid: String?,
        bssid: String? = null,
        captivePortal: Boolean,
    ): List<ScriptRule> =
        loadRules().filter { rule ->
            if (!rule.enabled) return@filter false
            if (rule.events.isNotEmpty() && eventType !in rule.events) return@filter false
            if (rule.captivePortalOnly && !captivePortal) return@filter false
            NetworkConditionChecker.matchesWifiFilter(ssid, bssid, rule.wifiGroups, rule.ssids)
        }

    // ── Helpers ──

    private fun saveRules(rules: List<ScriptRule>) {
        val arr = JSONArray()
        rules.forEach { rule ->
            arr.put(
                JSONObject().apply {
                    put("name", rule.name)
                    put("enabled", rule.enabled)
                    put("events", JSONArray(rule.events))
                    if (rule.ssids.isNotEmpty()) put("ssids", JSONArray(rule.ssids))
                    if (rule.wifiGroups.isNotEmpty()) put("wifiGroups", JSONArray(rule.wifiGroups))
                    put("captivePortalOnly", rule.captivePortalOnly)
                    if (rule.timeoutMs != null && rule.timeoutMs > 0L) put("timeoutMs", rule.timeoutMs)
                },
            )
        }
        writeAtomic(rulesFile, arr.toString(2))
    }

    private fun parseJsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }

    private fun splitLegacyCsv(raw: String): List<String> =
        raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    private fun writeAtomic(
        target: File,
        content: String,
    ) {
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun sanitizeName(name: String): String {
        val trimmed = name.trim().removeSuffix(".js")
        require(trimmed.isNotEmpty() && trimmed.matches(SAFE_NAME_REGEX)) {
            "非法脚本名称：$name（仅允许字母、数字、下划线、短横线）"
        }
        return trimmed
    }

    companion object {
        private const val SCRIPTS_DIR_NAME = "scripts"
        private const val REMOTE_CACHE_DIR_NAME = "remote"
        private const val RULES_FILE_NAME = "rules.json"
        private val SAFE_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

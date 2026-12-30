package info.loveyu.mfca.script

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 脚本轻量 KV 持久化存储。
 *
 * 默认按脚本名隔离命名空间；传入 `shared = true` 时读写全局共享命名空间。
 */
internal class ScriptStorage(
    private val context: Context,
) {
    fun get(
        scriptName: String,
        key: String,
        shared: Boolean = false,
    ): String? = prefs().getString(storageKey(scriptName, key, shared), null)

    @Synchronized
    fun set(
        scriptName: String,
        key: String,
        value: String?,
        shared: Boolean = false,
    ) {
        require(key.isNotEmpty() && key.length <= MAX_KEY_CHARS) {
            "storage key must be 1..$MAX_KEY_CHARS chars"
        }
        val nsPrefix = namespacePrefix(scriptName, shared)
        val fullKey = nsPrefix + key
        val sp = prefs()
        val editor = sp.edit()
        if (value == null) {
            editor.remove(fullKey)
        } else {
            require(value.toByteArray(Charsets.UTF_8).size <= MAX_VALUE_BYTES) {
                "storage value exceeds ${MAX_VALUE_BYTES / 1024}KB limit"
            }
            if (!sp.contains(fullKey)) {
                val existingCount = sp.all.keys.count { it.startsWith(nsPrefix) }
                require(existingCount < MAX_KEYS_PER_NAMESPACE) {
                    "storage namespace key limit ($MAX_KEYS_PER_NAMESPACE) exceeded"
                }
            }
            editor.putString(fullKey, value)
        }
        editor.apply()
    }

    fun remove(
        scriptName: String,
        key: String,
        shared: Boolean = false,
    ) {
        prefs().edit().remove(storageKey(scriptName, key, shared)).apply()
    }

    fun keys(
        scriptName: String,
        prefix: String = "",
        shared: Boolean = false,
    ): String {
        val nsPrefix = namespacePrefix(scriptName, shared)
        val list =
            prefs()
                .all
                .keys
                .filter { it.startsWith(nsPrefix) }
                .map { it.removePrefix(nsPrefix) }
                .filter { prefix.isEmpty() || it.startsWith(prefix) }
                .sorted()
        return JSONArray(list).toString()
    }

    private fun prefs(): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun namespacePrefix(
        scriptName: String,
        shared: Boolean,
    ): String =
        if (shared) {
            "shared:"
        } else {
            "ns_${scriptName.replace(UNSAFE_NS_REGEX, "_")}:"
        }

    private fun storageKey(
        scriptName: String,
        key: String,
        shared: Boolean,
    ): String = namespacePrefix(scriptName, shared) + key

    private companion object {
        // 统一使用单个文件以便 backup_rules / data_extraction_rules 精确排除
        const val PREFS_NAME = "flowgate_script_storage"
        const val MAX_KEY_CHARS = 256
        const val MAX_VALUE_BYTES = 64 * 1024
        const val MAX_KEYS_PER_NAMESPACE = 200
        val UNSAFE_NS_REGEX = Regex("[^A-Za-z0-9_-]")
    }
}

/**
 * 解析宿主 API 的可选选项对象 JSON。
 */
internal fun parseOptionsJson(raw: Any?): JSONObject =
    when (raw) {
        is String -> runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
        else -> JSONObject()
    }

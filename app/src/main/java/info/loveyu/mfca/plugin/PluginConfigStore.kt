package info.loveyu.mfca.plugin

import android.content.Context
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.StoragePathResolver
import info.loveyu.mfca.util.http.HttpDownloader
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File

/**
 * 插件配置文件本地缓存与远程/本地协议拉取逻辑，供 [PluginManager] 委托调用。
 */
internal object PluginConfigStore {
    private const val TAG = "PluginManager"
    private const val MAX_PLUGIN_CONFIG_BYTES = 2L * 1024L * 1024L
    private val SAFE_PLUGIN_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

    fun getConfigPath(context: Context, pluginName: String): File =
        pluginRootDir(context, pluginName).resolve("config.json")

    fun isConfigCachedFor(context: Context, pluginName: String, configUrl: String): Boolean {
        val f = getConfigPath(context, pluginName)
        if (!f.exists() || f.length() == 0L) return false
        val marker = configSourceMarkerFile(context, pluginName)
        return marker.exists() && marker.readText().trim() == configUrl.trim()
    }

    fun readCachedConfig(context: Context, pluginName: String): String? {
        val f = getConfigPath(context, pluginName)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private val configLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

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
                    val insecure = Preferences(context).insecureConfigDownload
                    HttpDownloader.downloadString(
                        trimmedUrl,
                        HttpDownloader.Config(
                            connectTimeoutMs = 15_000L,
                            readTimeoutMs = 30_000L,
                            callTimeoutMs = 60_000L,
                            proxyAddress = proxyAddress,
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

            val lock = configLocks.computeIfAbsent(pluginName) { Any() }
            synchronized(lock) {
                val dest = getConfigPath(context, pluginName)
                dest.parentFile?.mkdirs()
                writeTextAtomically(dest, normalizedJson)
                writeTextAtomically(configSourceMarkerFile(context, pluginName), trimmedUrl)
            }
            LogManager.logInfo(TAG, "Refreshed plugin config '$pluginName' from $redactedUrl (${normalizedJson.length} chars)")
            normalizedJson
        }

    private fun writeTextAtomically(dest: File, content: String) {
        dest.parentFile?.mkdirs()
        val staged = File(dest.parentFile, ".${dest.name}.${System.nanoTime()}.tmp")
        try {
            staged.writeText(content, Charsets.UTF_8)
            if (!staged.renameTo(dest)) {
                staged.copyTo(dest, overwrite = true)
                staged.delete()
            }
        } catch (e: Exception) {
            runCatching { staged.delete() }
            throw e
        }
    }

    fun normalizeConfigToJson(rawText: String): String {
        val trimmed = rawText.trim()
        require(trimmed.isNotEmpty()) { "插件配置内容为空" }

        val directJson = info.loveyu.mfca.util.parseStrictJsonOrNull(trimmed)
        if (directJson is JSONObject || directJson is JSONArray) {
            return trimmed
        }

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

    private fun pluginRootDir(context: Context, pluginName: String): File {
        require(pluginName != "." && pluginName != ".." && SAFE_PLUGIN_NAME_REGEX.matches(pluginName)) {
            "非法插件名: $pluginName"
        }
        return File(context.filesDir, "plugins/$pluginName")
    }

    private fun configSourceMarkerFile(context: Context, pluginName: String): File =
        pluginRootDir(context, pluginName).resolve(".config_source_url")
}

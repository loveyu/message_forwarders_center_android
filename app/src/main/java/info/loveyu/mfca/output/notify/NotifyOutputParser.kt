package info.loveyu.mfca.output.notify

import info.loveyu.mfca.config.models.NotifyOptions
import info.loveyu.mfca.queue.QueueItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * 通知模板展开与选项解析辅助，拆分以控制 [NotifyOutput] 文件规模。
 */
internal object NotifyOutputParser {
    private val TEMPLATE_REGEX = Regex("\\{(\\w+(?:\\.[\\w.]+)?|date:[^}]+)\\}")

    fun expandTemplate(
        template: String,
        item: QueueItem,
        channelId: String,
        outputName: String,
        nextSeq: () -> Int,
    ): String {
        val dataStr = String(item.data, Charsets.UTF_8)
        val sdfCache = mutableMapOf<String, SimpleDateFormat>()

        return template.replace(TEMPLATE_REGEX) { match ->
            val key = match.groupValues[1]
            when {
                key == "channel" -> channelId
                key == "name" -> outputName
                key == "seq" -> (nextSeq() % 1000).toString()
                key == "timestamp" -> (System.currentTimeMillis() / 1000).toString()
                key == "unix" -> System.currentTimeMillis().toString()
                key.startsWith("date:") -> {
                    val format = key.removePrefix("date:")
                    sdfCache.getOrPut(format) { SimpleDateFormat(format, Locale.ROOT) }
                        .format(Date())
                }
                key == "data" -> dataStr
                key.startsWith("data.") -> extractJsonPath(dataStr, key.removePrefix("data."))
                key.startsWith("meta.") -> item.metadata[key.removePrefix("meta.")] ?: ""
                else -> match.value
            }
        }
    }

    private fun extractJsonPath(jsonStr: String, path: String): String {
        return try {
            if (!jsonStr.startsWith("{")) return ""
            val json = JSONObject(jsonStr)
            val parts = path.split(".")
            var current: Any = json
            for (part in parts) {
                current =
                    when (current) {
                        is JSONObject -> current.opt(part) ?: return ""
                        is String -> JSONObject(current).opt(part) ?: return ""
                        else -> return ""
                    }
            }
            when (current) {
                is String -> current
                is Number -> current.toString()
                is Boolean -> current.toString()
                else -> current.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun parseNotifyOptions(item: QueueItem, configOptions: Map<String, Any>?): NotifyOptions {
        val options = NotifyOptions()

        item.metadata["notify_title"]?.let { options.title = it }
        item.metadata["notify_icon"]?.let { options.icon = it }
        item.metadata["notify_fixed_icon"]?.let { options.fixedIcon = it }
        item.metadata["notify_popup"]?.let { options.popup = it.toBoolean() }
        item.metadata["notify_persistent"]?.let { options.persistent = it.toBoolean() }
        item.metadata["notify_tag"]?.let { options.tag = it }
        item.metadata["notify_group"]?.let { options.group = it }
        item.metadata["notify_id"]?.let { options.id = it }

        try {
            val dataStr = item.text
            if (dataStr.startsWith("{")) {
                val json = JSONObject(dataStr)
                fun optNonNullString(key: String): String? =
                    if (!json.has(key) || json.isNull(key)) null else json.optString(key, "").takeIf { it.isNotEmpty() }
                fun optNonNullBoolean(key: String): Boolean? =
                    if (!json.has(key) || json.isNull(key)) {
                        null
                    } else {
                        when (val v = json.opt(key)) {
                            is Boolean -> v
                            is String -> v.toBooleanStrictOrNull()
                            else -> null
                        }
                    }
                if (options.title == null) options.title = optNonNullString("title")
                if (options.message == null) options.message = optNonNullString("message")
                if (options.icon == null) options.icon = optNonNullString("icon")
                if (options.fixedIcon == null) options.fixedIcon = optNonNullString("fixedIcon")
                if (options.tag == null) options.tag = optNonNullString("notifyTag")
                if (options.group == null) options.group = optNonNullString("notifyGroup")
                if (options.id == null) options.id = optNonNullString("notifyId")
                if (options.popup == null) options.popup = optNonNullBoolean("notifyPopup")
                if (options.persistent == null) options.persistent = optNonNullBoolean("notifyPersistent")
            }
        } catch (_: Exception) {
        }

        configOptions?.let { cfg ->
            if (options.title == null) cfg["title"]?.toString()?.let { options.title = it }
            if (options.icon == null) cfg["icon"]?.toString()?.let { options.icon = it }
            if (options.fixedIcon == null) cfg["fixedIcon"]?.toString()?.let { options.fixedIcon = it }
            if (options.popup == null) cfg["popup"]?.let { options.popup = it as? Boolean ?: it.toString().toBoolean() }
            if (options.persistent == null) cfg["persistent"]?.let { options.persistent = it as? Boolean ?: it.toString().toBoolean() }
            if (options.tag == null) cfg["tag"]?.toString()?.let { options.tag = it }
            if (options.group == null) cfg["group"]?.toString()?.let { options.group = it }
            if (options.id == null) cfg["id"]?.toString()?.let { options.id = it }
        }

        return options
    }
}

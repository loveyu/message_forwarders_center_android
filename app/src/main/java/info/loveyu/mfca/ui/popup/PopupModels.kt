package info.loveyu.mfca.ui.popup

import org.json.JSONArray
import org.json.JSONObject

/**
 * 通用弹窗内容模式。
 */
enum class PopupMode {
    CARD,
    HTML,
    URL,
    ;

    companion object {
        fun fromString(raw: String?): PopupMode =
            when (raw?.lowercase()) {
                "html" -> HTML
                "url" -> URL
                else -> CARD
            }
    }
}

/**
 * 卡片弹窗中的键值对信息行。
 */
data class PopupField(
    val key: String,
    val value: String,
)

/**
 * 卡片弹窗中的输入框定义。
 */
data class PopupInput(
    val id: String,
    val label: String,
    val placeholder: String = "",
    val defaultValue: String = "",
    val password: Boolean = false,
)

/**
 * 卡片弹窗中的动作按钮定义。
 */
data class PopupAction(
    val id: String,
    val label: String,
    val primary: Boolean = false,
)

/**
 * 通用弹窗请求。
 */
data class PopupRequest(
    val requestId: String,
    val mode: PopupMode,
    val title: String = "",
    val message: String = "",
    val fields: List<PopupField> = emptyList(),
    val inputs: List<PopupInput> = emptyList(),
    val actions: List<PopupAction> = emptyList(),
    val html: String? = null,
    val url: String? = null,
    val networkHandle: Long? = null,
    val dismissible: Boolean = true,
    val waitForResult: Boolean = false,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val tag: String? = null,
) {
    /** 将请求序列化为 JSON 字符串，便于 Intent 跨进程传递及通知兜底。 */
    fun toJsonString(): String =
        JSONObject()
            .apply {
                put("requestId", requestId)
                put("mode", mode.name.lowercase())
                put("title", title)
                put("message", message)
                put(
                    "fields",
                    JSONArray().apply {
                        fields.forEach {
                            put(JSONObject().put("key", it.key).put("value", it.value))
                        }
                    },
                )
                put(
                    "inputs",
                    JSONArray().apply {
                        inputs.forEach {
                            put(
                                JSONObject()
                                    .put("id", it.id)
                                    .put("label", it.label)
                                    .put("placeholder", it.placeholder)
                                    .put("defaultValue", it.defaultValue)
                                    .put("password", it.password),
                            )
                        }
                    },
                )
                put(
                    "actions",
                    JSONArray().apply {
                        actions.forEach {
                            put(
                                JSONObject()
                                    .put("id", it.id)
                                    .put("label", it.label)
                                    .put("primary", it.primary),
                            )
                        }
                    },
                )
                if (html != null) put("html", html)
                if (url != null) put("url", url)
                if (networkHandle != null) put("networkHandle", networkHandle)
                put("dismissible", dismissible)
                put("waitForResult", waitForResult)
                put("timeoutMs", timeoutMs)
                if (tag != null) put("tag", tag)
            }.toString()

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val MAX_TIMEOUT_MS = 60_000L

        fun fromJsonString(jsonStr: String): PopupRequest {
            val obj = JSONObject(jsonStr)
            return fromJsonObject(obj)
        }

        fun fromJsonObject(
            obj: JSONObject,
            defaultRequestId: String = java.util.UUID.randomUUID().toString(),
        ): PopupRequest {
            val fields = mutableListOf<PopupField>()
            obj.optJSONArray("fields")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    fields += PopupField(item.optString("key"), item.optString("value"))
                }
            }

            val inputs = mutableListOf<PopupInput>()
            obj.optJSONArray("inputs")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    inputs +=
                        PopupInput(
                            id = item.optString("id"),
                            label = item.optString("label"),
                            placeholder = item.optString("placeholder"),
                            defaultValue = item.optString("defaultValue"),
                            password = item.optBoolean("password", false),
                        )
                }
            }

            val actions = mutableListOf<PopupAction>()
            obj.optJSONArray("actions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    actions +=
                        PopupAction(
                            id = item.optString("id"),
                            label = item.optString("label"),
                            primary = item.optBoolean("primary", false) || item.optString("style") == "primary",
                        )
                }
            }

            val networkHandle =
                if (obj.has("networkHandle") && !obj.isNull("networkHandle")) {
                    obj.optLong("networkHandle")
                } else {
                    null
                }

            return PopupRequest(
                requestId = obj.optString("requestId").takeIf { it.isNotBlank() } ?: defaultRequestId,
                mode = PopupMode.fromString(obj.optString("mode")),
                title = obj.optString("title"),
                message = obj.optString("message"),
                fields = fields,
                inputs = inputs,
                actions = actions,
                html = obj.optString("html").takeIf { obj.has("html") && !obj.isNull("html") },
                url = obj.optString("url").takeIf { obj.has("url") && !obj.isNull("url") },
                networkHandle = networkHandle,
                dismissible = obj.optBoolean("dismissible", true),
                waitForResult = obj.optBoolean("waitForResult", false),
                timeoutMs = obj.optLong("timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(1_000L, MAX_TIMEOUT_MS),
                tag = obj.optString("tag").takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * 弹窗交互结果。
 */
data class PopupResult(
    val requestId: String,
    val actionId: String? = null,
    val inputs: Map<String, String> = emptyMap(),
    val data: String? = null,
    val dismissed: Boolean = false,
    val timedOut: Boolean = false,
    val shown: Boolean = true,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("requestId", requestId)
            if (actionId != null) put("actionId", actionId)
            if (inputs.isNotEmpty()) put("inputs", JSONObject(inputs))
            if (data != null) put("data", data)
            put("dismissed", dismissed)
            put("timedOut", timedOut)
            put("shown", shown)
        }

    fun toJsonString(): String = toJsonObject().toString()

    companion object {
        fun fromJsonString(jsonStr: String): PopupResult {
            val obj = JSONObject(jsonStr)
            val inputs = mutableMapOf<String, String>()
            obj.optJSONObject("inputs")?.let { inObj ->
                val keys = inObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    inputs[k] = inObj.optString(k)
                }
            }
            return PopupResult(
                requestId = obj.optString("requestId"),
                actionId = obj.optString("actionId").takeIf { obj.has("actionId") && !obj.isNull("actionId") },
                inputs = inputs,
                data = obj.optString("data").takeIf { obj.has("data") && !obj.isNull("data") },
                dismissed = obj.optBoolean("dismissed", false),
                timedOut = obj.optBoolean("timedOut", false),
                shown = obj.optBoolean("shown", true),
            )
        }
    }
}

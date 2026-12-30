package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.clipboard.detectContentType
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：剪贴板历史查询与调试操作处理器。
 *
 * 支持按关键词/类型/置顶筛选查询记录，以及置顶、取消置顶、删除与测试记录注入，
 * 便于远程联调与免模拟点击 UI 验收。
 */
internal class DebugApiClipboardHandlers(private val context: Context) {

    private val clipboardDb by lazy { ClipboardHistoryDbHelper.getInstance(context) }

    companion object {
        private const val DEFAULT_LIMIT = 50
        private const val MAX_LIMIT = 200
        private const val MAX_API_CONTENT_PREVIEW = 64 * 1024

        internal val ALLOWED_TYPES = setOf("text", "json", "yaml", "markdown", "html")

        internal fun parseContentType(raw: String?): String? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrEmpty() || normalized == "all") return ""
            return if (normalized in ALLOWED_TYPES) normalized else null
        }

        private fun parseIds(obj: JSONObject): List<Long> {
            val ids = linkedSetOf<Long>()
            val single = obj.optLong("id", 0L)
            if (single > 0L) ids.add(single)
            obj.optJSONArray("ids")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val v = arr.optLong(i, 0L)
                    if (v > 0L) ids.add(v)
                }
            }
            return ids.toList()
        }
    }

    // ── 查询剪贴板历史 ──

    fun handleListHistory(query: Map<String, String>): ApiResult {
        val parsedType =
            parseContentType(query["contentType"] ?: query["type"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 contentType（可选: ${ALLOWED_TYPES.joinToString("/")}）",
                )
        val contentType = parsedType.takeIf { it.isNotEmpty() }
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }
        val pinnedOnly = query["pinned"]?.trim()?.lowercase() == "true"
        val includeFull = query["includeFullContent"]?.trim()?.lowercase() == "true"
        val limit = (query["limit"]?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val offset = (query["offset"]?.trim()?.toIntOrNull() ?: 0).coerceAtLeast(0)

        val total = clipboardDb.count()
        val matched = clipboardDb.count(keyword = keyword, contentType = contentType, pinnedOnly = pinnedOnly)
        val records =
            clipboardDb.query(
                keyword = keyword,
                contentType = contentType,
                pinnedOnly = pinnedOnly,
                limit = limit,
                offset = offset,
                previewOnly = !includeFull,
                maxContentChars = if (includeFull) MAX_API_CONTENT_PREVIEW else null,
            )
        val typeCounts = clipboardDb.countByContentType()
        val pinnedCount = clipboardDb.countPinned()

        val data =
            JSONObject().apply {
                put("total", total)
                put("matched", matched)
                put("pinnedCount", pinnedCount)
                put("limit", limit)
                put("offset", offset)
                put(
                    "typeCounts",
                    JSONObject().apply {
                        typeCounts.forEach { (k, v) -> put(k, v) }
                    },
                )
                put("items", JSONArray(records.map { it.toJson() }))
            }
        return ApiResult.ok(data)
    }

    // ── 剪贴板写操作（置顶 / 删除 / 注入测试记录） ──

    fun handleAction(body: String): ApiResult {
        val obj =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
        val action =
            obj.optNavString("action")?.lowercase()
                ?: return ApiResult.error(Status.BAD_REQUEST, "缺少 action 参数（可选: pin/unpin/delete/add）")

        return when (action) {
            "pin",
            "unpin" -> {
                val id = obj.optLong("id", 0L)
                if (id <= 0L) return ApiResult.error(Status.BAD_REQUEST, "缺少有效的 id 参数")
                val pinned = action == "pin"
                val ok = clipboardDb.updatePinned(id, pinned)
                if (!ok) return ApiResult.error(Status.NOT_FOUND, "未找到 id=$id 对应的剪贴板记录")
                ApiResult.ok(JSONObject().apply { put("id", id); put("pinned", pinned) })
            }
            "delete" -> {
                val ids = parseIds(obj)
                if (ids.isEmpty()) return ApiResult.error(Status.BAD_REQUEST, "缺少有效的 id 或 ids 参数")
                val deleted = clipboardDb.deleteByIds(ids)
                ApiResult.ok(JSONObject().apply { put("deletedCount", deleted) })
            }
            "add" -> {
                val content = obj.optString("content", "")
                if (content.isEmpty()) return ApiResult.error(Status.BAD_REQUEST, "缺少非空 content 参数")
                if (content.length > ClipboardHistoryDbHelper.MAX_CONTENT_CHARS) {
                    return ApiResult.error(
                        Status.BAD_REQUEST,
                        "content 超过最大允许长度 (${ClipboardHistoryDbHelper.MAX_CONTENT_CHARS} 字符)",
                    )
                }
                val rawType = obj.optNavString("contentType")
                val contentType =
                    if (rawType == null) {
                        detectContentType(content)
                    } else {
                        parseContentType(rawType)?.takeIf { it.isNotEmpty() }
                            ?: return ApiResult.error(
                                Status.BAD_REQUEST,
                                "不支持的 contentType: $rawType（可选: ${ALLOWED_TYPES.joinToString("/")}）",
                            )
                    }
                val id = clipboardDb.insertOrUpdate(content, contentType)
                val record = clipboardDb.queryById(id)
                ApiResult.ok(
                    JSONObject().apply {
                        put("id", id)
                        put("contentType", record?.contentType ?: contentType)
                    },
                )
            }
            else ->
                ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 action: $action（可选: pin/unpin/delete/add）",
                )
        }
    }

    private fun ClipboardRecord.toJson(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("contentHash", contentHash)
            val truncated = content.length > MAX_API_CONTENT_PREVIEW || contentLength > content.length
            put("content", if (content.length > MAX_API_CONTENT_PREVIEW) content.take(MAX_API_CONTENT_PREVIEW) else content)
            if (truncated) put("contentTruncated", true)
            put("contentLength", contentLength)
            put("contentType", contentType)
            put("pinned", pinned)
            put("pinnedAt", pinnedAt ?: JSONObject.NULL)
            put("notificationPinned", notificationPinned)
            put("notificationId", notificationId ?: JSONObject.NULL)
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
        }
}

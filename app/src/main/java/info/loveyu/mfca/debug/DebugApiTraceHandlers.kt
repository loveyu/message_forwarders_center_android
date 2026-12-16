package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：实时规则调用链（SQLite 持久化）查询、详情与删除处理器。
 */
internal class DebugApiTraceHandlers(private val context: Context) {

    private val traceDb: RuleTraceDbHelper
        get() = RuleTraceRecorder.getDb(context)

    companion object {
        private val ALLOWED_STATUSES = RuleTraceRecord.ALL_STATUSES.toSet()

        internal fun parseStatus(raw: String?): String? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrEmpty()) return ""
            return if (normalized in ALLOWED_STATUSES) normalized else null
        }
    }

    // ── 列表查询 ──

    fun handleListTraces(query: Map<String, String>): ApiResult {
        val timeRange =
            DebugApiNotificationHandlers.parseTimeRange(query["timeRange"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 timeRange: ${query["timeRange"]}（可选: all/today/week/month）",
                )
        val parsedStatus =
            parseStatus(query["status"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 status: ${query["status"]}（可选: ${RuleTraceRecord.ALL_STATUSES.joinToString("/")}）",
                )
        val status = parsedStatus.takeIf { it.isNotEmpty() }
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }
        val source = query["source"]?.trim()?.takeIf { it.isNotEmpty() }
        val ruleName = query["ruleName"]?.trim()?.takeIf { it.isNotEmpty() }
        val outputName = query["outputName"]?.trim()?.takeIf { it.isNotEmpty() }
        val limit = DebugApiNotificationHandlers.parseLimit(query["limit"])
        val offset = DebugApiNotificationHandlers.parseOffset(query["offset"])

        val db = traceDb
        val total = db.count()
        val matched =
            db.count(
                keyword = keyword,
                source = source,
                ruleName = ruleName,
                outputName = outputName,
                status = status,
                timeRange = timeRange,
            )
        val records =
            db.query(
                keyword = keyword,
                source = source,
                ruleName = ruleName,
                outputName = outputName,
                status = status,
                timeRange = timeRange,
                limit = limit,
                offset = offset,
            )
        val statusMap =
            db.countByStatus(
                keyword = keyword,
                source = source,
                ruleName = ruleName,
                outputName = outputName,
                timeRange = timeRange,
            )
        val filters = db.getDistinctFilters()

        val statusCounts =
            JSONObject().apply {
                RuleTraceRecord.ALL_STATUSES.forEach { key -> put(key, statusMap[key] ?: 0) }
            }

        val data =
            JSONObject().apply {
                put("total", total)
                put("matched", matched)
                put("limit", limit)
                put("offset", offset)
                put("captureEnabled", RuleTraceRecorder.captureEnabled)
                put("captureActive", RuleTraceRecorder.isCaptureActive())
                put("maxRecords", RuleTraceRecorder.maxRecords)
                put("statusCounts", statusCounts)
                put(
                    "filters",
                    JSONObject().apply {
                        put("sources", JSONArray(filters.sources))
                        put("rules", JSONArray(filters.rules))
                        put("outputs", JSONArray(filters.outputs))
                    },
                )
                put("items", JSONArray(records.map { it.toSummaryJson() }))
            }
        return ApiResult.ok(data)
    }

    // ── 单条详情 ──

    fun handleGetTraceDetail(query: Map<String, String>): ApiResult {
        val id = query["id"]?.trim()?.toLongOrNull()
        val traceId = query["traceId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (id == null && traceId == null) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少 id 或 traceId 参数")
        }
        val db = traceDb
        val record =
            when {
                id != null && id > 0L -> db.getById(id)
                traceId != null -> db.getByTraceId(traceId)
                else -> null
            } ?: return ApiResult.error(Status.NOT_FOUND, "未找到对应的调用链记录")

        val detailObj =
            try {
                JSONObject(record.detailJson ?: "{}")
            } catch (_: Exception) {
                JSONObject()
            }

        val data =
            record.toSummaryJson().apply {
                put("detail", detailObj)
            }
        return ApiResult.ok(data)
    }

    // ── 删除与清空 ──

    fun handleDeleteTraces(body: String): ApiResult {
        val obj =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
        val mode = obj.optString("mode", "").trim().lowercase()
        val db = traceDb

        if (mode == "all") {
            val deleted = db.deleteAll()
            return ApiResult.ok(
                JSONObject().apply {
                    put("mode", "all")
                    put("deletedCount", deleted)
                },
            )
        }

        if (mode == "filtered") {
            val timeRange =
                DebugApiNotificationHandlers.parseTimeRange(obj.optString("timeRange", ""))
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 timeRange: ${obj.optString("timeRange")}（可选: all/today/week/month）",
                    )
            val parsedStatus =
                parseStatus(obj.optString("status", ""))
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 status: ${obj.optString("status")}",
                    )
            val status = parsedStatus.takeIf { it.isNotEmpty() }
            val keyword = obj.optString("q", "").trim().takeIf { it.isNotEmpty() }
            val source = obj.optString("source", "").trim().takeIf { it.isNotEmpty() }
            val ruleName = obj.optString("ruleName", "").trim().takeIf { it.isNotEmpty() }
            val outputName = obj.optString("outputName", "").trim().takeIf { it.isNotEmpty() }
            val deleted =
                db.deleteFiltered(
                    keyword = keyword,
                    source = source,
                    ruleName = ruleName,
                    outputName = outputName,
                    status = status,
                    timeRange = timeRange,
                )
            return ApiResult.ok(
                JSONObject().apply {
                    put("mode", "filtered")
                    put("deletedCount", deleted)
                },
            )
        }

        val ids = DebugApiNotificationHandlers.parseIds(obj)
        if (ids.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "请求体缺少 id / ids，或请指定 mode=filtered/all")
        }
        val deleted = db.deleteByIds(ids)
        return ApiResult.ok(
            JSONObject().apply {
                put("mode", "ids")
                put("deletedCount", deleted)
            },
        )
    }
}

private fun RuleTraceRecord.toSummaryJson(): JSONObject =
    JSONObject().apply {
        put("id", id)
        put("traceId", traceId)
        put("createdAt", createdAt)
        put("elapsedMs", elapsedMs)
        put("source", source)
        put("triggerType", triggerType)
        put("status", status)
        put("ruleNames", JSONArray(ruleNames))
        put("outputNames", JSONArray(outputNames))
        put("summary", summary)
        put("inputSize", inputSize)
        put("inputPreview", inputPreview)
    }

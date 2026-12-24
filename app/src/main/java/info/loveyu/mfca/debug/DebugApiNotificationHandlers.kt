package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.notification.CapturedNotificationDbHelper
import info.loveyu.mfca.notification.CapturedNotificationRecord
import info.loveyu.mfca.notification.NotifyHistoryDbHelper
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.notification.TimeRange
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：推送通知历史与系统捕获通知查询及删除处理器。
 */
internal class DebugApiNotificationHandlers(private val context: Context) {

    private val historyDb by lazy { NotifyHistoryDbHelper.getInstance(context) }
    private val capturedDb by lazy { CapturedNotificationDbHelper.getInstance(context) }

    companion object {
        private const val DEFAULT_LIMIT = 50
        private const val MAX_LIMIT = 200

        private val ALLOWED_CAPTURED_STATUSES =
            setOf(
                CapturedNotificationRecord.STATUS_FORWARDED,
                CapturedNotificationRecord.STATUS_IGNORED,
                CapturedNotificationRecord.STATUS_DEDUPED,
                CapturedNotificationRecord.STATUS_DROPPED,
            )

        internal fun parseTimeRange(raw: String?): TimeRange? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrEmpty() || normalized == "all") return TimeRange.ALL
            return when (normalized) {
                "today" -> TimeRange.TODAY
                "week" -> TimeRange.WEEK
                "month" -> TimeRange.MONTH
                else -> null
            }
        }

        internal fun parseCapturedStatus(raw: String?): String? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrEmpty()) return ""
            return if (normalized in ALLOWED_CAPTURED_STATUSES) normalized else null
        }

        internal fun parseIds(obj: JSONObject): List<Long> {
            val ids = linkedSetOf<Long>()
            val single = obj.optLong("id", 0L)
            if (single > 0L) ids.add(single)
            obj.optJSONArray("ids")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val value = arr.optLong(i, 0L)
                    if (value > 0L) ids.add(value)
                }
            }
            return ids.toList()
        }

        internal fun parseLimit(raw: String?): Int =
            (raw?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        internal fun parseOffset(raw: String?): Int =
            (raw?.trim()?.toIntOrNull() ?: 0).coerceAtLeast(0)
    }

    // ── 推送通知历史 ──

    fun handleListNotifyHistory(query: Map<String, String>): ApiResult {
        val timeRange =
            parseTimeRange(query["timeRange"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 timeRange: ${query["timeRange"]}（可选: all/today/week/month）",
                )
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }
        val sourceRule = query["sourceRule"]?.trim()?.takeIf { it.isNotEmpty() }
        val outputName = query["outputName"]?.trim()?.takeIf { it.isNotEmpty() }
        val limit = parseLimit(query["limit"])
        val offset = parseOffset(query["offset"])
        val includeRawData = query["includeRawData"]?.trim()?.lowercase() != "false"

        val total = historyDb.count()
        val matched =
            historyDb.count(
                keyword = keyword,
                sourceRule = sourceRule,
                outputName = outputName,
                timeRange = timeRange,
            )
        val records =
            historyDb.query(
                keyword = keyword,
                sourceRule = sourceRule,
                outputName = outputName,
                timeRange = timeRange,
                limit = limit,
                offset = offset,
                includeRawData = includeRawData,
            )
        val sourceRules = historyDb.getDistinctSourceRules()
        val outputNames = historyDb.getDistinctOutputNames()

        val data =
            JSONObject().apply {
                put("total", total)
                put("matched", matched)
                put("limit", limit)
                put("offset", offset)
                put(
                    "filters",
                    JSONObject().apply {
                        put("sourceRules", JSONArray(sourceRules))
                        put("outputNames", JSONArray(outputNames))
                    },
                )
                put("items", JSONArray(records.map { it.toJson() }))
            }
        return ApiResult.ok(data)
    }

    fun handleDeleteNotifyHistory(body: String): ApiResult {
        val obj =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
        val mode = obj.optNullableString("mode")?.lowercase().orEmpty()
        if (mode == "filtered") {
            val rawRange = obj.optNullableString("timeRange")
            val timeRange =
                parseTimeRange(rawRange)
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 timeRange: $rawRange（可选: all/today/week/month）",
                    )
            val keyword = obj.optNullableString("q")
            val sourceRule = obj.optNullableString("sourceRule")
            val outputName = obj.optNullableString("outputName")
            val deleted =
                historyDb.deleteFiltered(
                    keyword = keyword,
                    sourceRule = sourceRule,
                    outputName = outputName,
                    timeRange = timeRange,
                )
            return ApiResult.ok(
                JSONObject().apply {
                    put("mode", "filtered")
                    put("deletedCount", deleted)
                },
            )
        }

        val ids = parseIds(obj)
        if (ids.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "请求体缺少 id / ids，或请指定 mode=filtered")
        }
        val deleted = historyDb.deleteByIds(ids)
        return ApiResult.ok(
            JSONObject().apply {
                put("mode", "ids")
                put("deletedCount", deleted)
            },
        )
    }

    // ── 系统捕获通知 ──

    fun handleListCapturedNotifications(query: Map<String, String>): ApiResult {
        val timeRange =
            parseTimeRange(query["timeRange"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 timeRange: ${query["timeRange"]}（可选: all/today/week/month）",
                )
        val parsedStatus =
            parseCapturedStatus(query["status"])
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 status: ${query["status"]}（可选: forwarded/ignored/deduped/dropped）",
                )
        val status = parsedStatus.takeIf { it.isNotEmpty() }
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }
        val packageName = query["packageName"]?.trim()?.takeIf { it.isNotEmpty() }
        val limit = parseLimit(query["limit"])
        val offset = parseOffset(query["offset"])

        val total = capturedDb.count()
        val matched =
            capturedDb.count(
                keyword = keyword,
                status = status,
                packageName = packageName,
                timeRange = timeRange,
            )
        val records =
            capturedDb.query(
                keyword = keyword,
                status = status,
                packageName = packageName,
                timeRange = timeRange,
                limit = limit,
                offset = offset,
            )
        val statusMap =
            capturedDb.countByStatus(
                keyword = keyword,
                packageName = packageName,
                timeRange = timeRange,
            )
        val apps = capturedDb.getDistinctApps()

        val statusCounts =
            JSONObject().apply {
                ALLOWED_CAPTURED_STATUSES.forEach { key -> put(key, statusMap[key] ?: 0) }
            }
        val appsArr =
            JSONArray(
                apps.map { (pkg, appName) ->
                    JSONObject().apply {
                        put("packageName", pkg)
                        put("appName", appName)
                    }
                },
            )

        val data =
            JSONObject().apply {
                put("total", total)
                put("matched", matched)
                put("limit", limit)
                put("offset", offset)
                put(
                    "hasNotificationAccess",
                    NotificationCaptureService.isNotificationAccessEnabled(context),
                )
                put("listenerConnected", NotificationCaptureService.isConnected)
                put("statusCounts", statusCounts)
                put("filters", JSONObject().apply { put("apps", appsArr) })
                put("items", JSONArray(records.map { it.toJson() }))
            }
        return ApiResult.ok(data)
    }

    fun handleDeleteCapturedNotifications(body: String): ApiResult {
        val obj =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
        val mode = obj.optNullableString("mode")?.lowercase().orEmpty()
        if (mode == "filtered") {
            val rawRange = obj.optNullableString("timeRange")
            val timeRange =
                parseTimeRange(rawRange)
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 timeRange: $rawRange（可选: all/today/week/month）",
                    )
            val rawStatus = obj.optNullableString("status")
            val parsedStatus =
                parseCapturedStatus(rawStatus)
                    ?: return ApiResult.error(
                        Status.BAD_REQUEST,
                        "不支持的 status: $rawStatus（可选: forwarded/ignored/deduped/dropped）",
                    )
            val status = parsedStatus.takeIf { it.isNotEmpty() }
            val keyword = obj.optNullableString("q")
            val packageName = obj.optNullableString("packageName")
            val deleted =
                capturedDb.deleteFiltered(
                    keyword = keyword,
                    status = status,
                    packageName = packageName,
                    timeRange = timeRange,
                )
            return ApiResult.ok(
                JSONObject().apply {
                    put("mode", "filtered")
                    put("deletedCount", deleted)
                },
            )
        }

        val ids = parseIds(obj)
        if (ids.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "请求体缺少 id / ids，或请指定 mode=filtered")
        }
        val deleted = capturedDb.deleteByIds(ids)
        return ApiResult.ok(
            JSONObject().apply {
                put("mode", "ids")
                put("deletedCount", deleted)
            },
        )
    }
}

private const val MAX_API_RAW_DATA_PREVIEW = 64 * 1024

private fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

private fun NotifyRecord.toJson(): JSONObject =
    JSONObject().apply {
        val safeRaw =
            rawData?.let { raw ->
                if (raw.length > MAX_API_RAW_DATA_PREVIEW) {
                    raw.take(MAX_API_RAW_DATA_PREVIEW) + "\n...(truncated)"
                } else {
                    raw
                }
            }
        put("id", id)
        put("notifyId", notifyId)
        put("title", title)
        put("content", content)
        put("rawData", safeRaw ?: JSONObject.NULL)
        put("outputName", outputName)
        put("channel", channel)
        put("tag", tag ?: JSONObject.NULL)
        put("group", group ?: JSONObject.NULL)
        put("iconUrl", iconUrl ?: JSONObject.NULL)
        put("sourceRule", sourceRule ?: JSONObject.NULL)
        put("sourceInput", sourceInput ?: JSONObject.NULL)
        put("popup", popup)
        put("persistent", persistent)
        put("createdAt", createdAt)
    }

private fun CapturedNotificationRecord.toJson(): JSONObject =
    JSONObject().apply {
        put("id", id)
        put("uniqueId", uniqueId)
        put("notifyId", notifyId)
        put("packageName", packageName)
        put("appName", appName)
        put("title", title)
        put("content", content)
        put("iconMd5", iconMd5 ?: JSONObject.NULL)
        put("status", status)
        put("postTime", postTime)
    }

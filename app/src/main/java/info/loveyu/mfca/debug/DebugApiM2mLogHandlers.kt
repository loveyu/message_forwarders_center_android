package info.loveyu.mfca.debug

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.models.LogSource
import info.loveyu.mfca.m2m.process.M2mProcessManager
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：m2m 与 Bridge 进程日志读取与清空处理器。
 */
internal class DebugApiM2mLogHandlers {
    companion object {
        private const val MAX_TAIL_BYTES = 512L * 1024L
        private const val DEFAULT_LIMIT = 300
        private const val MAX_LIMIT = 1_000

        private fun parseSource(raw: String?): LogSource? =
            when (raw?.trim()?.lowercase()) {
                null,
                "",
                "m2m" -> LogSource.M2M
                "bridge" -> LogSource.BRIDGE
                else -> null
            }

        private fun getLogFiles(source: LogSource): Pair<File, File>? =
            when (source) {
                LogSource.M2M -> M2mProcessManager.getLastLogFiles()
                LogSource.BRIDGE -> M2mBridgeProcessManager.getLastLogFiles()
            }

        private fun isRunning(source: LogSource): Boolean =
            when (source) {
                LogSource.M2M -> M2mProcessManager.isRunning()
                LogSource.BRIDGE -> M2mBridgeProcessManager.isRunning()
            }

        private fun readTailLines(file: File, maxBytes: Long = MAX_TAIL_BYTES): List<String> {
            if (!file.exists()) return emptyList()
            return runCatching {
                    RandomAccessFile(file, "r").use { raf ->
                        val len = raf.length()
                        if (len <= 0L) return@use emptyList()
                        val start = (len - maxBytes).coerceAtLeast(0L)
                        val buf = ByteArray((len - start).toInt())
                        raf.seek(start)
                        raf.readFully(buf)
                        val text = String(buf, Charsets.UTF_8)
                        val all = text.lines()
                        val cleaned = if (start > 0L && all.size > 1) all.drop(1) else all
                        cleaned.filter { it.isNotBlank() }
                    }
                }
                .getOrDefault(emptyList())
        }
    }

    fun handleGetLogs(query: Map<String, String>): ApiResult {
        val source =
            parseSource(query["source"])
                ?: return ApiResult.error(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "source 参数仅支持 m2m 或 bridge",
                )
        val onlyStderr = query["onlyStderr"]?.trim()?.equals("true", ignoreCase = true) == true
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val limit = (query["limit"]?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val sinceMeta = query["sinceMeta"]?.trim()?.takeIf { it.isNotEmpty() }

        val logFiles = getLogFiles(source)
        val running = isRunning(source)
        val stdoutSize = logFiles?.first?.length()?.coerceAtLeast(0L) ?: 0L
        val stderrSize = logFiles?.second?.length()?.coerceAtLeast(0L) ?: 0L
        val stdoutModifiedMs = logFiles?.first?.lastModified() ?: 0L
        val stderrModifiedMs = logFiles?.second?.lastModified() ?: 0L
        val metaKey =
            "$stdoutModifiedMs:$stdoutSize:$stderrModifiedMs:$stderrSize:$onlyStderr:${keyword.orEmpty()}:$limit"

        if (sinceMeta != null && sinceMeta == metaKey) {
            return ApiResult.ok(
                JSONObject().apply {
                    put("source", source.name.lowercase())
                    put("label", source.label)
                    put("running", running)
                    put("hasEverStarted", logFiles != null)
                    put("stdoutSize", stdoutSize)
                    put("stderrSize", stderrSize)
                    put("stdoutModifiedMs", stdoutModifiedMs)
                    put("stderrModifiedMs", stderrModifiedMs)
                    put("metaKey", metaKey)
                    put("notModified", true)
                    put("items", JSONArray())
                },
            )
        }

        val items = JSONArray()
        var totalCount = 0
        var stderrCount = 0

        if (logFiles != null) {
            val (stdoutFile, stderrFile) = logFiles
            val stdoutLines = readTailLines(stdoutFile)
            val stderrLines = readTailLines(stderrFile)
            totalCount = stdoutLines.size + stderrLines.size
            stderrCount = stderrLines.size

            val filtered = mutableListOf<Pair<String, Boolean>>()
            if (!onlyStderr) {
                stdoutLines.forEach { line ->
                    if (keyword == null || line.lowercase().contains(keyword)) {
                        filtered += line to false
                    }
                }
            }
            stderrLines.forEach { line ->
                if (keyword == null || line.lowercase().contains(keyword)) {
                    filtered += line to true
                }
            }

            val sliced = if (filtered.size > limit) filtered.takeLast(limit) else filtered
            sliced.forEach { (text, isStderr) ->
                items.put(JSONObject().put("text", text).put("isStderr", isStderr))
            }
        }

        return ApiResult.ok(
            JSONObject().apply {
                put("source", source.name.lowercase())
                put("label", source.label)
                put("running", running)
                put("hasEverStarted", logFiles != null)
                put("stdoutSize", stdoutSize)
                put("stderrSize", stderrSize)
                put("stdoutModifiedMs", stdoutModifiedMs)
                put("stderrModifiedMs", stderrModifiedMs)
                put("metaKey", metaKey)
                put("notModified", false)
                put("totalCount", totalCount)
                put("stderrCount", stderrCount)
                put("items", items)
            },
        )
    }

    fun handleClearLogs(body: String): ApiResult {
        val rawSource =
            try {
                if (body.isBlank()) null else JSONObject(body.trim()).optString("source", "")
            } catch (_: Exception) {
                return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体 JSON 无效")
            }
        val source =
            parseSource(rawSource)
                ?: return ApiResult.error(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "source 参数仅支持 m2m 或 bridge",
                )
        val logFiles = getLogFiles(source)
        if (logFiles != null) {
            runCatching {
                logFiles.first.writeText("")
                logFiles.second.writeText("")
            }.onFailure { e ->
                return ApiResult.error(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR,
                    "清空日志失败: ${e.message}",
                )
            }
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("source", source.name.lowercase())
                put("cleared", true)
            },
        )
    }
}

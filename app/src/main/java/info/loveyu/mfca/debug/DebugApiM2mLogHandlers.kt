package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.input.Udp2RawInput
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.SensitiveRedactor
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：m2m、Bridge、Syncthing 与 udp2raw 进程日志读取与清空处理器。
 */
internal class DebugApiM2mLogHandlers(
    private val context: Context,
) {
    private enum class ProcessLogSource(val key: String, val label: String) {
        M2M("m2m", "m2m"),
        BRIDGE("bridge", "Bridge"),
        SYNCTHING("syncthing", "Syncthing"),
        UDP2RAW("udp2raw", "udp2raw"),
    }

    companion object {
        private const val MAX_TAIL_BYTES = 512L * 1024L
        private const val DEFAULT_LIMIT = 300
        private const val MAX_LIMIT = 1_000

        private fun parseSource(raw: String?): ProcessLogSource? =
            when (raw?.trim()?.lowercase()) {
                null,
                "",
                "m2m" -> ProcessLogSource.M2M
                "bridge" -> ProcessLogSource.BRIDGE
                "syncthing" -> ProcessLogSource.SYNCTHING
                "udp2raw" -> ProcessLogSource.UDP2RAW
                else -> null
            }

        private fun sanitizeUdp2RawDirName(name: String): String =
            SensitiveRedactor.sanitizeSafeFileName(name)

        private fun readTailLines(file: File, maxBytes: Long = MAX_TAIL_BYTES): List<String> {
            if (!file.exists() || !file.isFile) return emptyList()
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

        private fun truncateFile(file: File) {
            if (file.exists() && file.isFile) {
                FileOutputStream(file, false).close()
            }
        }
    }

    fun handleGetLogs(query: Map<String, String>): ApiResult {
        val source =
            parseSource(query["source"])
                ?: return ApiResult.error(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "source 参数仅支持 m2m、bridge、syncthing 或 udp2raw",
                )
        val onlyStderr = query["onlyStderr"]?.trim()?.equals("true", ignoreCase = true) == true
        val keyword = query["q"]?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val limit = (query["limit"]?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val sinceMeta = query["sinceMeta"]?.trim()?.takeIf { it.isNotEmpty() }
        val requestedName = query["name"]?.trim()?.takeIf { it.isNotEmpty() }

        return when (source) {
            ProcessLogSource.M2M,
            ProcessLogSource.BRIDGE -> handleDualStreamSource(source, onlyStderr, keyword, limit, sinceMeta)
            ProcessLogSource.SYNCTHING -> handleSyncthingLogs(onlyStderr, keyword, limit, sinceMeta)
            ProcessLogSource.UDP2RAW -> handleUdp2RawLogs(requestedName, keyword, limit, sinceMeta)
        }
    }

    fun handleClearLogs(body: String): ApiResult {
        val json =
            try {
                if (body.isBlank()) JSONObject() else JSONObject(body.trim())
            } catch (_: Exception) {
                return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体 JSON 无效")
            }
        val source =
            parseSource(json.optString("source", ""))
                ?: return ApiResult.error(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "source 参数仅支持 m2m、bridge、syncthing 或 udp2raw",
                )
        val requestedName = json.optString("name", "").trim().takeIf { it.isNotEmpty() }

        val clearResult =
            runCatching {
                when (source) {
                    ProcessLogSource.M2M -> {
                        M2mProcessManager.getLastLogFiles()?.let { (out, err) ->
                            truncateFile(out)
                            truncateFile(err)
                        }
                    }
                    ProcessLogSource.BRIDGE -> {
                        M2mBridgeProcessManager.getLastLogFiles()?.let { (out, err) ->
                            truncateFile(out)
                            truncateFile(err)
                        }
                    }
                    ProcessLogSource.SYNCTHING -> truncateFile(SyncthingPaths.logFile(context))
                    ProcessLogSource.UDP2RAW -> {
                        val instances = listUdp2RawInstances(requestedName)
                        val selected = requestedName ?: instances.firstOrNull()
                        if (!selected.isNullOrBlank()) {
                            resolveUdp2RawLogFile(selected)?.let { truncateFile(it) }
                        }
                    }
                }
            }

        clearResult.onFailure { e ->
            return ApiResult.error(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "清空日志失败: ${e.message}",
            )
        }

        return ApiResult.ok(
            JSONObject().apply {
                put("source", source.key)
                put("cleared", true)
            },
        )
    }

    private fun handleDualStreamSource(
        source: ProcessLogSource,
        onlyStderr: Boolean,
        keyword: String?,
        limit: Int,
        sinceMeta: String?,
    ): ApiResult {
        val logFiles =
            if (source == ProcessLogSource.M2M) {
                M2mProcessManager.getLastLogFiles()
            } else {
                M2mBridgeProcessManager.getLastLogFiles()
            }
        val running =
            if (source == ProcessLogSource.M2M) {
                M2mProcessManager.isRunning()
            } else {
                M2mBridgeProcessManager.isRunning()
            }
        val stdoutSize = logFiles?.first?.length()?.coerceAtLeast(0L) ?: 0L
        val stderrSize = logFiles?.second?.length()?.coerceAtLeast(0L) ?: 0L
        val stdoutModifiedMs = logFiles?.first?.lastModified() ?: 0L
        val stderrModifiedMs = logFiles?.second?.lastModified() ?: 0L
        val metaKey =
            "${source.key}:$stdoutModifiedMs:$stdoutSize:$stderrModifiedMs:$stderrSize:$onlyStderr:${keyword.orEmpty()}:$limit"

        if (sinceMeta != null && sinceMeta == metaKey) {
            return buildNotModifiedResult(
                source = source,
                running = running,
                hasEverStarted = logFiles != null,
                stdoutSize = stdoutSize,
                stderrSize = stderrSize,
                stdoutModifiedMs = stdoutModifiedMs,
                stderrModifiedMs = stderrModifiedMs,
                metaKey = metaKey,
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
                items.put(
                    JSONObject()
                        .put("text", info.loveyu.mfca.util.SensitiveRedactor.redactText(text))
                        .put("isStderr", isStderr),
                )
            }
        }

        return ApiResult.ok(
            JSONObject().apply {
                put("source", source.key)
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

    private fun handleSyncthingLogs(
        onlyStderr: Boolean,
        keyword: String?,
        limit: Int,
        sinceMeta: String?,
    ): ApiResult {
        val (running, loaded) = SyncthingPluginManager.getLightweightRuntimeState(context)
        val logFile = SyncthingPaths.logFile(context)
        val exists = logFile.exists() && logFile.isFile
        val size = if (exists) logFile.length().coerceAtLeast(0L) else 0L
        val modMs = if (exists) logFile.lastModified() else 0L
        val hasEverStarted = exists || loaded || running
        val metaKey = "syncthing:$modMs:$size:$onlyStderr:${keyword.orEmpty()}:$limit"

        if (sinceMeta != null && sinceMeta == metaKey) {
            return buildNotModifiedResult(
                source = ProcessLogSource.SYNCTHING,
                running = running,
                hasEverStarted = hasEverStarted,
                stdoutSize = size,
                stderrSize = 0L,
                stdoutModifiedMs = modMs,
                stderrModifiedMs = 0L,
                metaKey = metaKey,
            )
        }

        val allLines = if (exists) readTailLines(logFile) else emptyList()
        var stderrCount = 0
        val filtered = mutableListOf<Pair<String, Boolean>>()
        for (line in allLines) {
            val isErr = line.contains(" ERR ") || line.contains(" WRN ") || line.contains(" FTL ")
            if (isErr) stderrCount++
            if (onlyStderr && !isErr) continue
            if (keyword != null && !line.lowercase().contains(keyword)) continue
            filtered += line to isErr
        }

        val sliced = if (filtered.size > limit) filtered.takeLast(limit) else filtered
        val items =
            JSONArray().apply {
                sliced.forEach { (text, isStderr) ->
                    put(
                        JSONObject()
                            .put("text", info.loveyu.mfca.util.SensitiveRedactor.redactText(text))
                            .put("isStderr", isStderr),
                    )
                }
            }

        return ApiResult.ok(
            JSONObject().apply {
                put("source", ProcessLogSource.SYNCTHING.key)
                put("label", ProcessLogSource.SYNCTHING.label)
                put("running", running)
                put("hasEverStarted", hasEverStarted)
                put("stdoutSize", size)
                put("stderrSize", 0L)
                put("stdoutModifiedMs", modMs)
                put("stderrModifiedMs", 0L)
                put("metaKey", metaKey)
                put("notModified", false)
                put("totalCount", allLines.size)
                put("stderrCount", stderrCount)
                put("items", items)
            },
        )
    }

    private fun handleUdp2RawLogs(
        requestedName: String?,
        keyword: String?,
        limit: Int,
        sinceMeta: String?,
    ): ApiResult {
        val instances = listUdp2RawInstances(requestedName)
        val activeInstance =
            requestedName?.takeIf { it in instances } ?: instances.firstOrNull().orEmpty()
        val activeFile =
            if (activeInstance.isNotEmpty()) {
                resolveUdp2RawLogFile(activeInstance)?.takeIf { it.exists() && it.isFile }
            } else {
                null
            }
        val exists = activeFile != null
        val size = activeFile?.length()?.coerceAtLeast(0L) ?: 0L
        val modMs = activeFile?.lastModified() ?: 0L
        val running = activeInstance.isNotEmpty() && Udp2RawInput.isInstanceRunning(activeInstance)
        val instancesKey = instances.joinToString(",")
        val metaKey = "udp2raw:$activeInstance:$instancesKey:$modMs:$size:${keyword.orEmpty()}:$limit"

        if (sinceMeta != null && sinceMeta == metaKey) {
            return ApiResult.ok(
                JSONObject().apply {
                    put("source", ProcessLogSource.UDP2RAW.key)
                    put("label", ProcessLogSource.UDP2RAW.label)
                    put("running", running)
                    put("hasEverStarted", exists)
                    put("stdoutSize", size)
                    put("stderrSize", 0L)
                    put("stdoutModifiedMs", modMs)
                    put("stderrModifiedMs", 0L)
                    put("metaKey", metaKey)
                    put("notModified", true)
                    put("instances", JSONArray(instances))
                    put("activeInstance", activeInstance)
                    put("items", JSONArray())
                },
            )
        }

        val allLines = if (activeFile != null) readTailLines(activeFile) else emptyList()
        val filtered =
            if (keyword == null) {
                allLines
            } else {
                allLines.filter { it.lowercase().contains(keyword) }
            }
        val sliced = if (filtered.size > limit) filtered.takeLast(limit) else filtered
        val items =
            JSONArray().apply {
                sliced.forEach { text ->
                    put(
                        JSONObject()
                            .put("text", info.loveyu.mfca.util.SensitiveRedactor.redactText(text))
                            .put("isStderr", false),
                    )
                }
            }

        return ApiResult.ok(
            JSONObject().apply {
                put("source", ProcessLogSource.UDP2RAW.key)
                put("label", ProcessLogSource.UDP2RAW.label)
                put("running", running)
                put("hasEverStarted", exists)
                put("stdoutSize", size)
                put("stderrSize", 0L)
                put("stdoutModifiedMs", modMs)
                put("stderrModifiedMs", 0L)
                put("metaKey", metaKey)
                put("notModified", false)
                put("totalCount", allLines.size)
                put("stderrCount", 0)
                put("instances", JSONArray(instances))
                put("activeInstance", activeInstance)
                put("items", items)
            },
        )
    }

    private fun listUdp2RawInstances(requestedName: String?): List<String> {
        val names = linkedSetOf<String>()
        ForwardService.currentConfig?.inputs?.udp2raw.orEmpty().forEach { cfg ->
            cfg.name.trim().takeIf { it.isNotEmpty() }?.let { names.add(it) }
        }
        val runtimeDir = File(context.filesDir, "udp2raw/runtime")
        runtimeDir.listFiles()?.forEach { child ->
            if (child.isDirectory && File(child, "udp2raw.log").isFile) {
                // 避免与已有配置名仅因字符清洗而重复
                val dirName = child.name
                if (names.none { sanitizeUdp2RawDirName(it) == dirName }) {
                    names.add(dirName)
                }
            }
        }
        if (!requestedName.isNullOrBlank() && resolveUdp2RawLogFile(requestedName) != null) {
            names.add(requestedName)
        }
        return names.toList()
    }

    private fun resolveUdp2RawLogFile(name: String): File? {
        Udp2RawInput.getLogFile(name)?.let { return it }
        val runtimeDir = File(context.filesDir, "udp2raw/runtime")
        val sanitized = sanitizeUdp2RawDirName(name)
        if (sanitized.isBlank() || sanitized == "." || sanitized == "..") return null
        return DebugApiLogFileHandlers.resolveSafeFileUnderRoot(runtimeDir, "$sanitized/udp2raw.log")
    }

    private fun buildNotModifiedResult(
        source: ProcessLogSource,
        running: Boolean,
        hasEverStarted: Boolean,
        stdoutSize: Long,
        stderrSize: Long,
        stdoutModifiedMs: Long,
        stderrModifiedMs: Long,
        metaKey: String,
    ): ApiResult =
        ApiResult.ok(
            JSONObject().apply {
                put("source", source.key)
                put("label", source.label)
                put("running", running)
                put("hasEverStarted", hasEverStarted)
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

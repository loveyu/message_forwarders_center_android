package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.input.Udp2RawInput
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 远程调试 API：本地日志文件列表、UTF-8 对齐分块滚动读取、清空与删除处理器。
 */
internal class DebugApiLogFileHandlers(
    private val context: Context,
) {
    companion object {
        private const val DEFAULT_CHUNK_BYTES = 32 * 1024
        private const val MIN_CHUNK_BYTES = 1024
        private const val MAX_CHUNK_BYTES = 256 * 1024
        private const val MAX_SCAN_FILES = 300

        /**
         * 从指定字节区间读取文本块，并在非文件首尾边界对齐 UTF-8 字符起点/终点，避免中文乱码。
         */
        internal fun readFileChunk(
            file: File,
            direction: String,
            offsetParam: Long?,
            limitBytes: Int,
        ): LogFileChunk {
            val safeLimit = limitBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
            val fileSize = file.length().coerceAtLeast(0L)
            if (fileSize == 0L) {
                return LogFileChunk(0L, 0L, 0L, false, false, "")
            }

            val rawStart: Long
            val rawEnd: Long
            when (direction.lowercase()) {
                "forward" -> {
                    val base = (offsetParam ?: 0L).coerceIn(0L, fileSize)
                    rawStart = base
                    rawEnd = (base + safeLimit).coerceAtMost(fileSize)
                }
                "backward" -> {
                    val base = (offsetParam ?: fileSize).coerceIn(0L, fileSize)
                    rawEnd = base
                    rawStart = (base - safeLimit).coerceAtLeast(0L)
                }
                else -> {
                    rawEnd = fileSize
                    rawStart = (fileSize - safeLimit).coerceAtLeast(0L)
                }
            }

            val length = (rawEnd - rawStart).toInt().coerceAtLeast(0)
            if (length == 0) {
                return LogFileChunk(fileSize, rawStart, rawEnd, rawStart > 0L, rawEnd < fileSize, "")
            }

            val buf = ByteArray(length)
            val actualRead =
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(rawStart)
                    var total = 0
                    while (total < length) {
                        val n = raf.read(buf, total, length - total)
                        if (n <= 0) break
                        total += n
                    }
                    total
                }

            var trimLeft = 0
            if (rawStart > 0L) {
                while (trimLeft < actualRead && trimLeft < 4 && (buf[trimLeft].toInt() and 0xC0) == 0x80) {
                    trimLeft++
                }
            }

            var trimRight = actualRead
            if (rawStart + actualRead < fileSize && trimRight > trimLeft) {
                var idx = trimRight - 1
                var inspected = 0
                while (idx >= trimLeft && inspected < 4) {
                    val b = buf[idx].toInt() and 0xFF
                    if ((b and 0xC0) != 0x80) {
                        val expectedLen =
                            when {
                                (b and 0x80) == 0 -> 1
                                (b and 0xE0) == 0xC0 -> 2
                                (b and 0xF0) == 0xE0 -> 3
                                (b and 0xF8) == 0xF0 -> 4
                                else -> 1
                            }
                        if (trimRight - idx < expectedLen) {
                            trimRight = idx
                        }
                        break
                    }
                    idx--
                    inspected++
                }
            }

            val finalStart = rawStart + trimLeft
            val finalEnd = rawStart + trimRight
            val content =
                if (trimRight > trimLeft) {
                    String(buf, trimLeft, trimRight - trimLeft, Charsets.UTF_8)
                } else {
                    ""
                }

            return LogFileChunk(
                fileSize = fileSize,
                startOffset = finalStart,
                endOffset = finalEnd,
                hasMoreBefore = finalStart > 0L,
                hasMoreAfter = finalEnd < fileSize,
                content = content,
            )
        }

        /**
         * 校验目标路径在白名单根目录内部，阻止 `..` 路径穿越或软链逃逸。
         */
        internal fun resolveSafeFileUnderRoot(rootDir: File, relativePath: String): File? {
            if (relativePath.isBlank() || relativePath.contains('\u0000') || relativePath.contains('\\')) {
                return null
            }
            val segments = relativePath.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null
            return try {
                val rootCanon = rootDir.canonicalFile
                val targetCanon = File(rootCanon, segments.joinToString(File.separator)).canonicalFile
                val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
                if (targetCanon.path.startsWith(rootPrefix) && targetCanon.isFile) targetCanon else null
            } catch (_: Exception) {
                null
            }
        }
        /**
         * 校验单文件白名单项，严格限定仅匹配允许的单个目标文件名，防止访问同级敏感文件（如密钥/配置）。
         */
        internal fun resolveSafeSingleFile(allowedFile: File, relativePath: String): File? {
            if (relativePath != allowedFile.name) return null
            return try {
                val canon = allowedFile.canonicalFile
                if (canon.isFile) canon else null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 过滤分组内允许暴露的日志文件：VPN 诊断导出目录包含代理配置 YAML，不得作为日志文件暴露。
         */
        internal fun isAllowedLogFileInGroup(group: String, relativePath: String): Boolean {
            if (group != "vpn_debug") return true
            val lower = relativePath.lowercase()
            return lower.endsWith(".log") || lower.endsWith(".txt")
        }
    }

    internal data class LogFileChunk(
        val fileSize: Long,
        val startOffset: Long,
        val endOffset: Long,
        val hasMoreBefore: Boolean,
        val hasMoreAfter: Boolean,
        val content: String,
    )

    private data class LogRoot(
        val group: String,
        val label: String,
        val dir: File,
    )

    private data class SingleLogFile(
        val group: String,
        val label: String,
        val file: File,
    )

    fun handleListLogFiles(): ApiResult {
        LogManager.flushNow()
        OutputManager.flushAllFileOutputs()

        val activeLogPath = LogManager.getActiveLogFile()?.canonicalPath
        val activeNativePaths = collectActiveNativeLogPaths()
        val syncthingRunning = SyncthingPluginManager.getLightweightRuntimeState(context).first
        val roots = collectLogRoots()
        val items = mutableListOf<JSONObject>()
        var totalSize = 0L

        for (entry in collectSingleLogFiles()) {
            val f =
                try {
                    entry.file.canonicalFile
                } catch (_: Exception) {
                    continue
                }
            if (!f.exists() || !f.isFile) continue
            val size = f.length().coerceAtLeast(0L)
            totalSize += size
            items +=
                JSONObject().apply {
                    put("id", "${entry.group}:${f.name}")
                    put("group", entry.group)
                    put("groupLabel", entry.label)
                    put("name", f.name)
                    put("relativePath", f.name)
                    put("sizeBytes", size)
                    put("lastModifiedMs", f.lastModified())
                    put("isActive", entry.group == "syncthing_logs" && syncthingRunning)
                }
        }

        for (root in roots) {
            if (!root.dir.exists() || !root.dir.isDirectory) continue
            val rootCanon =
                try {
                    root.dir.canonicalFile
                } catch (_: Exception) {
                    continue
                }
            val files = mutableListOf<File>()
            collectFilesRecursive(rootCanon, files, MAX_SCAN_FILES - items.size)
            for (f in files) {
                val rel = f.relativeTo(rootCanon).path.replace(File.separatorChar, '/')
                if (!isAllowedLogFileInGroup(root.group, rel)) continue
                val size = f.length().coerceAtLeast(0L)
                totalSize += size
                val canon = f.canonicalPath
                val isActive =
                    (activeLogPath != null && canon == activeLogPath) || canon in activeNativePaths
                items +=
                    JSONObject().apply {
                        put("id", "${root.group}:$rel")
                        put("group", root.group)
                        put("groupLabel", root.label)
                        put("name", f.name)
                        put("relativePath", rel)
                        put("sizeBytes", size)
                        put("lastModifiedMs", f.lastModified())
                        put("isActive", isActive)
                    }
            }
        }

        items.sortByDescending { it.optLong("lastModifiedMs") }
        val filesArr = JSONArray().apply { items.forEach { put(it) } }
        return ApiResult.ok(
            JSONObject().apply {
                put("fileLoggingEnabled", LogManager.isFileLoggingEnabled())
                put("activeLogFile", LogManager.getActiveLogFile()?.name ?: JSONObject.NULL)
                put("totalCount", items.size)
                put("totalSizeBytes", totalSize)
                put("files", filesArr)
            },
        )
    }

    fun handleReadLogFileContent(query: Map<String, String>): ApiResult {
        val id = query["id"]?.trim()
        if (id.isNullOrEmpty()) {
            return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "缺少 id 参数")
        }
        LogManager.flushNow()
        OutputManager.flushAllFileOutputs()

        val resolved =
            resolveAllowedLogFile(id)
                ?: return ApiResult.error(NanoHTTPD.Response.Status.NOT_FOUND, "日志文件不存在或不在允许范围内: $id")

        val direction = query["direction"]?.trim().takeIf { !it.isNullOrEmpty() } ?: "tail"
        val offset = query["offset"]?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
        val limit = query["limit"]?.trim()?.toIntOrNull() ?: DEFAULT_CHUNK_BYTES

        val chunk = readFileChunk(resolved.second, direction, offset, limit)
        return ApiResult.ok(
            JSONObject().apply {
                put("id", id)
                put("group", resolved.first.group)
                put("groupLabel", resolved.first.label)
                put("name", resolved.second.name)
                put("fileSize", chunk.fileSize)
                put("startOffset", chunk.startOffset)
                put("endOffset", chunk.endOffset)
                put("hasMoreBefore", chunk.hasMoreBefore)
                put("hasMoreAfter", chunk.hasMoreAfter)
                put("content", chunk.content)
            },
        )
    }

    fun handleClearLogFile(body: String): ApiResult {
        val id = parseIdFromBody(body)
            ?: return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体缺少 id")
        val resolved =
            resolveAllowedLogFile(id)
                ?: return ApiResult.error(NanoHTTPD.Response.Status.NOT_FOUND, "日志文件不存在或不在允许范围内: $id")
        val file = resolved.second
        val activeCanon = LogManager.getActiveLogFile()?.canonicalPath

        val cleared =
            if (activeCanon != null && file.canonicalPath == activeCanon) {
                LogManager.clearActiveLogFile()
            } else {
                OutputManager.flushAllFileOutputs()
                try {
                    FileOutputStream(file, false).close()
                    true
                } catch (e: Exception) {
                    return ApiResult.error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "清空失败: ${e.message}")
                }
            }

        if (!cleared) {
            return ApiResult.error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "清空日志文件失败")
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("id", id)
                put("cleared", true)
                put("fileSize", file.length())
            },
        )
    }

    fun handleDeleteLogFile(body: String): ApiResult {
        val ids = parseIdsFromBody(body)
        if (ids.isEmpty()) {
            return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体缺少 id 或 ids")
        }
        OutputManager.flushAllFileOutputs()
        val deleted = JSONArray()
        val failed = JSONArray()
        val activeCanon = LogManager.getActiveLogFile()?.canonicalPath
        val activeNativePaths = collectActiveNativeLogPaths()

        for (id in ids) {
            val resolved = resolveAllowedLogFile(id)
            if (resolved == null) {
                failed.put(JSONObject().put("id", id).put("error", "文件不存在或不在允许范围内"))
                continue
            }
            val file = resolved.second
            if (file.canonicalPath in activeNativePaths) {
                failed.put(JSONObject().put("id", id).put("error", "文件正被运行中的进程写入，请改用「清空」"))
                continue
            }
            val ok =
                if (activeCanon != null && file.canonicalPath == activeCanon) {
                    LogManager.deleteActiveLogFile()
                } else {
                    file.delete()
                }
            if (ok) deleted.put(id) else failed.put(JSONObject().put("id", id).put("error", "删除失败"))
        }

        return ApiResult.ok(
            JSONObject().apply {
                put("deleted", deleted)
                put("deletedCount", deleted.length())
                put("failed", failed)
            },
        )
    }

    private fun collectLogRoots(): List<LogRoot> {
        val roots = mutableListOf<LogRoot>()
        val seenPaths = hashSetOf<String>()

        fun addRoot(group: String, label: String, dir: File?) {
            if (dir == null) return
            val key =
                try {
                    dir.canonicalPath
                } catch (_: Exception) {
                    dir.absolutePath
                }
            if (seenPaths.add(key)) roots += LogRoot(group, label, dir)
        }

        addRoot("app_logs", "应用日志", File(context.cacheDir, "logs"))
        context.getExternalFilesDir(null)?.let { ext ->
            addRoot("ext_logs", "扩展日志", File(ext, "logs"))
            addRoot("vpn_debug", "VPN 调试日志", File(ext, "vpn_debug"))
        }
        addRoot("vpn_logs", "VPN 缓存日志", File(context.cacheDir, "vpn"))
        addRoot("udp2raw_logs", "udp2raw 日志", File(context.filesDir, "udp2raw/runtime"))

        ForwardService.currentConfig?.outputs?.internal?.forEach { out ->
            if (out.type == InternalOutputType.file && !out.basePath.isNullOrBlank()) {
                try {
                    val dir = StoragePathResolver.resolveFile(context, out.basePath)
                    addRoot("output_${out.name}", "输出文件 (${out.name})", dir)
                } catch (_: Exception) {
                }
            }
        }
        return roots
    }

    private fun collectSingleLogFiles(): List<SingleLogFile> =
        listOf(
            // Syncthing 目录同级存放 .api_key 与 home/key.pem，仅白名单暴露单个 syncthing.log
            SingleLogFile("syncthing_logs", "Syncthing 日志", SyncthingPaths.logFile(context)),
        )

    private fun resolveAllowedLogFile(id: String): Pair<LogRoot, File>? {
        val sep = id.indexOf(':')
        if (sep <= 0 || sep >= id.length - 1) return null
        val group = id.substring(0, sep)
        val rel = id.substring(sep + 1)
        collectSingleLogFiles().firstOrNull { it.group == group }?.let { entry ->
            val target = resolveSafeSingleFile(entry.file, rel) ?: return null
            val parent = target.parentFile ?: entry.file.parentFile ?: return null
            return LogRoot(entry.group, entry.label, parent) to target
        }
        val root = collectLogRoots().firstOrNull { it.group == group } ?: return null
        if (!isAllowedLogFileInGroup(root.group, rel)) return null
        val target = resolveSafeFileUnderRoot(root.dir, rel) ?: return null
        return root to target
    }

    /** 收集正在被运行中原生进程持打开 FD 写入的日志路径，避免删除后导致后续日志写入孤立 inode。 */
    private fun collectActiveNativeLogPaths(): Set<String> {
        val paths = hashSetOf<String>()
        fun addFile(file: File?) {
            if (file == null) return
            runCatching { paths += file.canonicalPath }
        }
        if (M2mProcessManager.isRunning()) {
            M2mProcessManager.getLastLogFiles()?.let { (out, err) -> addFile(out); addFile(err) }
        }
        if (M2mBridgeProcessManager.isRunning()) {
            M2mBridgeProcessManager.getLastLogFiles()?.let { (out, err) -> addFile(out); addFile(err) }
        }
        Udp2RawInput.getActiveLogFiles().forEach { addFile(it) }
        if (SyncthingPluginManager.getLightweightRuntimeState(context).first) {
            addFile(SyncthingPaths.logFile(context))
        }
        return paths
    }

    private fun collectFilesRecursive(dir: File, out: MutableList<File>, maxRemaining: Int) {
        if (maxRemaining <= 0 || out.size >= maxRemaining) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (out.size >= maxRemaining) return
            if (child.isDirectory) {
                collectFilesRecursive(child, out, maxRemaining)
            } else if (child.isFile) {
                out += child
            }
        }
    }

    private fun parseIdFromBody(body: String): String? =
        try {
            JSONObject(body.trim()).optString("id", "").trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }

    private fun parseIdsFromBody(body: String): List<String> =
        try {
            val obj = JSONObject(body.trim())
            val list = mutableListOf<String>()
            obj.optString("id", "").trim().takeIf { it.isNotEmpty() }?.let { list += it }
            obj.optJSONArray("ids")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { list += it }
                }
            }
            list.distinct()
        } catch (_: Exception) {
            emptyList()
        }
}

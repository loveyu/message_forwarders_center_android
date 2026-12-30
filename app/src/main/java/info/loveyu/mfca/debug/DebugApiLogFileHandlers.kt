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

/**
 * 远程调试 API：本地日志文件列表、UTF-8 对齐分块滚动读取、清空与删除处理器。
 */
internal class DebugApiLogFileHandlers(
    private val context: Context,
) {
    companion object {
        private const val DEFAULT_CHUNK_BYTES = 32 * 1024
        private const val MAX_SCAN_FILES = 300
        private const val MAX_SCAN_DEPTH = 8

        internal fun readFileChunk(
            file: File,
            direction: String,
            offsetParam: Long?,
            limitBytes: Int,
        ): LogFileChunk = DebugApiLogFileUtils.readFileChunk(file, direction, offsetParam, limitBytes)

        internal fun resolveSafeFileUnderRoot(rootDir: File, relativePath: String): File? =
            DebugApiLogFileUtils.resolveSafeFileUnderRoot(rootDir, relativePath)

        internal fun resolveSafeSingleFile(allowedFile: File, relativePath: String): File? =
            DebugApiLogFileUtils.resolveSafeSingleFile(allowedFile, relativePath)

        internal fun isAllowedLogFileInGroup(group: String, relativePath: String): Boolean =
            DebugApiLogFileUtils.isAllowedLogFileInGroup(group, relativePath)
    }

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
                put("content", info.loveyu.mfca.util.SensitiveRedactor.redactText(chunk.content))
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

    private fun collectFilesRecursive(
        dir: File,
        out: MutableList<File>,
        maxRemaining: Int,
        depth: Int = 0,
        visitedDirs: MutableSet<String> = hashSetOf(),
    ) {
        if (maxRemaining <= 0 || out.size >= maxRemaining || depth > MAX_SCAN_DEPTH) return
        val dirCanon = runCatching { dir.canonicalPath }.getOrNull() ?: return
        if (!visitedDirs.add(dirCanon)) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (out.size >= maxRemaining) return
            if (child.isDirectory) {
                collectFilesRecursive(child, out, maxRemaining, depth + 1, visitedDirs)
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

package info.loveyu.mfca.debug

import android.content.Context
import android.os.Environment
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：白名单根目录的文件浏览、流式上传、流式下载与删除处理器。
 *
 * 仅开放三个固定根目录：
 * - `data`: 应用内部私有目录（filesDir）
 * - `cache`: 应用缓存目录（cacheDir）
 * - `sdcard`: 外部存储 `mfca` 专用目录（/sdcard/mfca）
 */
internal class DebugApiFileHandlers(
    private val context: Context,
) {
    companion object {
        private const val TAG = "DEBUG_API"
        const val MAX_UPLOAD_BYTES = 256L * 1024L * 1024L // 256 MB
        private const val COPY_BUFFER_BYTES = 32 * 1024
        private const val MIME_JSON = "application/json; charset=utf-8"

        // data 根下高敏凭据文件与 Syncthing 私有目录黑名单，禁止通过远程调试文件接口浏览、下载、上传或删除
        private val RESTRICTED_DATA_PATHS =
            setOf(
                "plugins/syncthing/.api_key",
                "plugins/syncthing/home/key.pem",
                "plugins/syncthing/home/cert.pem",
            )

        private val RESTRICTED_DATA_PREFIXES =
            listOf(
                "plugins/syncthing/home",
                "plugins/syncthing/home.bak",
                "certs",
            )

        internal fun isRestrictedFile(rootKey: String, relativePath: String): Boolean {
            if (rootKey != "data") return false
            val normalized = relativePath.trim().trim('/').replace('\\', '/').lowercase()
            if (normalized in RESTRICTED_DATA_PATHS) return true
            return RESTRICTED_DATA_PREFIXES.any { prefix ->
                normalized == prefix || normalized.startsWith("$prefix/")
            }
        }

        internal fun isRestrictedTarget(rootKey: String, rootDir: File, targetCanon: File): Boolean {
            if (rootKey != "data") return false
            val rootCanon = runCatching { rootDir.canonicalFile }.getOrNull() ?: return true
            val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
            if (!targetCanon.path.startsWith(rootPrefix)) return false
            val rel = targetCanon.path.removePrefix(rootPrefix).replace(File.separatorChar, '/')
            return isRestrictedFile(rootKey, rel)
        }

        /**
         * 校验相对路径并解析为根目录下的规范文件对象，阻止 `..` 路径穿越或软链逃逸。
         * [allowRoot] 为 true 且 [relativePath] 为空时返回根目录本身。
         */
        internal fun resolveSafePath(
            rootDir: File,
            relativePath: String,
            allowRoot: Boolean = false,
        ): File? {
            if (relativePath.contains('\u0000') || relativePath.contains('\\')) return null
            val trimmed = relativePath.trim().trim('/')
            if (trimmed.isEmpty()) {
                return if (allowRoot) rootDir.canonicalFile else null
            }
            val segments = trimmed.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null
            return try {
                val rootCanon = rootDir.canonicalFile
                val targetCanon = File(rootCanon, segments.joinToString(File.separator)).canonicalFile
                val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
                if (targetCanon.path == rootCanon.path || targetCanon.path.startsWith(rootPrefix)) {
                    targetCanon
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private data class FileRoot(
        val key: String,
        val label: String,
        val dir: File,
    )

    private fun availableRoots(): List<FileRoot> {
        return listOf(
            FileRoot(
                key = "sdcard",
                label = "sdcard://mfca",
                dir = File(Environment.getExternalStorageDirectory(), "mfca"),
            ),
            FileRoot(
                key = "data",
                label = "data:// (filesDir)",
                dir = context.filesDir,
            ),
            FileRoot(
                key = "cache",
                label = "cache:// (cacheDir)",
                dir = context.cacheDir,
            ),
        )
    }

    private fun resolveRoot(key: String?): FileRoot? {
        val target = key?.trim()?.lowercase().orEmpty().ifEmpty { "sdcard" }
        return availableRoots().firstOrNull { it.key == target }
    }

    fun handleListFiles(query: Map<String, String>): ApiResult {
        val root =
            resolveRoot(query["root"])
                ?: return ApiResult.error(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "不支持的 root 参数，可选: sdcard, data, cache",
                )
        val rawPath = query["path"].orEmpty().trim().trim('/')
        val dir =
            resolveSafePath(root.dir, rawPath, allowRoot = true)
                ?: return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "非法路径")

        if (!dir.exists()) {
            val emptyData = buildListPayload(root, rawPath, exists = false, items = JSONArray())
            return ApiResult.ok(emptyData)
        }
        if (!dir.isDirectory) {
            return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "目标路径不是目录")
        }

        val rootCanon = root.dir.canonicalFile
        val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
        val children =
            dir.listFiles()
                ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
                .orEmpty()

        val items = JSONArray()
        children.forEach { file ->
            val canonPath = runCatching { file.canonicalFile.path }.getOrNull() ?: return@forEach
            if (!canonPath.startsWith(rootPrefix)) return@forEach
            val relPath =
                canonPath
                    .removePrefix(rootPrefix)
                    .replace(File.separatorChar, '/')
            if (isRestrictedFile(root.key, relPath)) return@forEach
            items.put(
                JSONObject().apply {
                    put("name", file.name)
                    put("path", relPath)
                    put("isDirectory", file.isDirectory)
                    put("size", if (file.isFile) file.length() else 0L)
                    put("modifiedMs", file.lastModified())
                },
            )
        }

        return ApiResult.ok(buildListPayload(root, rawPath, exists = true, items = items))
    }

    private fun buildListPayload(
        root: FileRoot,
        relativePath: String,
        exists: Boolean,
        items: JSONArray,
    ): JSONObject {
        val rootsJson = JSONArray()
        availableRoots().forEach { r ->
            rootsJson.put(
                JSONObject().apply {
                    put("key", r.key)
                    put("label", r.label)
                    put("path", r.dir.absolutePath)
                },
            )
        }
        return JSONObject().apply {
            put("root", root.key)
            put("path", relativePath)
            put("absPath", if (relativePath.isEmpty()) root.dir.absolutePath else File(root.dir, relativePath).absolutePath)
            put("exists", exists)
            put("roots", rootsJson)
            put("items", items)
        }
    }

    fun handleDownloadFile(query: Map<String, String>): NanoHTTPD.Response {
        val root =
            resolveRoot(query["root"])
                ?: return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "不支持的 root 参数")
        val rawPath = query["path"].orEmpty()
        val file =
            resolveSafePath(root.dir, rawPath, allowRoot = false)
                ?: return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "非法路径")
        if (isRestrictedTarget(root.key, root.dir, file)) {
            return errorResponse(NanoHTTPD.Response.Status.FORBIDDEN, "禁止访问敏感凭据文件")
        }
        if (!file.exists() || !file.isFile) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND, "文件不存在")
        }

        val mime = DebugApiServer.guessMimeType(file.name)
        val encodedName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val inputStream =
            try {
                FileInputStream(file)
            } catch (_: FileNotFoundException) {
                return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND, "文件不存在")
            }
        // 使用已打开 FD 的真实长度，避免并发上传 renameTo 后 Content-Length 与实际流长度错配
        val openedSize = runCatching { inputStream.channel.size() }.getOrElse { file.length() }
        val response =
            NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                mime,
                inputStream,
                openedSize,
            )
        response.addHeader("Content-Disposition", "attachment; filename*=UTF-8''$encodedName")
        return response
    }

    /**
     * 流式接收原始请求体并写入目标文件。
     * 先写入同目录临时文件再原子 rename，避免原地覆写已 `dlopen` 映射的 `.so` 触发崩溃。
     */
    fun handleUploadFile(
        session: NanoHTTPD.IHTTPSession,
        query: Map<String, String>,
    ): NanoHTTPD.Response {
        val root =
            resolveRoot(query["root"])
                ?: return errorResponse(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "不支持的 root 参数",
                    closeConnection = true,
                )
        val rawPath = query["path"].orEmpty()
        val target =
            resolveSafePath(root.dir, rawPath, allowRoot = false)
                ?: return errorResponse(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "非法路径",
                    closeConnection = true,
                )
        if (isRestrictedTarget(root.key, root.dir, target)) {
            return errorResponse(
                NanoHTTPD.Response.Status.FORBIDDEN,
                "禁止覆写敏感凭据文件",
                closeConnection = true,
            )
        }
        if (target.exists() && target.isDirectory) {
            return errorResponse(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "目标路径是目录",
                closeConnection = true,
            )
        }

        val rawLength = session.headers["content-length"]?.trim()
        val transferEncoding = session.headers["transfer-encoding"]?.trim()
        if (transferEncoding?.contains("chunked", ignoreCase = true) == true) {
            return errorResponse(
                NanoHTTPD.Response.Status.LENGTH_REQUIRED,
                "暂不支持 chunked 编码，请提供 Content-Length",
                closeConnection = true,
            )
        }
        val contentLength =
            if (rawLength == null) {
                0L
            } else {
                rawLength.toLongOrNull()?.takeIf { it >= 0L }
                    ?: return errorResponse(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "无效的 Content-Length: $rawLength",
                        closeConnection = true,
                    )
            }
        if (contentLength > MAX_UPLOAD_BYTES) {
            return errorResponse(
                NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE,
                "文件大小超过上限 (${MAX_UPLOAD_BYTES / (1024 * 1024)} MB)",
                closeConnection = true,
            )
        }

        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "创建目标目录失败: ${parent.absolutePath}",
                closeConnection = true,
            )
        }

        val staged = File(parent, ".${target.name}.${System.nanoTime()}.upload.tmp")
        var written = 0L
        try {
            FileOutputStream(staged).use { out ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                val input = session.inputStream
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = input.read(buffer, 0, toRead)
                    if (n == -1) break
                    out.write(buffer, 0, n)
                    written += n
                    remaining -= n
                }
                out.flush()
            }
            if (written != contentLength) {
                throw IOException("上传数据不完整: expected=$contentLength, received=$written")
            }
            val isSo = target.name.endsWith(".so", ignoreCase = true)
            if (isSo) {
                if (!info.loveyu.mfca.plugin.PluginManager.isValidElfFile(staged)) {
                    throw IllegalArgumentException("上传的 .so 文件无效（非 ELF 格式或架构不匹配）: ${target.name}")
                }
                // 替换 .so 前自动备份旧版为 .so.bak，确保新核心不兼容时可立即回滚
                info.loveyu.mfca.plugin.PluginManager.backupExistingSharedLibrary(target)
                // Android 14+ SAFER_DYNAMIC_CODE_LOADING：在原子 rename 前即设为只读，消除可写窗口
                runCatching { staged.setWritable(false, false) }
            }
            if (!staged.renameTo(target)) {
                if (isSo) {
                    throw IOException("无法原子替换共享库: ${target.name}")
                }
                staged.copyTo(target, overwrite = true)
                staged.delete()
            }
            if (isSo) {
                runCatching { target.setWritable(false, false) }
            }
        } catch (e: IllegalArgumentException) {
            runCatching {
                staged.setWritable(true, false)
                staged.delete()
            }
            LogManager.logWarn(TAG, "文件上传校验失败 ${root.key}:$rawPath: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: "上传文件校验失败",
                closeConnection = true,
            )
        } catch (e: Exception) {
            runCatching {
                staged.setWritable(true, false)
                staged.delete()
            }
            LogManager.logError(TAG, "文件上传失败 ${root.key}:$rawPath: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "文件上传失败: ${e.message}",
                closeConnection = true,
            )
        } catch (t: Throwable) {
            runCatching {
                staged.setWritable(true, false)
                staged.delete()
            }
            throw t
        }

        LogManager.logInfo(TAG, "文件上传成功 ${root.key}:$rawPath (${written} bytes)")
        val data =
            JSONObject().apply {
                put("root", root.key)
                put("path", rawPath.trim().trim('/'))
                put("absPath", target.absolutePath)
                put("size", target.length())
                put("modifiedMs", target.lastModified())
            }
        val result = ApiResult.ok(data)
        return NanoHTTPD.newFixedLengthResponse(result.status, MIME_JSON, result.body.toString())
    }

    fun handleDeleteFile(body: String): ApiResult {
        val json =
            try {
                if (body.isBlank()) JSONObject() else JSONObject(body)
            } catch (_: Exception) {
                return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体必须是合法 JSON")
            }
        val root =
            resolveRoot(json.optString("root"))
                ?: return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "不支持的 root 参数")
        val rawPath = json.optString("path")
        val target =
            resolveSafePath(root.dir, rawPath, allowRoot = false)
                ?: return ApiResult.error(NanoHTTPD.Response.Status.BAD_REQUEST, "非法路径或禁止删除根目录")
        if (isRestrictedTarget(root.key, root.dir, target)) {
            return ApiResult.error(NanoHTTPD.Response.Status.FORBIDDEN, "禁止删除敏感凭据文件")
        }
        if (!target.exists()) {
            return ApiResult.error(NanoHTTPD.Response.Status.NOT_FOUND, "文件或目录不存在")
        }
        if (target.isDirectory && !target.list().isNullOrEmpty()) {
            return ApiResult.error(NanoHTTPD.Response.Status.CONFLICT, "目录非空，暂不支持递归删除")
        }
        val deleted = target.delete()
        if (!deleted) {
            return ApiResult.error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "删除失败")
        }
        LogManager.logInfo(TAG, "文件删除成功 ${root.key}:$rawPath")
        return ApiResult.ok(
            JSONObject().apply {
                put("root", root.key)
                put("path", rawPath.trim().trim('/'))
                put("deleted", true)
            },
        )
    }

    private fun errorResponse(
        status: NanoHTTPD.Response.Status,
        message: String,
        closeConnection: Boolean = false,
    ): NanoHTTPD.Response {
        val payload =
            JSONObject().apply {
                put("ok", false)
                put("error", message)
            }
        return NanoHTTPD.newFixedLengthResponse(status, MIME_JSON, payload.toString()).apply {
            if (closeConnection) addHeader("Connection", "close")
        }
    }
}

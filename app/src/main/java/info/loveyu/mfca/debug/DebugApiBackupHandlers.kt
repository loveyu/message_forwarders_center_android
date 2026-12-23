package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.util.LogManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * 远程调试 API：应用私有数据（shared_prefs、databases、files）流式 ZIP 导出与恢复处理器。
 *
 * 导出内容采用白名单：
 * - `shared_prefs/mfca_prefs.xml`
 * - `databases/` 下全部文件（含 `-wal` / `-shm` / `-journal`）
 * - `files/app_check_targets.json`
 * - 可选 `files/plugins/`（`includePlugins=true` 时包含）
 */
internal class DebugApiBackupHandlers(
    private val context: Context,
) {
    companion object {
        private const val TAG = "DEBUG_API"
        private const val MAX_IMPORT_BYTES = 256L * 1024L * 1024L // 256 MB
        private const val MAX_EXTRACTED_BYTES = 512L * 1024L * 1024L // 512 MB
        private const val COPY_BUFFER_BYTES = 32 * 1024
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val MIME_ZIP = "application/zip"
        // 进程级互斥锁：串行化全量导出/恢复，防止并发导入互删 WAL 或与导出交叉撕裂
        private val backupLock = java.util.concurrent.locks.ReentrantLock()

        private val ALLOWED_ROOT_DIRS = setOf("shared_prefs", "databases", "files")

        /**
         * 校验 ZIP 条目相对路径合法性并解析为目标文件（防 Zip Slip / 路径穿越）。
         * 仅允许 `shared_prefs/`、`databases/`、`files/` 下的常规相对路径。
         */
        internal fun resolveSafeRestoreTarget(dataRootDir: File, entryName: String): File? {
            if (entryName.isBlank() || entryName.contains('\u0000') || entryName.contains('\\')) {
                return null
            }
            val cleaned = entryName.trimStart('/')
            if (cleaned != entryName || cleaned.endsWith('/')) return null
            val segments = cleaned.split('/').filter { it.isNotEmpty() }
            if (segments.size < 2) return null
            if (segments[0] !in ALLOWED_ROOT_DIRS) return null
            if (segments.any { it == "." || it == ".." }) return null
            return try {
                val rootCanon = dataRootDir.canonicalFile
                val targetCanon = File(rootCanon, segments.joinToString(File.separator)).canonicalFile
                val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
                if (targetCanon.path.startsWith(rootPrefix)) targetCanon else null
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun appDataDir(): File = context.filesDir.parentFile ?: context.filesDir

    /**
     * 流式导出备份 ZIP（打包至 cacheDir 临时文件，流关闭时自动删除）。
     */
    fun handleExport(query: Map<String, String>): NanoHTTPD.Response {
        val includePlugins = query["includePlugins"].equals("true", ignoreCase = true)
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zipFileName = "mfca-backup-$ts.zip"
        val tempZip = File(context.cacheDir, "debug_export_${System.nanoTime()}.zip")

        var entryCount = 0
        backupLock.lock()
        try {
            // 导出前对主要 WAL 数据库执行 checkpoint，降低跨事务/WAL 撕裂快照概率
            checkpointAppDatabases()
            val dataDir = appDataDir()
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { zos ->
                // 1. shared_prefs/mfca_prefs.xml
                val prefsFile = File(dataDir, "shared_prefs/mfca_prefs.xml")
                if (prefsFile.isFile) {
                    addFileToZip(zos, prefsFile, "shared_prefs/mfca_prefs.xml")
                    entryCount++
                }

                // 2. databases/*
                val dbDir = File(dataDir, "databases")
                if (dbDir.isDirectory) {
                    dbDir.listFiles()
                        ?.filter { it.isFile }
                        ?.sortedBy { it.name }
                        ?.forEach { file ->
                            addFileToZip(zos, file, "databases/${file.name}")
                            entryCount++
                        }
                }

                // 3. files/app_check_targets.json
                val targetsFile = File(dataDir, "files/app_check_targets.json")
                if (targetsFile.isFile) {
                    addFileToZip(zos, targetsFile, "files/app_check_targets.json")
                    entryCount++
                }

                // 4. 可选 files/plugins/
                if (includePlugins) {
                    val pluginsDir = File(dataDir, "files/plugins")
                    if (pluginsDir.isDirectory) {
                        val rootPrefix = dataDir.canonicalFile.path.trimEnd(File.separatorChar) + File.separator
                        pluginsDir.walkTopDown()
                            .filter { it.isFile }
                            .forEach { file ->
                                val rel =
                                    file.canonicalFile.path
                                        .removePrefix(rootPrefix)
                                        .replace(File.separatorChar, '/')
                                addFileToZip(zos, file, rel)
                                entryCount++
                            }
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { tempZip.delete() }
            LogManager.logError(TAG, "导出备份失败: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "导出备份失败: ${e.message}",
            )
        } finally {
            backupLock.unlock()
        }

        LogManager.logInfo(
            TAG,
            "导出备份成功: $zipFileName entries=$entryCount size=${tempZip.length()} includePlugins=$includePlugins",
        )
        val stream =
            object : FileInputStream(tempZip) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        runCatching { tempZip.delete() }
                    }
                }
            }
        val response =
            NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                MIME_ZIP,
                stream,
                tempZip.length(),
            )
        response.addHeader("Content-Disposition", "attachment; filename=\"$zipFileName\"")
        response.addHeader("X-Backup-Entries", entryCount.toString())
        return response
    }

    /**
     * 流式接收备份 ZIP 并恢复至应用私有目录（防 Zip Slip，先收齐校验再落盘，原子 rename 覆盖）。
     */
    fun handleImport(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val rawLength = session.headers["content-length"]?.trim()
        val transferEncoding = session.headers["transfer-encoding"]?.trim()
        if (transferEncoding?.contains("chunked", ignoreCase = true) == true) {
            return errorResponse(
                NanoHTTPD.Response.Status.LENGTH_REQUIRED,
                "暂不支持 chunked 编码，请提供 Content-Length",
            ).apply { addHeader("Connection", "close") }
        }
        val contentLength =
            rawLength?.toLongOrNull()?.takeIf { it > 0L }
                ?: return errorResponse(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "无效或空的 Content-Length",
                ).apply { addHeader("Connection", "close") }
        if (contentLength > MAX_IMPORT_BYTES) {
            return errorResponse(
                NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE,
                "备份文件超过上限 (${MAX_IMPORT_BYTES / (1024 * 1024)} MB)",
            ).apply { addHeader("Connection", "close") }
        }

        if (!backupLock.tryLock()) {
            return errorResponse(
                NanoHTTPD.Response.Status.CONFLICT,
                "已有备份导出/恢复任务正在执行，请稍后重试",
            ).apply { addHeader("Connection", "close") }
        }
        val tempZip = File(context.cacheDir, "debug_import_${System.nanoTime()}.zip")
        val dataDir = appDataDir()
        var restoredCount = 0
        var restoredBytes = 0L
        var hasDatabaseEntries = false
        var hasPluginEntries = false

        try {
            // 1. 流式写入临时 ZIP
            var written = 0L
            FileOutputStream(tempZip).use { out ->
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

            // 2. 预校验所有 ZIP 条目（防 Zip Slip，避免写一半失败）
            val validEntries = mutableListOf<String>()
            ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        resolveSafeRestoreTarget(dataDir, entry.name)
                            ?: throw IllegalArgumentException("备份包包含非法路径: ${entry.name}")
                        validEntries.add(entry.name)
                        if (entry.name.startsWith("databases/")) hasDatabaseEntries = true
                        if (entry.name.startsWith("files/plugins/")) hasPluginEntries = true
                    }
                    zis.closeEntry()
                }
            }
            if (validEntries.isEmpty()) {
                throw IllegalArgumentException("备份包中没有可恢复的文件")
            }

            // 3. 覆盖数据库或配置前先停止前台转发服务，避免活写 SQLite/SharedPreferences 引发损坏或反覆写
            if (hasDatabaseEntries || validEntries.any { it.startsWith("shared_prefs/") }) {
                runCatching { info.loveyu.mfca.service.ForwardService.serviceInstance?.stopAll(preserveM2mRuntime = false) }
            }
            if (hasDatabaseEntries) {
                val dbDir = File(dataDir, "databases")
                if (dbDir.isDirectory) {
                    dbDir.listFiles()?.forEach { f ->
                        if (
                            f.isFile &&
                            (
                                f.name.endsWith("-wal") ||
                                    f.name.endsWith("-shm") ||
                                    f.name.endsWith("-journal")
                            )
                        ) {
                            runCatching { f.delete() }
                        }
                    }
                }
            }

            // 4. 逐文件写同目录临时文件后原子 rename 覆盖
            ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val target = resolveSafeRestoreTarget(dataDir, entry.name)!!
                        val parent = target.parentFile
                        if (parent != null && !parent.exists()) {
                            parent.mkdirs()
                        }
                        val staged = File(parent, ".${target.name}.${System.nanoTime()}.restore.tmp")
                        try {
                            FileOutputStream(staged).use { out ->
                                while (true) {
                                    val n = zis.read(buffer)
                                    if (n <= 0) break
                                    restoredBytes += n
                                    if (restoredBytes > MAX_EXTRACTED_BYTES) {
                                        throw PayloadTooLargeException(
                                            "解压后数据超过上限 (${MAX_EXTRACTED_BYTES / (1024 * 1024)} MB)",
                                        )
                                    }
                                    out.write(buffer, 0, n)
                                }
                                out.flush()
                            }
                            if (!staged.renameTo(target)) {
                                if (target.name.endsWith(".so", ignoreCase = true)) {
                                    throw IOException("无法原子替换共享库: ${target.name}")
                                }
                                staged.copyTo(target, overwrite = true)
                                staged.delete()
                            }
                            restoredCount++
                        } catch (e: Exception) {
                            runCatching { staged.delete() }
                            throw e
                        }
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: PayloadTooLargeException) {
            LogManager.logWarn(TAG, "恢复备份超出解压上限: ${e.message}")
            return errorResponse(NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE, e.message ?: "解压超限")
        } catch (e: IllegalArgumentException) {
            LogManager.logWarn(TAG, "恢复备份校验失败: ${e.message}")
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, e.message ?: "非法备份包")
        } catch (e: Exception) {
            LogManager.logError(TAG, "恢复备份失败: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "恢复备份失败: ${e.message}",
            )
        } finally {
            runCatching { tempZip.delete() }
            backupLock.unlock()
        }

        LogManager.logInfo(
            TAG,
            "恢复备份成功: entries=$restoredCount bytes=$restoredBytes plugins=$hasPluginEntries",
        )
        val data =
            JSONObject().apply {
                put("restoredCount", restoredCount)
                put("restoredBytes", restoredBytes)
                put("includePlugins", hasPluginEntries)
                put("restartRecommended", true)
                put("message", "数据已恢复，请重启 App 以确保 SharedPreferences 与数据库完全生效")
            }
        val result = ApiResult.ok(data)
        return NanoHTTPD.newFixedLengthResponse(result.status, MIME_JSON, result.body.toString())
    }

    private fun checkpointAppDatabases() {
        listOf(
            { info.loveyu.mfca.notification.CapturedNotificationDbHelper.getInstance(context).writableDatabase },
            { info.loveyu.mfca.notification.NotifyHistoryDbHelper.getInstance(context).writableDatabase },
            { info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.getInstance(context).writableDatabase },
        ).forEach { openDb ->
            runCatching {
                openDb().rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        }
    }

    private fun addFileToZip(zos: ZipOutputStream, file: File, entryName: String) {
        val entry = ZipEntry(entryName).apply { time = file.lastModified() }
        zos.putNextEntry(entry)
        FileInputStream(file).use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                zos.write(buffer, 0, n)
            }
        }
        zos.closeEntry()
    }

    private fun errorResponse(
        status: NanoHTTPD.Response.Status,
        message: String,
    ): NanoHTTPD.Response {
        val payload =
            JSONObject().apply {
                put("ok", false)
                put("error", message)
            }
        return NanoHTTPD.newFixedLengthResponse(status, MIME_JSON, payload.toString())
    }

    private class PayloadTooLargeException(message: String) : IOException(message)
}

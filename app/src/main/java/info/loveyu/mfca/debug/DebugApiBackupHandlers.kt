package info.loveyu.mfca.debug

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONObject
import org.w3c.dom.Element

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
        internal const val MAX_ZIP_ENTRIES = 10_000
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
            val normalizedLower = segments.joinToString("/").lowercase()
            if (
                normalizedLower.startsWith("files/plugins/syncthing/home/") ||
                normalizedLower.startsWith("files/plugins/syncthing/home.bak/")
            ) {
                return null
            }
            return try {
                val rootCanon = dataRootDir.canonicalFile
                val targetCanon = File(rootCanon, segments.joinToString(File.separator)).canonicalFile
                val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separator
                if (targetCanon.path.startsWith(rootPrefix)) targetCanon else null
            } catch (_: Exception) {
                null
            }
        }

        /** 解析 Android SharedPreferences XML 文件（`<map>`），供恢复后同步刷新进程内内存缓存。 */
        internal fun parseSharedPrefsXml(file: File): Map<String, Any?> {
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                    runCatching { isExpandEntityReferences = false }
                }
            val doc = FileInputStream(file).use { factory.newDocumentBuilder().parse(it) }
            val result = linkedMapOf<String, Any?>()
            val children = doc.documentElement?.childNodes ?: return result
            for (i in 0 until children.length) {
                val node = children.item(i) as? Element ?: continue
                val key = node.getAttribute("name").takeIf { it.isNotEmpty() } ?: continue
                when (node.tagName) {
                    "string" -> result[key] = node.textContent ?: ""
                    "int" -> node.getAttribute("value").toIntOrNull()?.let { result[key] = it }
                    "long" -> node.getAttribute("value").toLongOrNull()?.let { result[key] = it }
                    "float" -> node.getAttribute("value").toFloatOrNull()?.let { result[key] = it }
                    "boolean" -> result[key] = node.getAttribute("value").equals("true", ignoreCase = true)
                    "set" -> {
                        val set = linkedSetOf<String>()
                        val setNodes = node.childNodes
                        for (j in 0 until setNodes.length) {
                            val item = setNodes.item(j) as? Element ?: continue
                            if (item.tagName == "string") {
                                set.add(item.textContent ?: "")
                            }
                        }
                        result[key] = set
                    }
                }
            }
            return result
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
        } catch (t: Throwable) {
            runCatching { tempZip.delete() }
            throw t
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
        val stageRoot = File(context.cacheDir, "debug_restore_stage_${System.nanoTime()}")
        val dataDir = appDataDir()
        var restoredCount = 0
        var restoredBytes = 0L
        var hasDatabaseEntries = false
        var hasPluginEntries = false
        var tracePaused = false
        val restoredPrefsFiles = mutableListOf<File>()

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

            // 2. 预校验所有 ZIP 条目（防 Zip Slip 与 0 字节条目炸弹，避免写一半失败）
            val validEntries = mutableListOf<String>()
            var inspectedEntries = 0
            ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (++inspectedEntries > MAX_ZIP_ENTRIES) {
                        throw IllegalArgumentException("备份包条目数超过 $MAX_ZIP_ENTRIES 安全上限")
                    }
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

            // 3. 全量预解压并校验大小上限与 .so ELF 合法性至临时暂存目录，全部通过前不触碰线上文件
            stageRoot.mkdirs()
            val stagedEntries = mutableListOf<Triple<String, File, File>>()
            var extractedEntries = 0
            ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (++extractedEntries > MAX_ZIP_ENTRIES) {
                        throw IllegalArgumentException("备份包条目数超过 $MAX_ZIP_ENTRIES 安全上限")
                    }
                    if (!entry.isDirectory) {
                        val target = resolveSafeRestoreTarget(dataDir, entry.name)!!
                        val staged = File(stageRoot, "entry_${extractedEntries}_${target.name}")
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
                        val isSo = target.name.endsWith(".so", ignoreCase = true)
                        if (isSo && !info.loveyu.mfca.plugin.PluginManager.isValidElfFile(staged)) {
                            throw IllegalArgumentException("备份包中的共享库无效或架构不匹配: ${entry.name}")
                        }
                        stagedEntries.add(Triple(entry.name, staged, target))
                    }
                    zis.closeEntry()
                }
            }

            // 4. 全部校验通过后再停止前台转发服务并关闭所有活跃 SQLiteOpenHelper 单例（含 WAL 清理）
            if (hasDatabaseEntries || validEntries.any { it.startsWith("shared_prefs/") }) {
                runCatching { info.loveyu.mfca.service.ForwardService.serviceInstance?.stopAll(preserveM2mRuntime = false) }
            }
            if (hasDatabaseEntries) {
                tracePaused = true
                closeAppDatabasesForRestore()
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

            // 5. 逐文件写同目录临时文件后原子 rename 覆盖
            for ((entryName, stagedFile, target) in stagedEntries) {
                val parent = target.parentFile
                if (parent != null && !parent.exists()) {
                    parent.mkdirs()
                }
                val isSo = target.name.endsWith(".so", ignoreCase = true)
                val sameDirTmp = File(parent, ".${target.name}.${System.nanoTime()}.restore.tmp")
                try {
                    if (!stagedFile.renameTo(sameDirTmp)) {
                        stagedFile.copyTo(sameDirTmp, overwrite = true)
                    }
                    if (!sameDirTmp.renameTo(target)) {
                        if (isSo) {
                            throw IOException("无法原子替换共享库: ${target.name}")
                        }
                        sameDirTmp.copyTo(target, overwrite = true)
                        sameDirTmp.delete()
                    }
                    if (isSo) {
                        runCatching { target.setWritable(false, false) }
                    }
                    if (entryName.startsWith("shared_prefs/") && target.name.endsWith(".xml")) {
                        restoredPrefsFiles.add(target)
                    }
                    restoredCount++
                } catch (t: Throwable) {
                    runCatching { sameDirTmp.delete() }
                    throw t
                }
            }

            // 6. 同步刷新进程内 SharedPreferences 内存缓存，防止后续 prefs 写盘将旧内存反覆写回磁盘
            restoredPrefsFiles.forEach { prefsFile ->
                syncRestoredSharedPrefs(prefsFile)
            }
        } catch (e: PayloadTooLargeException) {
            LogManager.logWarn(TAG, "恢复备份超出解压上限: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE,
                e.message ?: "解压超限",
                closeConnection = true,
            )
        } catch (e: IllegalArgumentException) {
            LogManager.logWarn(TAG, "恢复备份校验失败: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                e.message ?: "非法备份包",
                closeConnection = true,
            )
        } catch (e: Exception) {
            LogManager.logError(TAG, "恢复备份失败: ${e.message}")
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "恢复备份失败: ${e.message}",
                closeConnection = true,
            )
        } finally {
            if (tracePaused) {
                RuleTraceRecorder.resumeAfterRestore()
            }
            runCatching { stageRoot.deleteRecursively() }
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

    private fun closeAppDatabasesForRestore() {
        RuleTraceRecorder.pauseAndCloseDb()
        runCatching { info.loveyu.mfca.notification.CapturedNotificationDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.notification.NotifyHistoryDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.util.cache.IconCacheManager.getInstance(context).closeDb() }
        runCatching { info.loveyu.mfca.pipeline.enrich.IconUploadEnricher.closeCacheDb() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun syncRestoredSharedPrefs(prefsFile: File) {
        val prefsName = prefsFile.name.removeSuffix(".xml")
        if (prefsName.isEmpty()) return
        runCatching {
            val entries = parseSharedPrefsXml(prefsFile)
            val editor = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear()
            entries.forEach { (k, v) ->
                when (v) {
                    is String -> editor.putString(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is Boolean -> editor.putBoolean(k, v)
                    is Set<*> -> editor.putStringSet(k, (v as Set<String>).toSet())
                }
            }
            editor.commit()
        }.onFailure { e ->
            LogManager.logWarn(TAG, "同步刷新 SharedPreferences($prefsName) 内存缓存失败: ${e.message}")
        }
    }

    private fun checkpointAppDatabases() {
        RuleTraceRecorder.drainPendingWrites()
        val managedHelpers =
            listOf(
                info.loveyu.mfca.notification.CapturedNotificationDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.notification.CapturedNotificationDbHelper.getInstance(context).writableDatabase },
                info.loveyu.mfca.notification.NotifyHistoryDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.notification.NotifyHistoryDbHelper.getInstance(context).writableDatabase },
                info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.getInstance(context).writableDatabase },
                RuleTraceDbHelper.DATABASE_NAME to { RuleTraceRecorder.getDb(context).writableDatabase },
            )
        val handledNames = hashSetOf<String>()
        managedHelpers.forEach { (dbName, openDb) ->
            handledNames += dbName
            runCatching {
                openDb().rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        }
        val dbDir = File(appDataDir(), "databases")
        if (dbDir.isDirectory) {
            dbDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".db") && it.name !in handledNames }
                ?.forEach { dbFile ->
                    runCatching {
                        SQLiteDatabase.openDatabase(
                            dbFile.absolutePath,
                            null,
                            SQLiteDatabase.OPEN_READWRITE,
                        ).use { db ->
                            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                        }
                    }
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

    private class PayloadTooLargeException(message: String) : IOException(message)
}

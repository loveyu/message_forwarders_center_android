package info.loveyu.mfca.syncthing

import android.content.Context
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import java.io.File
import java.io.FileOutputStream
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod

/**
 * Syncthing 数据导出与导入管理器（原生兼容 `syncthing-android` 备份 ZIP 格式）。
 *
 * 安全不变量：
 * 1. 导出、导入与索引重置前必须确认 Syncthing 服务已彻底停止（状态快照 + 端口探活 + 文件锁三重校验），
 *    绝不在运行中热拷贝或覆盖 SQLite 数据库。
 * 2. 导出默认生成标准未加密 ZIP；当用户传入非空密码时采用 AES-256 加密（与 `syncthing-android` 互通）。
 * 3. 导入前校验必需文件（`config.xml`、`cert.pem`、`key.pem`）与路径穿越，原有数据备份为 `home.bak` 后原子替换。
 */
internal object SyncthingBackupManager {
    private const val TAG = "SYNCTHING_BACKUP"
    private const val MAX_ZIP_ENTRIES = 10_000
    internal const val MAX_EXTRACT_BYTES = 512L * 1024L * 1024L
    private val REQUIRED_FILES = listOf("config.xml", "cert.pem", "key.pem")
    private val OPTIONAL_FILES = listOf("https-cert.pem", "https-key.pem")
    private val INDEX_DIRS = listOf("index-v2", "index-v0.14.0.db")

    /**
     * 导出当前 Syncthing 配置与密钥（可选含索引库、可选 AES-256 加密）。
     *
     * 调用前必须先停止 Syncthing 服务；若仍在运行则立即失败拒绝导出。
     */
    fun exportBackup(
        context: Context,
        outputPath: String = SyncthingPaths.defaultExportPath(),
        password: String? = null,
        includeIndexDb: Boolean = true,
    ): Result<SyncthingBackupExportResult> =
        runCatching {
            val appCtx = context.applicationContext
            SyncthingPluginManager.withExclusiveStoppedDataOp(appCtx) {
                exportBackupLocked(appCtx, outputPath, password, includeIndexDb)
            }
        }

    private fun exportBackupLocked(
        appCtx: Context,
        outputPath: String,
        password: String?,
        includeIndexDb: Boolean,
    ): SyncthingBackupExportResult {

            val homeDir = SyncthingPaths.homeDir(appCtx)
            for (name in REQUIRED_FILES) {
                val f = File(homeDir, name)
                require(f.exists() && f.isFile && f.length() > 0L) {
                    "无法导出：缺少核心文件 $name（请确认 Syncthing 已至少初始化一次）"
                }
            }

            val destFile =
                StoragePathResolver.resolveFile(
                    appCtx,
                    outputPath.trim().ifEmpty { SyncthingPaths.defaultExportPath() },
                    allowRawPath = true,
                )
            destFile.parentFile?.mkdirs()

            val staged = File(destFile.parentFile, ".${destFile.name}.${System.nanoTime()}.tmp")
            val encrypted = !password.isNullOrEmpty()
            var fileCount = 0
            var includedIndex = false

            return try {
                val params =
                    ZipParameters().apply {
                        compressionMethod = CompressionMethod.DEFLATE
                        compressionLevel = CompressionLevel.NORMAL
                        if (encrypted) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        } else {
                            isEncryptFiles = false
                        }
                    }

                val zip = if (encrypted) ZipFile(staged, password!!.toCharArray()) else ZipFile(staged)
                zip.use { zf ->
                    for (name in REQUIRED_FILES + OPTIONAL_FILES) {
                        val f = File(homeDir, name)
                        if (f.exists() && f.isFile) {
                            zf.addFile(f, params)
                            fileCount++
                        }
                    }
                    if (includeIndexDb) {
                        for (dirName in INDEX_DIRS) {
                            val dir = File(homeDir, dirName)
                            if (dir.exists() && dir.isDirectory) {
                                zf.addFolder(dir, params)
                                includedIndex = true
                                fileCount += dir.walkTopDown().count { it.isFile }
                            }
                        }
                    }
                }

                if (destFile.exists()) {
                    destFile.delete()
                }
                if (!staged.renameTo(destFile)) {
                    staged.copyTo(destFile, overwrite = true)
                    staged.delete()
                }

                LogManager.logInfo(
                    TAG,
                    "导出 Syncthing 备份成功: ${destFile.absolutePath} (${destFile.length() / 1024}KB, encrypted=$encrypted, indexDb=$includedIndex)",
                )
                SyncthingBackupExportResult(
                    outputPath = destFile.absolutePath,
                    sizeBytes = destFile.length(),
                    encrypted = encrypted,
                    includedIndexDb = includedIndex,
                    fileCount = fileCount,
                )
            } catch (t: Throwable) {
                runCatching { staged.delete() }
                throw t
            }
        }

    /**
     * 导入备份 ZIP（兼容 `syncthing-android` 导出包及本插件导出包，支持未加密与 AES-256 加密）。
     *
     * 调用前必须先停止 Syncthing 服务；导入后自动接管修正 `config.xml` 的 `<gui>` 配置。
     */
    fun importBackup(
        context: Context,
        sourcePath: String = SyncthingPaths.defaultImportPath(),
        password: String? = null,
        guiPort: Int = SyncthingPaths.DEFAULT_GUI_PORT,
    ): Result<SyncthingBackupImportResult> =
        runCatching {
            val appCtx = context.applicationContext
            SyncthingPluginManager.withExclusiveStoppedDataOp(appCtx) {
                importBackupLocked(appCtx, sourcePath, password, guiPort)
            }
        }

    private fun importBackupLocked(
        appCtx: Context,
        sourcePath: String,
        password: String?,
        guiPort: Int,
    ): SyncthingBackupImportResult {

            val srcFile =
                StoragePathResolver.resolveFile(
                    appCtx,
                    sourcePath.trim().ifEmpty { SyncthingPaths.defaultImportPath() },
                    allowRawPath = true,
                )
            require(srcFile.exists() && srcFile.isFile && srcFile.length() > 0L) {
                "备份文件不存在或为空: ${srcFile.absolutePath}"
            }

            val rootDir = SyncthingPaths.rootDir(appCtx)
            val stagingDir = File(rootDir, ".import_staging_${System.nanoTime()}")
            stagingDir.mkdirs()

            return try {
                val isEncrypted: Boolean
                val probeZip = ZipFile(srcFile)
                probeZip.use { zf ->
                    require(zf.isValidZipFile) { "文件不是合法的 ZIP 压缩包: ${srcFile.name}" }
                    isEncrypted = zf.isEncrypted
                    if (isEncrypted && password.isNullOrEmpty()) {
                        throw IllegalArgumentException("该备份包已加密，请输入解压密码")
                    }
                    // 校验必需文件、条目数上限、拒绝符号链接并预检声明体积（防路径穿越、Long 溢出与 ZIP 炸弹）
                    val headers = zf.fileHeaders
                    require(headers.size <= MAX_ZIP_ENTRIES) {
                        "备份包条目数超过 $MAX_ZIP_ENTRIES 安全上限"
                    }
                    val normalizedNames = mutableSetOf<String>()
                    var totalUncompressedBytes = 0L
                    for (h in headers) {
                        val ext = h.externalFileAttributes
                        val isUnixSymlink =
                            ext != null && ext.size >= 4 &&
                                ((((ext[3].toInt() and 0xFF) shl 8) or (ext[2].toInt() and 0xFF)) and 0xF000) == 0xA000
                        require(!isUnixSymlink) {
                            "备份包包含不允许的符号链接条目: ${h.fileName}"
                        }
                        val name = h.fileName.replace('\\', '/')
                        require(!name.startsWith("/") && !name.split('/').contains("..")) {
                            "备份包包含非法路径条目: $name"
                        }
                        require(h.uncompressedSize >= 0L) {
                            "备份包条目声明体积非法: $name"
                        }
                        if (h.uncompressedSize > MAX_EXTRACT_BYTES - totalUncompressedBytes) {
                            throw IllegalArgumentException("备份包解压体积超过 512MB 安全上限")
                        }
                        totalUncompressedBytes += h.uncompressedSize
                        normalizedNames.add(name.trimStart('.').trimStart('/'))
                    }
                    for (req in REQUIRED_FILES) {
                        require(req in normalizedNames) {
                            "备份包缺少必需文件 $req（请确认是 Syncthing 备份包）"
                        }
                    }
                }

                // 逐条目流式解压并按实际写入字节实时封顶，防止伪造 uncompressedSize=0 的 ZIP 炸弹绕过头部校验
                val stagingCanonical = stagingDir.canonicalPath
                val stagingPrefix = if (stagingCanonical.endsWith(File.separator)) stagingCanonical else "$stagingCanonical${File.separator}"
                val extractZip =
                    if (!password.isNullOrEmpty()) {
                        ZipFile(srcFile, password.toCharArray())
                    } else {
                        ZipFile(srcFile)
                    }
                extractZip.use { zf ->
                    extractEntriesBounded(zf, stagingDir, stagingPrefix, MAX_EXTRACT_BYTES)
                }

                // 清理旧客户端私有偏好文件及锁文件，避免干扰
                File(stagingDir, "sharedpreferences.dat").delete()
                File(stagingDir, "syncthing.lock").delete()
                File(stagingDir, "syncthing.log").delete()

                // 再次验证解压后的核心文件与接管 config.xml
                for (req in REQUIRED_FILES) {
                    val f = File(stagingDir, req)
                    require(f.exists() && f.isFile && f.length() > 0L) {
                        "解压后缺少核心文件: $req"
                    }
                }
                val newApiKey = SyncthingConfigHelper.adoptImportedConfig(File(stagingDir, "config.xml"), guiPort)
                val restoredIndexDb = INDEX_DIRS.any { File(stagingDir, it).let { d -> d.exists() && d.isDirectory } }

                // 原子备份旧 home 目录并替换
                val homeDir = SyncthingPaths.homeDir(appCtx)
                val backupDir = SyncthingPaths.homeBackupDir(appCtx)
                var backupCreated = false
                if (homeDir.exists() && homeDir.listFiles().orEmpty().isNotEmpty()) {
                    if (backupDir.exists()) backupDir.deleteRecursively()
                    check(homeDir.renameTo(backupDir)) { "无法备份现有 Syncthing 数据目录" }
                    backupCreated = true
                } else if (homeDir.exists()) {
                    homeDir.deleteRecursively()
                }

                if (!stagingDir.renameTo(homeDir)) {
                    // 回滚旧数据
                    if (backupCreated && backupDir.exists()) {
                        backupDir.renameTo(homeDir)
                    }
                    throw IllegalStateException("无法切换到导入的数据目录")
                }

                SyncthingConfigHelper.persistApiKey(appCtx, newApiKey)
                LogManager.logInfo(
                    TAG,
                    "导入 Syncthing 备份成功: ${srcFile.absolutePath} (encrypted=$isEncrypted, indexDb=$restoredIndexDb, guiPort=$guiPort)",
                )
                SyncthingBackupImportResult(
                    sourcePath = srcFile.absolutePath,
                    encrypted = isEncrypted,
                    restoredIndexDb = restoredIndexDb,
                    guiPort = guiPort,
                    backupDir = if (backupCreated) backupDir.absolutePath else null,
                )
            } catch (t: Throwable) {
                runCatching { stagingDir.deleteRecursively() }
                throw t
            }
        }

    /** 逐条目流式解压并按真实写入字节实时校验上限（含目标路径规范化防穿越）。 */
    internal fun extractEntriesBounded(
        zf: ZipFile,
        stagingDir: File,
        stagingPrefix: String,
        maxExtractBytes: Long = MAX_EXTRACT_BYTES,
    ) {
        val buf = ByteArray(16 * 1024)
        var totalWritten = 0L
        for (h in zf.fileHeaders) {
            var relName = h.fileName.replace('\\', '/').trimStart('/')
            while (relName.startsWith("./")) {
                relName = relName.removePrefix("./")
            }
            if (relName.isEmpty() || relName == ".") continue
            val outFile = File(stagingDir, relName)
            val canon = outFile.canonicalPath
            require(canon.startsWith(stagingPrefix)) {
                "检测到越界解压路径，已中止导入: ${h.fileName}"
            }
            if (h.isDirectory) {
                outFile.mkdirs()
                continue
            }
            outFile.parentFile?.mkdirs()
            zf.getInputStream(h).use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        totalWritten += read
                        if (totalWritten > maxExtractBytes) {
                            throw IllegalArgumentException("备份包实际解压体积超过 ${maxExtractBytes / (1024 * 1024)}MB 安全上限")
                        }
                        output.write(buf, 0, read)
                    }
                }
            }
        }
    }

    /** 停机状态下清理索引数据库（用于迁移版本不兼容或数据库损坏兜底重建）。 */
    fun resetIndexDatabase(context: Context): Result<Unit> =
        runCatching {
            val appCtx = context.applicationContext
            SyncthingPluginManager.withExclusiveStoppedDataOp(appCtx) {
                val homeDir = SyncthingPaths.homeDir(appCtx)
                for (dirName in INDEX_DIRS) {
                    val dir = File(homeDir, dirName)
                    if (dir.exists()) {
                        check(dir.deleteRecursively()) { "无法删除索引目录: $dirName" }
                    }
                }
                LogManager.logWarn(TAG, "已重置 Syncthing 索引数据库")
            }
        }
}

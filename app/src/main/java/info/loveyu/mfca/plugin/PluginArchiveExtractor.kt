package info.loveyu.mfca.plugin

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * 插件共享库 ELF 校验与 ZIP/GZIP 归档有界解包工具。
 */
internal object PluginArchiveExtractor {
    internal const val MAX_EXTRACTED_SO_BYTES = 256L * 1024L * 1024L // 256 MB
    private const val MAX_ZIP_ENTRIES = 10_000
    internal val KNOWN_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    internal fun isValidElfFile(file: File, expectedAbi: String): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 20L) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(20)
                var totalRead = 0
                while (totalRead < 20) {
                    val n = input.read(header, totalRead, 20 - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                if (totalRead < 20) return@use false
                if (
                    header[0] != 0x7F.toByte() ||
                    header[1] != 'E'.code.toByte() ||
                    header[2] != 'L'.code.toByte() ||
                    header[3] != 'F'.code.toByte()
                ) {
                    return@use false
                }
                val eiClass = header[4].toInt() and 0xFF // 1=ELFCLASS32, 2=ELFCLASS64
                val eiData = header[5].toInt() and 0xFF // 1=ELFDATA2LSB (little-endian)
                if (eiData != 1) return@use false
                val eType = (header[16].toInt() and 0xFF) or ((header[17].toInt() and 0xFF) shl 8)
                if (eType != 3) return@use false // ET_DYN
                val eMachine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
                when (expectedAbi) {
                    "arm64-v8a" -> eiClass == 2 && eMachine == 183
                    "armeabi-v7a" -> eiClass == 1 && eMachine == 40
                    "x86_64" -> eiClass == 2 && eMachine == 62
                    "x86" -> eiClass == 1 && eMachine == 3
                    else -> false
                }
            }
        }.getOrDefault(false)
    }

    internal fun detectFormat(url: String): String {
        val path = url.substringBefore("?").substringAfterLast("/")
        return when {
            path.endsWith(".zip", ignoreCase = true) -> "zip"
            path.endsWith(".gz", ignoreCase = true) -> "gz"
            path.endsWith(".gzip", ignoreCase = true) -> "gz"
            path.endsWith(".so", ignoreCase = true) -> "so"
            else -> "so"
        }
    }

    internal fun extractSoFromZip(zipFile: File, tempDir: File, targetAbi: String): File {
        tempDir.mkdirs()
        // 第一遍扫描全部 .so 条目，优先定位包含 targetAbi 路径段的共享库
        var abiMatchedEntry: String? = null
        var fallbackSoEntry: String? = null
        var hasAnyKnownAbiDir = false
        var entryCount = 0
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw IOException("ZIP archive exceeds maximum entry limit ($MAX_ZIP_ENTRIES)")
                }
                if (!entry.isDirectory && entry.name.endsWith(".so", ignoreCase = true)) {
                    val segments = entry.name.replace('\\', '/').split('/').filter { it.isNotEmpty() }
                    val dirSegments = segments.dropLast(1)
                    if (dirSegments.any { it.equals(targetAbi, ignoreCase = true) }) {
                        if (abiMatchedEntry == null) abiMatchedEntry = entry.name
                    }
                    if (dirSegments.any { seg -> KNOWN_ABIS.any { it.equals(seg, ignoreCase = true) } }) {
                        hasAnyKnownAbiDir = true
                    }
                    if (fallbackSoEntry == null) fallbackSoEntry = entry.name
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val selectedEntry =
            abiMatchedEntry
                ?: if (!hasAnyKnownAbiDir) {
                    fallbackSoEntry
                } else {
                    throw FileNotFoundException("ZIP archive does not contain a .so for ABI '$targetAbi'")
                }
                ?: throw FileNotFoundException("ZIP archive does not contain a .so file")

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name == selectedEntry) {
                    val safeName = File(entry.name.replace('\\', '/')).name.ifEmpty { "extracted.so" }
                    val outFile = File(tempDir, safeName)
                    try {
                        outFile.outputStream().buffered().use { out ->
                            copyBounded(zis, out, MAX_EXTRACTED_SO_BYTES)
                        }
                    } catch (t: Throwable) {
                        runCatching { outFile.delete() }
                        throw t
                    }
                    return outFile
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        throw FileNotFoundException("ZIP archive does not contain selected .so entry: $selectedEntry")
    }

    internal fun extractSoFromGzip(gzFile: File, tempDir: File): File {
        tempDir.mkdirs()
        val outFile = File(tempDir, "extracted.so")
        try {
            GZIPInputStream(gzFile.inputStream().buffered()).use { gis ->
                outFile.outputStream().buffered().use { out ->
                    copyBounded(gis, out, MAX_EXTRACTED_SO_BYTES)
                }
            }
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
        return outFile
    }

    internal fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long) {
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Extracted plugin exceeds size limit (${maxBytes / (1024 * 1024)} MB)")
            }
            output.write(buf, 0, n)
        }
    }

    /** 原子将现有有效 `.so` 备份为 `.bak`，绝不修改正在 mmap 的原 inode。 */
    internal fun backupExistingSharedLibrary(target: File, expectedAbi: String, logWarn: (String) -> Unit) {
        if (!target.exists() || !target.isFile || target.length() <= 0L || !isValidElfFile(target, expectedAbi)) return
        val parent = target.parentFile ?: return
        val bak = File(parent, "${target.name}.bak")
        val tmpBak = File(parent, ".${target.name}.${System.nanoTime()}.bak.tmp")
        try {
            target.inputStream().buffered().use { input ->
                tmpBak.outputStream().buffered().use { out -> input.copyTo(out) }
            }
            if (!tmpBak.renameTo(bak)) {
                tmpBak.copyTo(bak, overwrite = true)
                tmpBak.delete()
            }
        } catch (e: Exception) {
            runCatching { tmpBak.delete() }
            logWarn("Failed to backup existing library ${target.name}: ${e.message}")
        }
    }

    /** 校验 ELF、备份旧版并在 rename 前设为只读后原子替换目标共享库。 */
    internal fun stageAndReplaceSo(staged: File, dest: File, expectedAbi: String, logWarn: (String) -> Unit) {
        require(isValidElfFile(staged, expectedAbi)) { "无效的共享库文件（非 ELF 格式）: ${dest.name}" }
        backupExistingSharedLibrary(dest, expectedAbi, logWarn)
        // Android 14+ SAFER_DYNAMIC_CODE_LOADING 要求动态加载的 .so 不可写，在 rename 前落位权限避免竞态窗口
        runCatching { staged.setWritable(false, false) }
        if (!staged.renameTo(dest)) {
            throw IOException("无法原子替换共享库: ${dest.name}")
        }
        runCatching { dest.setWritable(false, false) }
    }
}

package info.loveyu.mfca.debug

import java.io.File
import java.io.RandomAccessFile

/** 日志文件分块读取结果（UTF-8 字符边界对齐）。 */
internal data class LogFileChunk(
    val fileSize: Long,
    val startOffset: Long,
    val endOffset: Long,
    val hasMoreBefore: Boolean,
    val hasMoreAfter: Boolean,
    val content: String,
)

/**
 * 远程调试日志文件只读辅助：UTF-8 对齐分块读取与白名单路径/分组校验。
 */
internal object DebugApiLogFileUtils {
    internal const val MIN_CHUNK_BYTES = 1024
    internal const val MAX_CHUNK_BYTES = 256 * 1024

    /** 从指定字节区间读取文本块，并在非文件首尾边界对齐 UTF-8 字符起点/终点，避免中文乱码。 */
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

    /** 校验目标路径在白名单根目录内部，阻止 `..` 路径穿越或软链逃逸。 */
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

    /** 校验单文件白名单项，严格限定仅匹配允许的单个目标文件名，防止访问同级敏感文件（如密钥/配置）。 */
    internal fun resolveSafeSingleFile(allowedFile: File, relativePath: String): File? {
        if (relativePath != allowedFile.name) return null
        return try {
            val canon = allowedFile.canonicalFile
            if (canon.isFile) canon else null
        } catch (_: Exception) {
            null
        }
    }

    /** 过滤分组内允许暴露的日志文件：VPN 诊断导出目录包含代理配置 YAML，不得作为日志文件暴露。 */
    internal fun isAllowedLogFileInGroup(group: String, relativePath: String): Boolean {
        if (group != "vpn_debug") return true
        val lower = relativePath.lowercase()
        return lower.endsWith(".log") || lower.endsWith(".txt")
    }
}

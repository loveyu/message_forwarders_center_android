package info.loveyu.mfca.util

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * 统一解析本地存储路径协议，避免各处实现不一致。
 *
 * 支持:
 * - data://   应用私有文件目录（优先 externalFilesDir，回退 filesDir）
 * - cache://  应用缓存目录
 * - sdcard:// 外部存储根目录
 * - file://   文件系统绝对路径
 */
object StoragePathResolver {

    private const val DATA_PREFIX = "data://"
    private const val CACHE_PREFIX = "cache://"
    private const val SDCARD_PREFIX = "sdcard://"
    private const val FILE_PREFIX = "file://"

    fun resolvePath(context: Context, path: String, allowRawPath: Boolean = false): String {
        return resolveFile(context, path, allowRawPath).absolutePath
    }

    fun resolveFile(context: Context, path: String, allowRawPath: Boolean = false): File {
        val normalizedPath = path.trim()
        if (normalizedPath.startsWith(FILE_PREFIX)) {
            return File(normalizedPath.removePrefix(FILE_PREFIX))
        }
        return resolveFile(
            path = normalizedPath,
            externalFilesDir = context.getExternalFilesDir(null),
            filesDir = context.filesDir,
            cacheDir = context.cacheDir,
            sdcardDir = Environment.getExternalStorageDirectory(),
            allowRawPath = allowRawPath
        )
    }

    internal fun resolveFile(
        path: String,
        externalFilesDir: File?,
        filesDir: File,
        cacheDir: File,
        sdcardDir: File,
        allowRawPath: Boolean = false
    ): File {
        val normalizedPath = path.trim()
        return when {
            normalizedPath.startsWith(DATA_PREFIX) -> {
                resolveChildSafely(externalFilesDir ?: filesDir, stripRelativePrefix(normalizedPath, DATA_PREFIX))
            }

            normalizedPath.startsWith(CACHE_PREFIX) -> {
                resolveChildSafely(cacheDir, stripRelativePrefix(normalizedPath, CACHE_PREFIX))
            }

            normalizedPath.startsWith(SDCARD_PREFIX) -> {
                resolveChildSafely(sdcardDir, stripRelativePrefix(normalizedPath, SDCARD_PREFIX))
            }

            normalizedPath.startsWith(FILE_PREFIX) -> {
                File(normalizedPath.removePrefix(FILE_PREFIX))
            }

            allowRawPath -> File(normalizedPath)

            else -> throw IllegalArgumentException(
                "Unsupported path protocol: $path, must use data://, cache://, sdcard:// or file://"
            )
        }
    }

    /**
     * 在 [baseDir] 根目录内安全解析相对路径，拒绝 `..` 遍历或符号链接逃逸。
     */
    fun resolveChildSafely(baseDir: File, relativePath: String): File {
        val cleanRel = relativePath.trim().trimStart('/')
        require(!cleanRel.contains('\u0000') && !cleanRel.contains('\\')) {
            "Invalid relative path: $relativePath"
        }
        val baseCanonical = baseDir.canonicalFile
        val target = if (cleanRel.isEmpty()) baseCanonical else File(baseCanonical, cleanRel)
        val targetCanonical = target.canonicalFile
        val basePrefix = baseCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        if (targetCanonical != baseCanonical && !targetCanonical.path.startsWith(basePrefix)) {
            throw SecurityException("Path traversal detected: $relativePath")
        }
        return target
    }

    private fun stripRelativePrefix(path: String, prefix: String): String {
        return path.removePrefix(prefix).trimStart('/')
    }
}

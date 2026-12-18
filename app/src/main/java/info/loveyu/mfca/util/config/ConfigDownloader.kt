package info.loveyu.mfca.util.config

import android.content.Context
import android.os.Handler
import android.os.Looper
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.StoragePathResolver
import info.loveyu.mfca.util.http.HttpDownloader
import java.io.BufferedReader
import java.io.FileReader
import java.io.IOException

object ConfigDownloader {

    private const val TAG = "CONFIG"
    private const val MAX_CONFIG_BYTES = 10L * 1024L * 1024L // 10MB
    private val mainHandler = Handler(Looper.getMainLooper())

    fun downloadConfig(
        context: Context,
        url: String,
        insecure: Boolean = false,
        callback: (Result<String>) -> Unit,
    ) {
        Thread {
            val result = try {
                Result.success(downloadConfigSync(context, url, insecure))
            } catch (e: Exception) {
                Result.failure<String>(e)
            }
            mainHandler.post { callback(result) }
        }.start()
    }

    /** 同步下载配置内容（供调试 API 及异步下载复用）。 */
    fun downloadConfigSync(
        context: Context,
        url: String,
        insecure: Boolean = false,
    ): String {
        val safeUrl = SensitiveRedactor.redactUrl(url)
        LogManager.logDebug(TAG, "开始下载配置: $safeUrl")
        return try {
            val content = when {
                url.startsWith("http://") || url.startsWith("https://") -> {
                    LogManager.logDebug(TAG, "检测到HTTP(S)协议，开始网络下载: $safeUrl")
                    HttpDownloader.downloadString(
                        url,
                        HttpDownloader.Config(
                            connectTimeoutMs = 10_000L,
                            readTimeoutMs = 10_000L,
                            writeTimeoutMs = 10_000L,
                            callTimeoutMs = 30_000L,
                            tag = TAG,
                            insecure = insecure,
                            maxSizeBytes = MAX_CONFIG_BYTES,
                        ),
                    )
                }
                else -> {
                    LogManager.logDebug(TAG, "检测到本地路径协议，从本地读取: $safeUrl")
                    downloadFromLocalPath(context, url)
                }
            }
            LogManager.logDebug(TAG, "配置下载完成，内容大小: ${content.length} 字符")
            content
        } catch (e: Exception) {
            LogManager.logError(TAG, "配置下载失败: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    private fun downloadFromLocalPath(context: Context, path: String): String {
        val file = StoragePathResolver.resolveFile(context, path)
        LogManager.logDebug(TAG, "读取本地配置文件: ${file.absolutePath}")
        if (!file.exists()) {
            LogManager.logWarn(TAG, "文件不存在: ${file.absolutePath}")
            throw IllegalArgumentException("File not found: ${file.absolutePath}")
        }
        if (!file.canRead()) {
            LogManager.logWarn(TAG, "文件不可读: ${file.absolutePath}")
            throw IllegalArgumentException("Cannot read file: ${file.absolutePath}")
        }
        if (file.length() > MAX_CONFIG_BYTES) {
            throw IOException("Config file too large: ${file.length()} bytes (max $MAX_CONFIG_BYTES)")
        }
        val content = BufferedReader(FileReader(file)).use { it.readText() }
        LogManager.logDebug(TAG, "本地配置文件读取成功，大小: ${content.length} 字符")
        return content
    }
}

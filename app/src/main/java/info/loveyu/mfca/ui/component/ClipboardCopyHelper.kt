package info.loveyu.mfca.ui.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.widget.Toast

internal const val MAX_CLIPBOARD_UTF8_BYTES = 128 * 1024
private const val EXTRA_CLIPBOARD_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * 按 UTF-8 字节上限沿字符边界安全截断文本，避免劈裂多字节字符或触发 Android Binder 事务超限。
 *
 * @return `(截断后文本, 是否发生了截断)`
 */
internal fun truncateUtf8Safely(
    text: String,
    maxBytes: Int = MAX_CLIPBOARD_UTF8_BYTES,
    keepTail: Boolean = false,
): Pair<String, Boolean> {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text to false
    val clipped =
        if (keepTail) {
            var start = bytes.size - maxBytes
            // 跳过 UTF-8 多字节序列的延续字节（10xxxxxx），避免截断产生乱码
            while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) start++
            String(bytes, start, bytes.size - start, Charsets.UTF_8)
        } else {
            var end = maxBytes
            // 若截断点落在多字节字符中间，则回退到该字符起始字节之前
            while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
            String(bytes, 0, end, Charsets.UTF_8)
        }
    return clipped to true
}

/**
 * 安全写入系统剪贴板：按 UTF-8 字节上限（128KB）沿字符边界截断并捕获 Binder 异常，
 * 防止大文本（尤其是大段中文日志或超长剪贴板记录）触发 `TransactionTooLargeException` 闪退。
 *
 * @param tailOnTruncate 超限时是否保留末尾（适用于日志）；false 时保留开头（适用于正文）。
 */
internal fun copyTextSafely(
    context: Context,
    label: String,
    text: String,
    successMsg: String = "已复制",
    tailOnTruncate: Boolean = false,
    showToast: Boolean = true,
    isSensitive: Boolean = false,
): Boolean {
    val (clipped, truncated) = truncateUtf8Safely(text, MAX_CLIPBOARD_UTF8_BYTES, tailOnTruncate)
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    return runCatching {
        val clip = ClipData.newPlainText(label, clipped)
        if (isSensitive) {
            clip.description.extras =
                PersistableBundle().apply { putBoolean(EXTRA_CLIPBOARD_IS_SENSITIVE, true) }
        }
        cm.setPrimaryClip(clip)
        if (showToast) {
            val msg =
                if (truncated) {
                    if (tailOnTruncate) "内容过长，已复制末尾约 128KB" else "内容过长，已复制前约 128KB"
                } else {
                    successMsg
                }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
        true
    }.getOrElse {
        if (showToast) {
            Toast.makeText(context, "复制失败：内容超出系统剪贴板限制", Toast.LENGTH_SHORT).show()
        }
        false
    }
}

/** 安全发起系统纯文本分享：按 128KB UTF-8 字符边界截断并捕获 Binder / 无目标应用异常。 */
internal fun shareTextSafely(
    context: Context,
    text: String,
    subject: String? = null,
    chooserTitle: String = "分享内容",
) {
    val (clipped, truncated) = truncateUtf8Safely(text, MAX_CLIPBOARD_UTF8_BYTES)
    val intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (!subject.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, subject.take(200))
            putExtra(Intent.EXTRA_TEXT, clipped)
        }
    runCatching {
        context.startActivity(Intent.createChooser(intent, chooserTitle))
        if (truncated) {
            Toast.makeText(context, "内容过长，已截取前约 128KB 分享", Toast.LENGTH_SHORT).show()
        }
    }.onFailure {
        Toast.makeText(context, "无法分享内容", Toast.LENGTH_SHORT).show()
    }
}

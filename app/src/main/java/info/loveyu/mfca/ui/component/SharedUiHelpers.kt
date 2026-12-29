package info.loveyu.mfca.ui.component

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// 使用显式正向 ASCII 字符类，避免 Android ICU4C 正则引擎在取反 Unicode 区间叠加 IGNORE_CASE 时误剔除 s/k（U+017F/U+212A）
val URL_REGEX = Regex("""[Hh][Tt][Tt][Pp][Ss]?://[A-Za-z0-9\-._~:/?#@!$&'()*+,;=%]+""")

private const val MAX_EXTRACT_URL_SCAN_CHARS = 64 * 1024
private const val MAX_EXTRACTED_URLS = 50
private const val MAX_LINKED_CONTENT_CHARS = 80 * 1024

/** 校验并清洗外部 HTTP(S) 链接：仅允许 http/https，拒绝空白、控制字符与空主机名。 */
internal fun sanitizeHttpUrl(rawUrl: String): String? {
    val url = rawUrl.trim()
    val schemePrefixLen =
        when {
            url.startsWith("https://", ignoreCase = true) -> 8
            url.startsWith("http://", ignoreCase = true) -> 7
            else -> return null
        }
    if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
    val afterScheme = url.substring(schemePrefixLen)
    val authorityEnd =
        afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it >= 0) it else afterScheme.length
        }
    val authority = afterScheme.substring(0, authorityEnd)
    val hostPort = authority.substringAfterLast('@')
    val host =
        if (hostPort.startsWith('[')) {
            hostPort.substringAfter('[').substringBefore(']', "")
        } else {
            hostPort.substringBefore(':')
        }
    if (host.isBlank()) return null
    return url
}

/** 零分配计算字符串的 UTF-8 字节长度，避免在 UI 主线程为大文本分配临时 ByteArray。 */
internal fun utf8ByteLength(text: String): Int {
    var bytes = 0
    var i = 0
    val n = text.length
    while (i < n) {
        val c = text[i].code
        when {
            c < 0x80 -> bytes += 1
            c < 0x800 -> bytes += 2
            c in 0xD800..0xDBFF && i + 1 < n && text[i + 1].code in 0xDC00..0xDFFF -> {
                bytes += 4
                i++
            }
            else -> bytes += 3
        }
        i++
    }
    return bytes
}

fun extractUrls(content: String): List<String> {
    val sample =
        if (content.length > MAX_EXTRACT_URL_SCAN_CHARS) {
            content.take(MAX_EXTRACT_URL_SCAN_CHARS)
        } else {
            content
        }
    return URL_REGEX.findAll(sample)
        .map { it.value.trimEnd(',', '.', ';', '!', '?', ':', ')', '\'', '"') }
        .mapNotNull { sanitizeHttpUrl(it) }
        .filter { it.length > 8 }
        .distinct()
        .take(MAX_EXTRACTED_URLS)
        .toList()
}

fun openUrl(context: Context, url: String) {
    val safeUrl = sanitizeHttpUrl(url)
    if (safeUrl == null) {
        Toast.makeText(context, "不支持的链接格式", Toast.LENGTH_SHORT).show()
        return
    }
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)))
    } catch (_: Exception) {
        Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
    }
}

/** 将正文中的 URL 转为可点击高亮链接，兼顾末尾标点裁剪与超长正文主线程保护。 */
internal fun buildLinkedContent(
    content: String,
    linkColor: Color,
    onOpenUrl: (String) -> Unit,
): AnnotatedString {
    if (content.length > MAX_LINKED_CONTENT_CHARS) return AnnotatedString(content)
    return buildAnnotatedString {
        append(content)
        val linkStyle =
            TextLinkStyles(
                style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
            )
        URL_REGEX.findAll(content).forEach { match ->
            val cleaned = match.value.trimEnd(',', '.', ';', '!', '?', ':', ')', '\'', '"')
            val safeUrl = sanitizeHttpUrl(cleaned) ?: return@forEach
            if (safeUrl.length <= 8) return@forEach
            val start = match.range.first
            addLink(
                LinkAnnotation.Clickable(tag = "url", styles = linkStyle) { onOpenUrl(safeUrl) },
                start = start,
                end = start + cleaned.length,
            )
        }
    }
}

fun formatRelativeTime(timestamp: Long): String {
    val diff = System.currentTimeMillis() - timestamp
    return when {
        diff < TimeUnit.MINUTES.toMillis(1) -> "刚刚"
        diff < TimeUnit.HOURS.toMillis(1) -> "${TimeUnit.MILLISECONDS.toMinutes(diff)}分钟前"
        diff < TimeUnit.DAYS.toMillis(1) -> "${TimeUnit.MILLISECONDS.toHours(diff)}小时前"
        diff < TimeUnit.DAYS.toMillis(7) -> "${TimeUnit.MILLISECONDS.toDays(diff)}天前"
        else -> formatAbsoluteTime(timestamp)
    }
}

fun formatAbsoluteTime(timestamp: Long): String {
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkPickerSheet(
    urls: List<String>,
    onUrlClick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = "选择链接",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )
            urls.forEach { url ->
                TextButton(
                    onClick = { onUrlClick(url) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

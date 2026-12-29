package info.loveyu.mfca.ui.clipboard

import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import info.loveyu.mfca.ui.component.sanitizeHttpUrl
import java.io.ByteArrayInputStream

private val HEAD_TAG_REGEX = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE)

fun createPreviewWebView(
    context: Context,
    htmlContent: String,
    onExternalLinkClick: (String) -> Unit,
): WebView {
    return WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
        }
        webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val uri = request?.url ?: return true
                    val safeUrl = sanitizeHttpUrl(uri.toString())
                    if (safeUrl != null) {
                        onExternalLinkClick(safeUrl)
                    }
                    // 禁止 WebView 内部跳转到外部页面或执行危险 scheme（javascript:/file:/intent:）
                    return true
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val url = request?.url?.toString().orEmpty()
                    if (url == "about:blank" || url.startsWith("data:")) return null
                    // HTML/Markdown 离线预览禁止加载任何外部子资源
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
            }
        setBackgroundColor(Color.TRANSPARENT)
        tag = htmlContent
        loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null)
    }
}

fun prettifyJson(content: String): String = info.loveyu.mfca.util.formatStrictJson(content)

fun htmlToPreviewHtml(html: String, isDark: Boolean): String {
    val bgColor = if (isDark) "#1A1C1E" else "#FDFCFF"
    val textColor = if (isDark) "#E2E2E6" else "#1A1C1E"
    val colorScheme = if (isDark) "dark" else "light"

    val themeStyle = """
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <meta name="color-scheme" content="$colorScheme">
        <style>
            html, body {
                margin: 0;
                padding: 0;
                background-color: $bgColor;
                color: $textColor;
                font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Helvetica, Arial, sans-serif;
                font-size: 14px;
                line-height: 1.6;
            }
        </style>
    """.trimIndent()

    val injected: String
    val headMatch = HEAD_TAG_REGEX.find(html)
    if (headMatch != null) {
        injected = html.replaceRange(headMatch.range.last + 1, headMatch.range.last + 1, themeStyle)
    } else {
        injected = themeStyle + html
    }

    val escapedInner = injected
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="color-scheme" content="$colorScheme">
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                    height: 100%;
                    background-color: $bgColor;
                }
                iframe {
                    display: block;
                    width: 100%;
                    height: 100%;
                    border: 0;
                    background-color: $bgColor;
                }
            </style>
        </head>
        <body>
            <iframe srcdoc="$escapedInner" sandbox=""
                    style="color-scheme: $colorScheme"></iframe>
        </body>
        </html>
    """.trimIndent()
}

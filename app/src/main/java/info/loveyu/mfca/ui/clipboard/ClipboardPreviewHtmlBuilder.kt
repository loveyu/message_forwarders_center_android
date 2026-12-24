package info.loveyu.mfca.ui.clipboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import info.loveyu.mfca.ui.component.openUrl
import java.io.ByteArrayInputStream

private const val HLJS_CDN = "https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.9.0"

private val HEAD_TAG_REGEX = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE)
private val MD_CODE_BLOCK_REGEX = Regex("```[\\w]*\\n([\\s\\S]*?)```")
private val MD_H6_REGEX = Regex("^(#{6})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_H5_REGEX = Regex("^(#{5})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_H4_REGEX = Regex("^(#{4})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_H3_REGEX = Regex("^(#{3})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_H2_REGEX = Regex("^(#{2})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_H1_REGEX = Regex("^(#{1})\\s+(.+)$", RegexOption.MULTILINE)
private val MD_BOLD_REGEX = Regex("\\*\\*(.+?)\\*\\*")
private val MD_ITALIC_REGEX = Regex("\\*(.+?)\\*")
private val MD_INLINE_CODE_REGEX = Regex("`(.+?)`")
private val MD_LINK_REGEX = Regex("\\[(.+?)\\]\\((.+?)\\)")
private val MD_QUOTE_REGEX = Regex("^&gt;\\s+(.+)$", RegexOption.MULTILINE)
private val MD_LIST_REGEX = Regex("^[-*+]\\s+(.+)$", RegexOption.MULTILINE)

@SuppressLint("SetJavaScriptEnabled")
fun createPreviewWebView(
    context: Context,
    htmlContent: String,
    enableJs: Boolean = false
): WebView {
    return WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        settings.apply {
            javaScriptEnabled = enableJs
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
                    val scheme = uri.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        openUrl(context, uri.toString())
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
                    // 仅在代码高亮模式下放行白名单 CDN 资源；HTML/Markdown 预览禁止加载任何外部子资源
                    if (enableJs && url.startsWith("$HLJS_CDN/")) return null
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
            }
        setBackgroundColor(Color.TRANSPARENT)
        tag = htmlContent
        loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null)
    }
}

fun prettifyJson(content: String): String {
    return try {
        val trimmed = content.trim()
        if (trimmed.startsWith('{')) {
            org.json.JSONObject(trimmed).toString(2)
        } else {
            org.json.JSONArray(trimmed).toString(2)
        }
    } catch (_: Exception) {
        content
    }
}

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

fun codeToHtml(code: String, language: String, isDark: Boolean): String {
    val theme = if (isDark) "github-dark-dimmed" else "github"
    val bgColor = if (isDark) "#0d1117" else "#ffffff"
    val textColor = if (isDark) "#c9d1d9" else "#333333"
    val escaped = code.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <link rel="stylesheet" href="$HLJS_CDN/styles/$theme.min.css">
            <style>
                body {
                    font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, monospace;
                    font-size: 13px;
                    line-height: 1.5;
                    background-color: $bgColor;
                    color: $textColor;
                    margin: 0;
                    padding: 0;
                }
                pre {
                    margin: 0;
                    padding: 12px;
                    background-color: transparent;
                }
                code {
                    font-family: inherit;
                    font-size: inherit;
                }
            </style>
        </head>
        <body>
            <pre><code class="language-$language">$escaped</code></pre>
            <script src="$HLJS_CDN/highlight.min.js"></script>
            <script>hljs.highlightAll();</script>
        </body>
        </html>
    """.trimIndent()
}

fun markdownToHtml(markdown: String, isDark: Boolean): String {
    val bgColor = if (isDark) "#0d1117" else "#ffffff"
    val textColor = if (isDark) "#c9d1d9" else "#333333"
    val codeBg = if (isDark) "#161b22" else "#f6f8fa"
    val borderColor = if (isDark) "#30363d" else "#d0d7de"

    val codeBlocks = mutableListOf<String>()
    var processed = markdown.replace(MD_CODE_BLOCK_REGEX) { match ->
        val placeholder = "\u0000CODE${codeBlocks.size}\u0000"
        codeBlocks.add(match.value)
        placeholder
    }

    processed = processed
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    processed = processed.replace(MD_H6_REGEX, "<h6>$2</h6>")
    processed = processed.replace(MD_H5_REGEX, "<h5>$2</h5>")
    processed = processed.replace(MD_H4_REGEX, "<h4>$2</h4>")
    processed = processed.replace(MD_H3_REGEX, "<h3>$2</h3>")
    processed = processed.replace(MD_H2_REGEX, "<h2>$2</h2>")
    processed = processed.replace(MD_H1_REGEX, "<h1>$2</h1>")

    processed = processed.replace(MD_BOLD_REGEX, "<strong>$1</strong>")
    processed = processed.replace(MD_ITALIC_REGEX, "<em>$1</em>")
    processed = processed.replace(MD_INLINE_CODE_REGEX, "<code>$1</code>")
    processed = processed.replace(MD_LINK_REGEX) { match ->
        val label = match.groupValues[1]
        val rawUrl = match.groupValues[2].trim()
        val safeUrl =
            if (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                rawUrl.replace("\"", "&quot;")
            } else {
                null
            }
        if (safeUrl != null) "<a href=\"$safeUrl\">$label</a>" else label
    }
    processed = processed.replace(MD_QUOTE_REGEX, "<blockquote>$1</blockquote>")
    processed = processed.replace(MD_LIST_REGEX, "<li>$1</li>")

    for ((index, block) in codeBlocks.withIndex()) {
        val placeholder = "\u0000CODE$index\u0000"
        val contentMatch = MD_CODE_BLOCK_REGEX.find(block)
        val innerContent = contentMatch?.groupValues?.get(1)?.let {
            it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        } ?: ""
        processed = processed.replace(placeholder, "<pre><code>$innerContent</code></pre>")
    }

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <style>
                body {
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Helvetica, Arial, sans-serif;
                    font-size: 14px;
                    line-height: 1.6;
                    background-color: $bgColor;
                    color: $textColor;
                    margin: 8px;
                    padding: 0;
                }
                h1, h2, h3, h4, h5, h6 { margin-top: 12px; margin-bottom: 8px; font-weight: 600; }
                h1 { font-size: 1.8em; }
                h2 { font-size: 1.4em; }
                h3 { font-size: 1.2em; }
                code {
                    background-color: $codeBg;
                    padding: 0.2em 0.4em;
                    border-radius: 3px;
                    font-family: ui-monospace, SFMono-Regular, monospace;
                    font-size: 85%;
                }
                pre {
                    background-color: $codeBg;
                    border: 1px solid $borderColor;
                    border-radius: 6px;
                    padding: 12px;
                    overflow-x: auto;
                }
                pre code { background-color: transparent; padding: 0; }
                blockquote {
                    border-left: 3px solid $borderColor;
                    padding-left: 1em;
                    color: $textColor;
                    opacity: 0.7;
                    margin: 8px 0;
                }
                li { margin: 4px 0; }
                a { color: #58a6ff; }
            </style>
        </head>
        <body>$processed</body>
        </html>
    """.trimIndent()
}

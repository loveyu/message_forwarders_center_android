package info.loveyu.mfca.ui.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import info.loveyu.mfca.debug.DebugApiServer
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.util.LogManager
import java.io.ByteArrayInputStream

/**
 * 封装离线 `xterm.js` WebView 宿主：
 * - 通过拦截 `https://flowgate.local/` 直接从 `assets/web/` 加载 `terminal-embed.html` 与打包好的 xterm chunk，
 *   无需开启本地 HTTP 端口即可离线支持 ES Module；
 * - 通过 [TerminalJsBridge] 与 Kotlin 侧 PTY 会话零延迟双向通信。
 */
internal class TerminalWebViewController(
    private val onReady: () -> Unit,
    private val onUserInput: (ByteArray) -> Unit,
    private val onResize: (rows: Int, cols: Int) -> Unit,
    private val onModifierConsumed: () -> Unit,
    private val onOpenTextSelector: (String) -> Unit,
) {
    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val ENTRY_URL = "https://$ASSET_HOST/terminal-embed.html"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var webView: WebView? = null
    @Volatile private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    fun createWebView(context: Context): WebView {
        appContext = context.applicationContext
        val view =
            WebView(context).apply {
                layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                isFocusable = true
                isFocusableInTouchMode = true
                setBackgroundColor(0xFF0D1117.toInt())
                addJavascriptInterface(TerminalJsBridge(), "FlowGateTerminalBridge")
                webChromeClient =
                    object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            if (consoleMessage != null) {
                                LogManager.logWarn(
                                    "TERMINAL_WEB",
                                    "[${consoleMessage.messageLevel()}] ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
                                )
                            }
                            return super.onConsoleMessage(consoleMessage)
                        }
                    }
                webViewClient = LocalAssetWebViewClient(context.applicationContext)
                loadUrl(ENTRY_URL)
            }
        webView = view
        return view
    }

    fun writeOutput(bytes: ByteArray) {
        if (!pageReady || bytes.isEmpty()) return
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        evalJs("window.__fgTerm && window.__fgTerm.writeBase64('$b64');")
    }

    fun clearTerminal() {
        if (!pageReady) return
        evalJs("window.__fgTerm && window.__fgTerm.reset();")
    }

    fun setFontSize(sizeSp: Int) {
        if (!pageReady) return
        evalJs("window.__fgTerm && window.__fgTerm.setFontSize($sizeSp);")
    }

    fun setModifiers(ctrl: Boolean, alt: Boolean) {
        if (!pageReady) return
        evalJs("window.__fgTerm && window.__fgTerm.setModifiers($ctrl, $alt);")
    }

    fun focusTerminal() {
        val view = webView ?: return
        view.post {
            view.requestFocus()
            if (pageReady) {
                view.evaluateJavascript("window.__fgTerm && window.__fgTerm.focus();", null)
            }
        }
    }

    fun copySelectionOrVisible() {
        if (!pageReady) return
        evalJs("window.__fgTerm && window.__fgTerm.copySelectionOrVisible();")
    }

    fun openTextSelector() {
        if (!pageReady) return
        evalJs("window.__fgTerm && window.__fgTerm.openTextSelector();")
    }

    fun destroy() {
        pageReady = false
        val view = webView ?: return
        webView = null
        view.apply {
            stopLoading()
            removeJavascriptInterface("FlowGateTerminalBridge")
            loadUrl("about:blank")
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
    }

    private fun evalJs(script: String) {
        val view = webView ?: return
        view.post {
            if (webView === view) {
                view.evaluateJavascript(script, null)
            }
        }
    }

    inner class TerminalJsBridge {
        @JavascriptInterface
        fun onTerminalReady() {
            LogManager.logInfo("TERMINAL_WEB", "xterm.js 页面就绪")
            pageReady = true
            mainHandler.post { onReady() }
        }

        @JavascriptInterface
        fun sendInputBase64(b64: String) {
            if (b64.isEmpty()) return
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
            onUserInput(bytes)
        }

        @JavascriptInterface
        fun onTerminalResize(rows: Int, cols: Int) {
            if (rows > 0 && cols > 0) {
                mainHandler.post { onResize(rows, cols) }
            }
        }

        @JavascriptInterface
        fun notifyModifierConsumed() {
            mainHandler.post { onModifierConsumed() }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String, source: String) {
            mainHandler.post {
                val ctx = appContext ?: return@post
                if (text.isEmpty()) {
                    Toast.makeText(ctx, "终端暂无可复制内容", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val label = if (source == "selection") "已复制选中内容" else "无选区，已复制当前屏"
                copyTextSafely(
                    context = ctx,
                    label = "FlowGate Terminal",
                    text = text,
                    successMsg = "$label (${text.length} 字)",
                    tailOnTruncate = true,
                )
            }
        }

        @JavascriptInterface
        fun openTextSelector(text: String) {
            mainHandler.post { onOpenTextSelector(text) }
        }
    }

    private class LocalAssetWebViewClient(
        private val appContext: Context,
    ) : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            val uri = request?.url ?: return true
            val urlStr = uri.toString()
            if (urlStr == "about:blank") return false
            val allowed = "https".equals(uri.scheme, ignoreCase = true) && ASSET_HOST.equals(uri.host, ignoreCase = true)
            if (!allowed) {
                LogManager.logWarn("TERMINAL_WEB", "拦截终端 WebView 外域导航: ${uri.scheme}://${uri.host}")
            }
            return !allowed
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            val uri: Uri = request?.url ?: return forbiddenResponse()
            val urlStr = uri.toString()
            if (urlStr == "about:blank" || "data".equals(uri.scheme, ignoreCase = true)) {
                return null
            }
            if (!"https".equals(uri.scheme, ignoreCase = true) ||
                !ASSET_HOST.equals(uri.host, ignoreCase = true)
            ) {
                LogManager.logWarn(
                    "TERMINAL_WEB",
                    "拦截终端 WebView 外域子资源请求: ${uri.scheme}://${uri.host}",
                )
                return forbiddenResponse()
            }
            val rawPath = uri.path ?: "/terminal-embed.html"
            val assetPath = DebugApiServer.resolveWebAssetPath(rawPath) ?: return notFoundResponse()
            return try {
                val stream = appContext.assets.open(assetPath)
                val mimeFull = DebugApiServer.guessMimeType(assetPath)
                val mime = mimeFull.substringBefore(';').trim()
                val encoding = if (mimeFull.contains("charset=", ignoreCase = true)) "utf-8" else null
                WebResourceResponse(
                    mime,
                    encoding,
                    200,
                    "OK",
                    mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-store",
                    ),
                    stream,
                )
            } catch (e: Exception) {
                LogManager.logWarn("TERMINAL_WEB", "离线资源缺失: $assetPath (${e.message})")
                notFoundResponse()
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            LogManager.logWarn(
                "TERMINAL_WEB",
                "WebView 加载错误: url=${request?.url} code=${error?.errorCode} desc=${error?.description}",
            )
            super.onReceivedError(view, request, error)
        }

        private fun notFoundResponse(): WebResourceResponse {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                emptyMap(),
                ByteArrayInputStream("Asset not found".toByteArray()),
            )
        }

        private fun forbiddenResponse(): WebResourceResponse {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Forbidden",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )
        }
    }
}

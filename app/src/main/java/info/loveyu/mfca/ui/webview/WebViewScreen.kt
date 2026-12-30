package info.loveyu.mfca.ui.webview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

class WebViewInterface(
    private val context: Context,
    private val onBack: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @android.webkit.JavascriptInterface
    fun onLinkClick(url: String) {
        if (url == "__back__") {
            mainHandler.post { onBack() }
            return
        }
        mainHandler.post { openUrl(context, url) }
    }

    @android.webkit.JavascriptInterface
    fun onThemeChanged(theme: String) {}

    @android.webkit.JavascriptInterface
    fun onCopy(text: String) {
        mainHandler.post { copyTextSafely(context, "代码", text, successMsg = "已复制") }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebViewScreen(
    title: String = "",
    content: String = "",
    onBack: () -> Unit = {},
) {
    var isLoading by remember { mutableStateOf(true) }
    var progress by remember { mutableIntStateOf(0) }
    val isDarkTheme = LocalIsDarkTheme.current
    val renderKey = Triple(title, content, isDarkTheme)

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                createWebView(ctx, renderKey, onBack).apply {
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            isLoading = true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            isLoading = false
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val uri = request?.url ?: return true
                            if (uri.toString() == "about:blank") return false
                            openUrl(ctx, uri.toString())
                            return true
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    loadDataWithBaseURL(
                        null,
                        wrapHtml(title, content, isDarkTheme),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
            },
            update = { webView ->
                if (renderKey != webView.tag) {
                    webView.tag = renderKey
                    webView.loadDataWithBaseURL(
                        null,
                        wrapHtml(title, content, isDarkTheme),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
            },
            onRelease = { webView ->
                webView.stopLoading()
                webView.removeJavascriptInterface("Android")
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            },
        )

        if (isLoading && progress in 0..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createWebView(
    ctx: Context,
    renderKey: Triple<String, String, Boolean>,
    onBack: () -> Unit,
): WebView {
    return WebView(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode =
            android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        addJavascriptInterface(WebViewInterface(ctx, onBack), "Android")
        tag = renderKey
    }
}

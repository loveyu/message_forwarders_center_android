package info.loveyu.mfca.ui.popup

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import info.loveyu.mfca.ui.component.ExternalLinkConfirmDialog
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.component.sanitizeHttpUrl
import java.io.ByteArrayInputStream

/**
 * 本地 HTML 模式注入的受限 JS 桥接对象（仅暴露 `resolve` 与 `close`）。
 */
private class PopupHtmlBridge(
    private val onResolve: (String?) -> Unit,
    private val onClose: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun resolve(data: String?) {
        mainHandler.post { onResolve(data) }
    }

    @JavascriptInterface
    fun close() {
        mainHandler.post { onClose() }
    }
}

/**
 * 通用弹窗网页容器（支持 `html` 内联网页与 `url` 完整网页）。
 *
 * 安全策略：仅 `html` 模式注入受限 `window.FlowGate` 桥；`url` 模式不注入任何宿主接口。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PopupWebView(
    mode: PopupMode,
    html: String?,
    url: String?,
    onWebViewReady: (WebView) -> Unit,
    onWebViewRelease: (WebView) -> Unit = {},
    onUrlChanged: (String) -> Unit,
    onResolve: (String?) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var progress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var pendingExternalUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(mode, html, url) { pendingExternalUrl = null }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        builtInZoomControls = true
                        displayZoomControls = false
                        mixedContentMode =
                            if (mode == PopupMode.URL) {
                                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            } else {
                                WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            }
                    }
                    if (mode == PopupMode.URL) {
                        CookieManager.getInstance().setAcceptCookie(true)
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

                    if (mode == PopupMode.HTML) {
                        addJavascriptInterface(
                            PopupHtmlBridge(onResolve = onResolve, onClose = onClose),
                            "FlowGate",
                        )
                    }

                    webViewClient =
                        object : WebViewClient() {
                            override fun onPageStarted(
                                view: WebView?,
                                newUrl: String?,
                                favicon: Bitmap?,
                            ) {
                                isLoading = true
                                if (!newUrl.isNullOrBlank() && mode == PopupMode.URL) {
                                    onUrlChanged(newUrl)
                                }
                            }

                            override fun onPageFinished(
                                view: WebView?,
                                newUrl: String?,
                            ) {
                                isLoading = false
                                if (!newUrl.isNullOrBlank() && mode == PopupMode.URL) {
                                    onUrlChanged(newUrl)
                                }
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val uri = request?.url ?: return true
                                val scheme = uri.scheme?.lowercase()
                                return when (mode) {
                                    PopupMode.HTML -> {
                                        if (uri.toString() == "about:blank") return false
                                        sanitizeHttpUrl(uri.toString())?.let { safeUrl ->
                                            pendingExternalUrl = safeUrl
                                        }
                                        true
                                    }
                                    PopupMode.URL -> scheme != "http" && scheme != "https"
                                    PopupMode.CARD -> true
                                }
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                if (mode != PopupMode.HTML) return null
                                val uri = request?.url ?: return forbiddenResponse()
                                val scheme = uri.scheme?.lowercase()
                                if (uri.toString() == "about:blank" || scheme == "data") {
                                    return null
                                }
                                return forbiddenResponse()
                            }
                        }

                    webChromeClient =
                        object : WebChromeClient() {
                            override fun onProgressChanged(
                                view: WebView?,
                                newProgress: Int,
                            ) {
                                progress = newProgress
                            }
                        }

                    onWebViewReady(this)

                    when (mode) {
                        PopupMode.HTML -> {
                            loadDataWithBaseURL(
                                null,
                                html.orEmpty(),
                                "text/html",
                                "UTF-8",
                                null,
                            )
                        }
                        PopupMode.URL -> {
                            val target = url?.trim().orEmpty()
                            val targetScheme = Uri.parse(target).scheme?.lowercase()
                            if (targetScheme == "http" || targetScheme == "https") {
                                loadUrl(target)
                            } else {
                                isLoading = false
                            }
                        }
                        PopupMode.CARD -> Unit
                    }
                }
            },
            onRelease = { webView ->
                onWebViewRelease(webView)
                webView.stopLoading()
                if (mode == PopupMode.HTML) {
                    webView.removeJavascriptInterface("FlowGate")
                }
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            },
        )

        if (isLoading && progress in 0..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter),
            )
        }
    }

    pendingExternalUrl?.let { targetUrl ->
        ExternalLinkConfirmDialog(
            targetUrl = targetUrl,
            onConfirm = {
                pendingExternalUrl = null
                openUrl(context, targetUrl)
            },
            onDismiss = { pendingExternalUrl = null },
        )
    }
}

private fun forbiddenResponse(): WebResourceResponse =
    WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )

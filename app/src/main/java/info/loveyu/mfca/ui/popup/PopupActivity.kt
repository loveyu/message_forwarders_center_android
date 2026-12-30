package info.loveyu.mfca.ui.popup

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import info.loveyu.mfca.ui.component.sanitizeHttpUrl
import info.loveyu.mfca.ui.theme.MfcaTheme

/**
 * 通用透明卡片弹窗 Activity。
 *
 * 同时支持 `card`（JSON 卡片）、`html`（内联网页）与 `url`（完整网页）三种模式。
 */
open class PopupActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REQUEST_JSON = "popup_request_json"
        const val EXTRA_REQUEST_FILE = "popup_request_file"
    }

    private var currentRequest by mutableStateOf<PopupRequest?>(null)
    private var requestFilePath: String? = null
    private var resultSent = false
    private var webViewRef: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 暂不立即删文件，避免屏幕旋转重建 Activity 时读不到大请求临时文件
        val request = parseRequest(intent, consumeFile = false)
        requestFilePath = intent?.getStringExtra(EXTRA_REQUEST_FILE)
        if (request == null) {
            PopupManager.deleteRequestFile(this, requestFilePath)
            finish()
            return
        }
        PopupManager.cancelFallbackNotification(this, request)
        currentRequest = request
        renderContent()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val wv = webViewRef
                    if (wv != null && wv.canGoBack()) {
                        wv.goBack()
                    } else if (currentRequest?.dismissible != false) {
                        finishWithDismiss()
                    }
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val request = parseRequest(intent, consumeFile = false) ?: return
        val newFilePath = intent.getStringExtra(EXTRA_REQUEST_FILE)
        if (requestFilePath != null && requestFilePath != newFilePath) {
            PopupManager.deleteRequestFile(this, requestFilePath)
        }
        requestFilePath = newFilePath
        PopupManager.cancelFallbackNotification(this, request)
        // 新请求覆盖前先结束旧请求的等待状态，避免旧 waitForResult 调用方干等到超时
        if (!resultSent) {
            currentRequest?.let { old ->
                PopupResultBus.emitResult(
                    this,
                    PopupResult(requestId = old.requestId, dismissed = true),
                )
            }
        }
        resultSent = false
        currentRequest = request
    }

    override fun onDestroy() {
        if (isFinishing) {
            PopupManager.deleteRequestFile(this, requestFilePath)
            if (!resultSent) {
                currentRequest?.let { req ->
                    PopupResultBus.emitResult(
                        this,
                        PopupResult(requestId = req.requestId, dismissed = true),
                    )
                }
            }
        }
        webViewRef = null
        super.onDestroy()
    }

    // ── Rendering ──

    private fun renderContent() {
        setContent {
            MfcaTheme {
                val request = currentRequest ?: return@MfcaTheme
                PopupDialogContent(
                    request = request,
                    onWebViewReady = { webViewRef = it },
                    onWebViewRelease = { wv -> if (webViewRef === wv) webViewRef = null },
                    onReloadWebView = { webViewRef?.reload() },
                    onOpenExternalUrl = { url ->
                        val safeUrl = sanitizeHttpUrl(url)
                        if (safeUrl != null) {
                            runCatching {
                                startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                            }
                        }
                    },
                    onResult = ::finishWithResult,
                    onDismiss = ::finishWithDismiss,
                )
            }
        }
    }

    // ── Result helpers ──

    protected fun parseRequest(intent: Intent?, consumeFile: Boolean = true): PopupRequest? =
        PopupManager.readRequestFromIntent(this, intent, consumeFile = consumeFile)

    private fun finishWithResult(result: PopupResult) {
        if (resultSent) return
        resultSent = true
        PopupResultBus.emitResult(this, result)
        finish()
    }

    private fun finishWithDismiss() {
        val req = currentRequest
        if (req != null) {
            finishWithResult(PopupResult(requestId = req.requestId, dismissed = true))
        } else {
            finish()
        }
    }
}

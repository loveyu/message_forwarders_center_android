package info.loveyu.mfca.ui.popup

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.theme.MfcaTheme

/**
 * 通用透明卡片弹窗 Activity。
 *
 * 同时支持 `card`（JSON 卡片）、`html`（内联网页）与 `url`（完整网页）三种模式。
 */
open class PopupActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REQUEST_JSON = "popup_request_json"
    }

    private var currentRequest by mutableStateOf<PopupRequest?>(null)
    private var resultSent = false
    private var webViewRef: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = parseRequest(intent)
        if (request == null) {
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
        val request = parseRequest(intent) ?: return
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
        if (!resultSent && isFinishing) {
            currentRequest?.let { req ->
                PopupResultBus.emitResult(
                    this,
                    PopupResult(requestId = req.requestId, dismissed = true),
                )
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
                val isWebMode = request.mode == PopupMode.HTML || request.mode == PopupMode.URL
                var currentUrl by remember(request.requestId) { mutableStateOf(request.url.orEmpty()) }
                val displayTitle =
                    when {
                        request.title.isNotBlank() -> request.title
                        request.mode == PopupMode.URL -> Uri.parse(currentUrl).host ?: currentUrl
                        else -> "FlowGate"
                    }

                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.55f))
                            .imePadding()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                if (request.dismissible) finishWithDismiss()
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        tonalElevation = 8.dp,
                        shadowElevation = 12.dp,
                        color = MaterialTheme.colorScheme.surface,
                        modifier =
                            Modifier
                                .padding(horizontal = if (isWebMode) 12.dp else 24.dp, vertical = 24.dp)
                                .widthIn(max = 560.dp)
                                .fillMaxWidth()
                                .then(if (isWebMode) Modifier.fillMaxHeight(0.84f) else Modifier)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    // 消费卡片内部点击，防止穿透关闭遮罩
                                },
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            // 顶部标题栏
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (request.mode == PopupMode.URL) {
                                    IconButton(onClick = { webViewRef?.reload() }) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = "刷新",
                                        )
                                    }
                                    if (currentUrl.isNotBlank()) {
                                        TextButton(
                                            onClick = {
                                                val parsed = Uri.parse(currentUrl)
                                                val scheme = parsed.scheme?.lowercase()
                                                if (scheme == "http" || scheme == "https") {
                                                    runCatching {
                                                        startActivity(
                                                            Intent(Intent.ACTION_VIEW, parsed).apply {
                                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                            },
                                                        )
                                                    }
                                                }
                                            },
                                        ) {
                                            Text("浏览器")
                                        }
                                    }
                                }
                                IconButton(onClick = { finishWithDismiss() }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "关闭",
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                            // 主体内容
                            key(request.requestId) {
                                when (request.mode) {
                                    PopupMode.CARD -> {
                                        PopupCardView(
                                            request = request,
                                            onAction = { actionId, inputs ->
                                                finishWithResult(
                                                    PopupResult(
                                                        requestId = request.requestId,
                                                        actionId = actionId,
                                                        inputs = inputs,
                                                        dismissed = false,
                                                    ),
                                                )
                                            },
                                            onDismiss = { finishWithDismiss() },
                                        )
                                    }
                                    PopupMode.HTML, PopupMode.URL -> {
                                        PopupWebView(
                                            mode = request.mode,
                                            html = request.html,
                                            url = request.url,
                                            onWebViewReady = { webViewRef = it },
                                            onWebViewRelease = { wv ->
                                                if (webViewRef === wv) webViewRef = null
                                            },
                                            onUrlChanged = { currentUrl = it },
                                            onResolve = { data ->
                                                finishWithResult(
                                                    PopupResult(
                                                        requestId = request.requestId,
                                                        actionId = "resolve",
                                                        data = data,
                                                        dismissed = false,
                                                    ),
                                                )
                                            },
                                            onClose = { finishWithDismiss() },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ── Result helpers ──

    private fun parseRequest(intent: Intent?): PopupRequest? {
        val json = intent?.getStringExtra(EXTRA_REQUEST_JSON) ?: return null
        return runCatching { PopupRequest.fromJsonString(json) }.getOrNull()
    }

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

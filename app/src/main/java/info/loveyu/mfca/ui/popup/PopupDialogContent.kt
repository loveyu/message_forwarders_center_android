package info.loveyu.mfca.ui.popup

import android.net.Uri
import android.webkit.WebView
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
import androidx.compose.runtime.Composable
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

/** 透明卡片弹窗主体视图，承接 `card` / `html` / `url` 三种展示模式。 */
@Composable
internal fun PopupDialogContent(
    request: PopupRequest,
    onWebViewReady: (WebView) -> Unit,
    onWebViewRelease: (WebView) -> Unit,
    onReloadWebView: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onResult: (PopupResult) -> Unit,
    onDismiss: () -> Unit,
) {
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
                    if (request.dismissible) onDismiss()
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
                        IconButton(onClick = onReloadWebView) {
                            Icon(imageVector = Icons.Default.Refresh, contentDescription = "刷新")
                        }
                        if (currentUrl.isNotBlank()) {
                            TextButton(onClick = { onOpenExternalUrl(currentUrl) }) {
                                Text("浏览器")
                            }
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(imageVector = Icons.Default.Close, contentDescription = "关闭")
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                key(request.requestId) {
                    when (request.mode) {
                        PopupMode.CARD -> {
                            PopupCardView(
                                request = request,
                                onAction = { actionId, inputs ->
                                    onResult(
                                        PopupResult(
                                            requestId = request.requestId,
                                            actionId = actionId,
                                            inputs = inputs,
                                            dismissed = false,
                                        ),
                                    )
                                },
                                onDismiss = onDismiss,
                            )
                        }
                        PopupMode.HTML, PopupMode.URL -> {
                            PopupWebView(
                                mode = request.mode,
                                html = request.html,
                                url = request.url,
                                onWebViewReady = onWebViewReady,
                                onWebViewRelease = onWebViewRelease,
                                onUrlChanged = { currentUrl = it },
                                onResolve = { data ->
                                    onResult(
                                        PopupResult(
                                            requestId = request.requestId,
                                            actionId = "resolve",
                                            data = data,
                                            dismissed = false,
                                        ),
                                    )
                                },
                                onClose = onDismiss,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

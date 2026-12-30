@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.clipboard

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.ExternalLinkConfirmDialog
import info.loveyu.mfca.ui.component.MarkdownContent
import info.loveyu.mfca.ui.component.SyntaxLanguage
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.component.openUrl
import info.loveyu.mfca.ui.component.rememberAsyncHighlightedCode
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 剪贴板预览页面：JSON/YAML/Markdown 使用离线原生双主题渲染，HTML 使用无 JS 沙箱 WebView。 */
class ClipboardPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recordId = intent.getLongExtra("record_id", -1)
        setContent { MfcaTheme { ClipboardPreviewScreen(recordId = recordId, onBack = { finish() }) } }
    }

    companion object {
        fun start(context: Context, recordId: Long) {
            context.startActivity(
                Intent(context, ClipboardPreviewActivity::class.java).apply {
                    putExtra("record_id", recordId)
                },
            )
        }

        fun hasPreview(contentType: String): Boolean {
            return contentType in setOf("html", "markdown", "json", "yaml")
        }
    }
}

@Composable
private fun ClipboardPreviewScreen(recordId: Long, onBack: () -> Unit) {
    val context = LocalContext.current
    val dbHelper = remember { ClipboardHistoryDbHelper.getInstance(context) }
    var record by remember { mutableStateOf<ClipboardRecord?>(null) }
    var isLoading by remember(recordId) { mutableStateOf(recordId > 0) }

    LaunchedEffect(recordId) {
        if (recordId > 0) {
            record = withContext(Dispatchers.IO) { dbHelper.queryById(recordId) }
        }
        isLoading = false
    }

    val r = record
    if (r == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("预览") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                )
            },
        ) { padding ->
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading) {
                    CircularProgressIndicator()
                } else {
                    Text("记录不存在或已删除", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        return
    }

    val isNativeCode = r.contentType == "json" || r.contentType == "yaml"
    val isHtml = r.contentType == "html"
    val prettyJsonOrNull by
        produceState<String?>(
            initialValue =
                if (r.contentType == "json" && r.content.length <= 16_384) {
                    info.loveyu.mfca.util.formatStrictJsonOrNull(r.content)
                } else {
                    null
                },
            r.content,
            r.contentType,
        ) {
            if (r.contentType == "json" && r.content.length > 16_384) {
                value = withContext(Dispatchers.Default) { info.loveyu.mfca.util.formatStrictJsonOrNull(r.content) }
            }
        }
    val displayCode = if (r.contentType == "json") prettyJsonOrNull ?: r.content else r.content

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (r.contentType) {
                            "html" -> "HTML 预览"
                            "json" -> "JSON 预览"
                            "yaml" -> "YAML 预览"
                            else -> "Markdown 预览"
                        },
                        maxLines = 1,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (!isHtml) {
                        IconButton(
                            onClick = { copyTextSafely(context, "剪贴板预览", displayCode, "已复制") },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "复制")
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (isNativeCode) {
            val lang =
                when {
                    r.contentType == "yaml" -> SyntaxLanguage.YAML
                    prettyJsonOrNull != null -> SyntaxLanguage.JSON
                    else -> SyntaxLanguage.PLAIN
                }
            val highlighted = rememberAsyncHighlightedCode(displayCode, lang)
            SelectionContainer {
                Text(
                    text = highlighted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    modifier =
                        Modifier.fillMaxSize()
                            .padding(padding)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp),
                )
            }
        } else if (!isHtml) {
            MarkdownContent(
                content = r.content,
                onOpenUrl = { url -> openUrl(context, url) },
                onCopyCode = { code -> copyTextSafely(context, "剪贴板代码", code, "已复制代码") },
                modifier =
                    Modifier.fillMaxSize()
                        .padding(padding)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        } else {
            val isDark = LocalIsDarkTheme.current
            val previewHtml = remember(r.content, isDark) { htmlToPreviewHtml(r.content, isDark) }
            var pendingHtmlUrl by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(r.id) { pendingHtmlUrl = null }
            AndroidView(
                factory = { ctx ->
                    createPreviewWebView(ctx, previewHtml) { url -> pendingHtmlUrl = url }
                },
                update = { webView ->
                    if (webView.tag != previewHtml) {
                        webView.tag = previewHtml
                        webView.loadDataWithBaseURL(null, previewHtml, "text/html", "UTF-8", null)
                    }
                },
                onRelease = { webView ->
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.removeAllViews()
                    webView.destroy()
                },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
            pendingHtmlUrl?.let { targetUrl ->
                ExternalLinkConfirmDialog(
                    targetUrl = targetUrl,
                    onConfirm = {
                        pendingHtmlUrl = null
                        openUrl(context, targetUrl)
                    },
                    onDismiss = { pendingHtmlUrl = null },
                )
            }
        }
    }
}

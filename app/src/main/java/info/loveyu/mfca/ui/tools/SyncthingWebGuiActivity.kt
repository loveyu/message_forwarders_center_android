@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.ui.theme.MfcaTheme

/**
 * Syncthing 内嵌 Web GUI 页面：直连本机 `http://127.0.0.1:<guiPort>`，
 * 复用原生 Web GUI 的全部目录/设备配置能力，避免维护冗余原生表单。
 */
class SyncthingWebGuiActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_GUI_PORT = "gui_port"

        fun createIntent(context: Context, guiPort: Int): Intent =
            Intent(context, SyncthingWebGuiActivity::class.java).apply {
                putExtra(EXTRA_GUI_PORT, guiPort)
            }
    }

    private var webView: WebView? = null
    private var loading by mutableStateOf(true)
    private var errorText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val guiPort =
            intent.getIntExtra(EXTRA_GUI_PORT, SyncthingPaths.DEFAULT_GUI_PORT)
                .takeIf { it in 1024..65535 }
                ?: SyncthingPaths.DEFAULT_GUI_PORT
        val targetUrl = "http://127.0.0.1:$guiPort/"
        val isDark =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val wv = webView
                    if (wv != null && wv.canGoBack()) wv.goBack() else finish()
                }
            },
        )

        setContent {
            MfcaTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("Syncthing Web GUI (:$guiPort)") },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                }
                            },
                            actions = {
                                IconButton(
                                    onClick = {
                                        errorText = null
                                        loading = true
                                        webView?.loadUrl(targetUrl)
                                    },
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "刷新")
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx -> createWebView(ctx, targetUrl, guiPort, isDark).also { webView = it } },
                            onRelease = { view ->
                                // 统一在 Compose 退出组合时先脱离父容器再销毁，避免与 Activity.onDestroy 重复销毁
                                (view.parent as? ViewGroup)?.removeView(view)
                                view.stopLoading()
                                view.destroy()
                                if (webView === view) webView = null
                            },
                        )
                        if (loading) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
                            )
                        }
                        val err = errorText
                        if (err != null) {
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = MaterialTheme.colorScheme.surface,
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxSize().padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                                ) {
                                    Text("无法连接本地 Syncthing Web GUI", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = "地址: $targetUrl\n原因: $err",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                    Button(
                                        onClick = {
                                            errorText = null
                                            loading = true
                                            webView?.loadUrl(targetUrl)
                                        },
                                    ) { Text("重试") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, url: String, guiPort: Int, isDark: Boolean): WebView =
        WebView(context).apply {
            setBackgroundColor(if (isDark) Color.parseColor("#121212") else Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                settings.isAlgorithmicDarkeningAllowed = isDark
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                settings.forceDark = if (isDark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
            }
            webViewClient =
                object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val reqUri = request?.url ?: return false
                        val scheme = reqUri.scheme?.lowercase().orEmpty()
                        val isLocalGui =
                            scheme == "http" &&
                                (reqUri.host == "127.0.0.1" || reqUri.host.equals("localhost", ignoreCase = true)) &&
                                reqUri.port == guiPort
                        if (isLocalGui) return false
                        val safeUrl = info.loveyu.mfca.ui.component.sanitizeHttpUrl(reqUri.toString())
                        if (safeUrl != null) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(safeUrl))) }
                        }
                        return true
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        loading = true
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        loading = false
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            loading = false
                            errorText = error?.description?.toString()?.takeIf { it.isNotBlank() } ?: "连接失败"
                        }
                    }
                }
            loadUrl(url)
        }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }
}

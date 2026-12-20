@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.m2m.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 只读查看指定 m2m 候选配置的缓存 YAML 原文。 */
class M2mYamlViewerActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_CANDIDATE_NAME = "candidate_name"

        fun intent(context: Context, candidateName: String): Intent =
            Intent(context, M2mYamlViewerActivity::class.java)
                .putExtra(EXTRA_CANDIDATE_NAME, candidateName)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val candidateName =
            intent.getStringExtra(EXTRA_CANDIDATE_NAME)?.takeIf { it.isNotBlank() }
                ?: run {
                    finish()
                    return
                }
        setContent { MfcaTheme { M2mYamlViewerScreen(candidateName, onBack = ::finish) } }
    }
}

@Composable
private fun M2mYamlViewerScreen(candidateName: String, onBack: () -> Unit) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var content by remember { mutableStateOf<String?>(null) }
    var metaText by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(candidateName) {
        loading = true
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    val file = M2mConfigCacheManager.getCachedSourceFile(context, candidateName)
                        ?: error("该配置尚未下载缓存，请先下载后再查看")
                    val text = file.readText(Charsets.UTF_8)
                    val lines = text.lines().size
                    val size = M2mTrafficStatsCollector.formatBytes(file.length())
                    text to "$size · $lines 行 · ${file.name}"
                }
            }
        result
            .onSuccess { (text, meta) ->
                content = text
                metaText = meta
                errorText = null
            }
            .onFailure { e ->
                content = null
                errorText = e.message ?: "读取 YAML 失败"
            }
        loading = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(text = candidateName, style = MaterialTheme.typography.titleMedium)
                        if (metaText.isNotBlank()) {
                            Text(
                                text = metaText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    val text = content
                    if (text != null) {
                        IconButton(
                            onClick = {
                                val cm =
                                    context.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(candidateName, text))
                                Toast.makeText(context, "已复制 YAML", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "复制 YAML")
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (loading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                return@Column
            }
            val err = errorText
            if (err != null) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                return@Column
            }
            val text = content.orEmpty()
            SelectionContainer {
                Text(
                    text = text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier =
                        Modifier.fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                )
            }
        }
    }
}

@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.tools.NetProxyConfig
import info.loveyu.mfca.tools.NetProxyMode
import info.loveyu.mfca.ui.component.SyntaxLanguage
import info.loveyu.mfca.ui.component.rememberAsyncHighlightedCode

/** 网络工具通用 Scaffold，保持与现有工具页面视觉一致。 */
@Composable
internal fun NetToolScaffold(
    title: String,
    onBack: () -> Unit,
    copyLabel: String? = null,
    copyText: String? = null,
    content: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit,
) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (!copyText.isNullOrBlank()) {
                        IconButton(onClick = { copyToolText(context, copyLabel ?: title, copyText) }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "复制输出")
                        }
                    }
                },
            )
        },
        content = content,
    )
}

/** 统一代理配置卡片：直连 / M2M 本地代理 / 自定义 HTTP 或 SOCKS5 代理。 */
@Composable
internal fun NetProxySelectorCard(
    config: NetProxyConfig,
    onChange: (NetProxyConfig) -> Unit,
    enabled: Boolean = true,
    note: String? = null,
) {
    val m2mPort = M2mManager.getLocalProxyPort()
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "代理设置",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                val statusText =
                    when (config.mode) {
                        NetProxyMode.DIRECT -> "直连"
                        NetProxyMode.M2M -> if (m2mPort > 0) "127.0.0.1:$m2mPort" else "M2M 未运行"
                        NetProxyMode.CUSTOM -> config.customUrl.ifBlank { "待填写" }
                    }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        if (config.mode == NetProxyMode.M2M && m2mPort <= 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NetProxyMode.entries.forEach { mode ->
                    FilterChip(
                        selected = config.mode == mode,
                        enabled = enabled,
                        onClick = { onChange(config.copy(mode = mode)) },
                        label = { Text(mode.label) },
                    )
                }
            }
            if (config.mode == NetProxyMode.CUSTOM) {
                OutlinedTextField(
                    value = config.customUrl,
                    onValueChange = { onChange(config.copy(customUrl = it)) },
                    label = { Text("代理地址 (http:// 或 socks5://)") },
                    placeholder = { Text("socks5://127.0.0.1:1080") },
                    singleLine = true,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!note.isNullOrBlank()) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 等宽字体、可横向滚动、可选中的终端输出卡片。 */
@Composable
internal fun MonospaceOutputCard(
    title: String,
    text: String,
    placeholder: String = "暂无输出",
    syntaxLanguage: SyntaxLanguage = SyntaxLanguage.PLAIN,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                if (text.isNotEmpty() && syntaxLanguage != SyntaxLanguage.PLAIN) {
                    val highlighted = rememberAsyncHighlightedCode(text, syntaxLanguage)
                    Text(
                        text = highlighted,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    )
                } else {
                    Text(
                        text = text.ifEmpty { placeholder },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color =
                            if (text.isEmpty()) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}

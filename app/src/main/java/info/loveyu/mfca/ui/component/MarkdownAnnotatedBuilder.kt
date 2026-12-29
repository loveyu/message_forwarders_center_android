package info.loveyu.mfca.ui.component

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme

/** Markdown 原生双主题渲染调色板。 */
internal data class MarkdownStyleColors(
    val text: Color,
    val mutedText: Color,
    val link: Color,
    val nonClickableLink: Color,
    val inlineCodeBg: Color,
    val inlineCodeFg: Color,
    val quoteBar: Color,
    val quoteBg: Color,
    val divider: Color,
    val tableHeaderBg: Color,
    val tableStripeBg: Color,
    val tableBorder: Color,
)

@Composable
internal fun rememberMarkdownColors(): MarkdownStyleColors {
    val cs = MaterialTheme.colorScheme
    val isDark = LocalIsDarkTheme.current
    return remember(cs, isDark) {
        MarkdownStyleColors(
            text = cs.onSurface,
            mutedText = cs.onSurfaceVariant,
            link = cs.primary,
            nonClickableLink = cs.secondary,
            inlineCodeBg = if (isDark) Color(0xFF28303B) else Color(0xFFE8EEF5),
            inlineCodeFg = if (isDark) Color(0xFFE6EDF3) else Color(0xFF24292F),
            quoteBar = cs.primary.copy(alpha = 0.65f),
            quoteBg = cs.surfaceContainerHigh.copy(alpha = 0.55f),
            divider = cs.outlineVariant.copy(alpha = 0.7f),
            tableHeaderBg = cs.surfaceContainerHigh,
            tableStripeBg = cs.surfaceContainerLow.copy(alpha = 0.55f),
            tableBorder = cs.outlineVariant.copy(alpha = 0.65f),
        )
    }
}

/** 将 Markdown 行内节点列表构建为支持粗斜体、删除线、行内代码与可点击链接的 [AnnotatedString]。 */
internal fun buildMarkdownAnnotatedString(
    inlines: List<MarkdownInline>,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    appendInlines(inlines, colors, onOpenUrl)
}

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<MarkdownInline>,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
) {
    val linkStyle =
        TextLinkStyles(
            style = SpanStyle(color = colors.link, textDecoration = TextDecoration.Underline),
        )
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Code -> {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        background = colors.inlineCodeBg,
                        color = colors.inlineCodeFg,
                    ),
                ) {
                    // 仅对短行内代码加不可断空格垫边，超长标识符不加垫边避免提前整段换行留白
                    if (node.code.length <= 24) append("\u00A0${node.code}\u00A0")
                    else append(node.code)
                }
            }
            is MarkdownInline.Bold -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    appendInlines(node.children, colors, onOpenUrl)
                }
            }
            is MarkdownInline.Italic -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    appendInlines(node.children, colors, onOpenUrl)
                }
            }
            is MarkdownInline.BoldItalic -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontStyle = FontStyle.Italic)) {
                    appendInlines(node.children, colors, onOpenUrl)
                }
            }
            is MarkdownInline.Strike -> {
                withStyle(
                    SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.mutedText),
                ) {
                    appendInlines(node.children, colors, onOpenUrl)
                }
            }
            is MarkdownInline.Link -> {
                val url = node.url
                if (url != null) {
                    val start = length
                    appendInlines(node.children, colors, onOpenUrl)
                    if (length > start) {
                        addLink(
                            LinkAnnotation.Clickable(tag = "md_url", styles = linkStyle) { onOpenUrl(url) },
                            start = start,
                            end = length,
                        )
                    }
                } else {
                    withStyle(SpanStyle(color = colors.nonClickableLink)) {
                        appendInlines(node.children, colors, onOpenUrl)
                    }
                }
            }
        }
    }
}

/** 外部超链接二次确认弹窗（用于 Markdown 与 HTML 预览防隐藏链接风险）：展示真实域名[:端口]、@ userinfo 与明文 HTTP 警示及完整可滚动 URL。 */
@Composable
internal fun ExternalLinkConfirmDialog(
    targetUrl: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val parsedUri = remember(targetUrl) { runCatching { Uri.parse(targetUrl) }.getOrNull() }
    val hostWithPort =
        remember(parsedUri) {
            val host = parsedUri?.host?.takeIf { it.isNotBlank() } ?: return@remember null
            val port = parsedUri.port
            if (port > 0) "$host:$port" else host
        }
    val hasUserInfo = !parsedUri?.userInfo.isNullOrBlank()
    val isInsecureHttp = parsedUri?.scheme.equals("http", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认打开链接") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text =
                        if (hostWithPort != null) "即将跳转至：$hostWithPort"
                        else "请核对即将打开的完整链接：",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (hasUserInfo) {
                    Text(
                        text = "警告：链接包含用户信息（@），请仔细核对上方真实域名",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (isInsecureHttp) {
                    Text(
                        text = "注意：该链接为非加密 HTTP 协议",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = targetUrl,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = 18.sp,
                                ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier =
                                Modifier.heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("继续打开") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

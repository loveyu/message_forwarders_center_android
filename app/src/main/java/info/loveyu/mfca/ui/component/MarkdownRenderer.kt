package info.loveyu.mfca.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val ASYNC_PARSE_THRESHOLD = 16_384

@Composable
internal fun rememberParsedMarkdown(content: String): List<MarkdownBlock> {
    if (content.length <= ASYNC_PARSE_THRESHOLD) {
        return remember(content) { MarkdownParser.parse(content) }
    }
    var blocks by remember(content) {
        mutableStateOf<List<MarkdownBlock>>(listOf(MarkdownBlock.PlainFallback(content)))
    }
    LaunchedEffect(content) {
        blocks = withContext(Dispatchers.Default) { MarkdownParser.parse(content) }
    }
    return blocks
}

/** 零依赖原生双主题 Markdown 渲染组件：支持标题、列表、引用、代码块、GFM 表格与带二次确认的可点击链接。 */
@Composable
fun MarkdownContent(
    content: String,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val blocks = rememberParsedMarkdown(content)
    val colors = rememberMarkdownColors()
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(content) { pendingUrl = null }
    val requestOpenUrl = remember { { url: String -> pendingUrl = url } }

    SelectionContainer(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Heading -> MarkdownHeadingView(block, colors, requestOpenUrl)
                    is MarkdownBlock.Paragraph -> {
                        val text =
                            remember(block, colors, requestOpenUrl) {
                                buildMarkdownAnnotatedString(block.inlines, colors, requestOpenUrl)
                            }
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp),
                            color = colors.text,
                        )
                    }
                    is MarkdownBlock.BlockQuote -> MarkdownBlockQuoteView(block, colors, requestOpenUrl)
                    is MarkdownBlock.ListItem -> MarkdownListItemView(block, colors, requestOpenUrl)
                    is MarkdownBlock.CodeBlock -> MarkdownCodeBlockCard(block.language, block.code, onCopyCode)
                    is MarkdownBlock.Table -> MarkdownTableView(block, colors, requestOpenUrl)
                    MarkdownBlock.Divider ->
                        HorizontalDivider(color = colors.divider, modifier = Modifier.padding(vertical = 4.dp))
                    is MarkdownBlock.PlainFallback -> {
                        Text(
                            text = buildLinkedContent(block.text, colors.link, requestOpenUrl),
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                            color = colors.text,
                        )
                    }
                }
            }
        }
    }

    pendingUrl?.let { targetUrl ->
        MarkdownLinkConfirmDialog(
            targetUrl = targetUrl,
            onConfirm = {
                pendingUrl = null
                onOpenUrl(targetUrl)
            },
            onDismiss = { pendingUrl = null },
        )
    }
}

@Composable
private fun MarkdownHeadingView(
    block: MarkdownBlock.Heading,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
) {
    val fontSize =
        when (block.level) {
            1 -> 20.sp
            2 -> 17.5.sp
            3 -> 16.sp
            4 -> 15.sp
            else -> 14.sp
        }
    val lineHeight =
        when (block.level) {
            1 -> 28.sp
            2 -> 25.sp
            3 -> 23.sp
            else -> 21.sp
        }
    val text =
        remember(block, colors, onOpenUrl) {
            buildMarkdownAnnotatedString(block.inlines, colors, onOpenUrl)
        }
    Column(modifier = Modifier.fillMaxWidth().padding(top = if (block.level <= 2) 6.dp else 4.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = fontSize, lineHeight = lineHeight),
            fontWeight = FontWeight.Bold,
            color = if (block.level >= 5) colors.mutedText else colors.text,
        )
        if (block.level <= 2) {
            Spacer(Modifier.height(4.dp))
            HorizontalDivider(color = colors.divider.copy(alpha = 0.6f))
        }
    }
}

@Composable
private fun MarkdownBlockQuoteView(
    block: MarkdownBlock.BlockQuote,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
) {
    val text =
        remember(block, colors, onOpenUrl) {
            buildMarkdownAnnotatedString(block.inlines, colors, onOpenUrl)
        }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.quoteBg,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                modifier =
                    Modifier.width(3.5.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
                        .background(colors.quoteBar),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                color = colors.mutedText,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun MarkdownListItemView(
    block: MarkdownBlock.ListItem,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
) {
    val text =
        remember(block, colors, onOpenUrl) {
            buildMarkdownAnnotatedString(block.inlines, colors, onOpenUrl)
        }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = (block.depth * 14).dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (block.checked != null) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = if (block.checked) colors.link else Color.Transparent,
                border =
                    if (block.checked) null else BorderStroke(1.5.dp, colors.mutedText.copy(alpha = 0.7f)),
                modifier = Modifier.padding(top = 4.dp, end = 7.dp).size(15.dp),
            ) {
                if (block.checked) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
            }
        } else {
            Text(
                text = block.marker,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp),
                fontWeight = FontWeight.Medium,
                color = colors.mutedText,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
    }
}

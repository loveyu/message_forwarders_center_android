package info.loveyu.mfca.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ── Markdown 围栏代码块卡片 ──

@Composable
internal fun MarkdownCodeBlockCard(
    language: String,
    code: String,
    onCopyCode: (String) -> Unit,
) {
    val syntaxLang =
        when (language.lowercase()) {
            "json",
            "jsonc" -> SyntaxLanguage.JSON
            "yaml",
            "yml" -> SyntaxLanguage.YAML
            else -> SyntaxLanguage.PLAIN
        }
    val highlighted = rememberAsyncHighlightedCode(code, syntaxLang)
    val badgeText = language.uppercase().ifBlank { "CODE" }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier =
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .clickable { onCopyCode(code) }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = "复制代码",
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = "复制",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = highlighted,
                style =
                    MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        lineHeight = 18.5.sp,
                    ),
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
            )
        }
    }
}

// ── Markdown GFM 表格（支持自适应列宽与横向滚动） ──

@Composable
internal fun MarkdownTableView(
    table: MarkdownBlock.Table,
    colors: MarkdownStyleColors,
    onOpenUrl: (String) -> Unit,
) {
    val baseColWidths = remember(table) { computeTableColumnWidths(table) }
    val scrollState = rememberScrollState()

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val dividerTotal = (baseColWidths.size - 1).coerceAtLeast(0) * 0.75f
        val availableWidth = (maxWidth.value - 1.5f - dividerTotal).coerceAtLeast(0f)
        val colWidths =
            remember(baseColWidths, availableWidth) {
                val baseTotal = baseColWidths.sumOf { it.value.toDouble() }.toFloat()
                if (baseTotal > 0f && baseTotal < availableWidth) {
                    val scale = availableWidth / baseTotal
                    baseColWidths.map { (it.value * scale).dp }
                } else {
                    baseColWidths
                }
            }

        val totalTableWidth =
            remember(colWidths, dividerTotal) {
                (colWidths.sumOf { it.value.toDouble() }.toFloat() + dividerTotal).dp
            }

        val isScrollable = scrollState.maxValue > 0
        val showFooterHint = isScrollable || table.truncatedRows > 0

        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.75.dp, colors.tableBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.horizontalScroll(scrollState)) {
                    // 表头行
                    MarkdownTableRow(
                        cells = table.headers,
                        alignments = table.alignments,
                        colWidths = colWidths,
                        colors = colors,
                        isHeader = true,
                        rowBg = colors.tableHeaderBg,
                        onOpenUrl = onOpenUrl,
                    )
                    // 数据行
                    table.rows.forEachIndexed { rowIndex, rowCells ->
                        HorizontalDivider(
                            thickness = 0.75.dp,
                            color = colors.tableBorder,
                            modifier = Modifier.width(totalTableWidth),
                        )
                        val stripeBg =
                            if (rowIndex % 2 == 1) colors.tableStripeBg else MaterialTheme.colorScheme.surface
                        MarkdownTableRow(
                            cells = rowCells,
                            alignments = table.alignments,
                            colWidths = colWidths,
                            colors = colors,
                            isHeader = false,
                            rowBg = stripeBg,
                            onOpenUrl = onOpenUrl,
                        )
                    }
                }
                if (showFooterHint) {
                    HorizontalDivider(thickness = 0.75.dp, color = colors.tableBorder)
                    val hintText =
                        buildList {
                            if (isScrollable) add("共 ${table.headers.size} 列 · 左右滑动查看")
                            if (table.truncatedRows > 0) add("已省略其余 ${table.truncatedRows} 行（切原文可查看全部）")
                        }.joinToString("  |  ")
                    Text(
                        text = hintText,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedText,
                        modifier =
                            Modifier.fillMaxWidth()
                                .background(colors.tableHeaderBg.copy(alpha = 0.6f))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownTableRow(
    cells: List<List<MarkdownInline>>,
    alignments: List<TableAlignment>,
    colWidths: List<Dp>,
    colors: MarkdownStyleColors,
    isHeader: Boolean,
    rowBg: androidx.compose.ui.graphics.Color,
    onOpenUrl: (String) -> Unit,
) {
    Row(modifier = Modifier.height(IntrinsicSize.Min).background(rowBg)) {
        colWidths.forEachIndexed { colIndex, width ->
            if (colIndex > 0) {
                Box(
                    modifier =
                        Modifier.width(0.75.dp)
                            .fillMaxHeight()
                            .background(colors.tableBorder.copy(alpha = 0.75f)),
                )
            }
            val cellInlines = cells.getOrElse(colIndex) { emptyList() }
            val text =
                remember(cellInlines, colors, onOpenUrl) {
                    buildMarkdownAnnotatedString(cellInlines, colors, onOpenUrl)
                }
            val textAlign =
                when (alignments.getOrElse(colIndex) { TableAlignment.LEFT }) {
                    TableAlignment.CENTER -> TextAlign.Center
                    TableAlignment.RIGHT -> TextAlign.End
                    TableAlignment.LEFT -> TextAlign.Start
                }
            Text(
                text = text,
                style =
                    MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                textAlign = textAlign,
                color = colors.text,
                modifier = Modifier.width(width).padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
}

/** 按列内文本视觉宽度估算合理列宽（短列紧凑、长列限宽自动折行，避免 8 列大表挤成竖排）。 */
private fun computeTableColumnWidths(table: MarkdownBlock.Table): List<Dp> {
    val colCount = table.headers.size
    return List(colCount) { col ->
        var maxUnits = visualUnits(inlinesToPlainText(table.headers[col]))
        for (row in table.rows) {
            val cell = row.getOrNull(col) ?: continue
            val units = visualUnits(inlinesToPlainText(cell))
            if (units > maxUnits) maxUnits = units
        }
        val dpValue = (maxUnits * 7.5f + 24f).coerceIn(72f, 240f)
        dpValue.dp
    }
}

private fun inlinesToPlainText(inlines: List<MarkdownInline>): String = buildString {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Code -> append(node.code)
            is MarkdownInline.Bold -> append(inlinesToPlainText(node.children))
            is MarkdownInline.Italic -> append(inlinesToPlainText(node.children))
            is MarkdownInline.BoldItalic -> append(inlinesToPlainText(node.children))
            is MarkdownInline.Strike -> append(inlinesToPlainText(node.children))
            is MarkdownInline.Link -> append(inlinesToPlainText(node.children))
        }
    }
}

private fun visualUnits(text: String): Int {
    var units = 0
    for (ch in text) {
        units += if (ch.code > 0x7F) 2 else 1
        if (units >= 32) return 32
    }
    return units
}

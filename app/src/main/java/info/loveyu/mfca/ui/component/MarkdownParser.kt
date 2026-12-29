package info.loveyu.mfca.ui.component

// ── Markdown AST 模型 ──

internal enum class TableAlignment {
    LEFT,
    CENTER,
    RIGHT,
}

internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock

    data class CodeBlock(val language: String, val code: String) : MarkdownBlock

    data class BlockQuote(val inlines: List<MarkdownInline>) : MarkdownBlock

    data class ListItem(
        val depth: Int,
        val marker: String,
        val checked: Boolean?,
        val inlines: List<MarkdownInline>,
    ) : MarkdownBlock

    data class Table(
        val headers: List<List<MarkdownInline>>,
        val alignments: List<TableAlignment>,
        val rows: List<List<List<MarkdownInline>>>,
        val truncatedRows: Int = 0,
    ) : MarkdownBlock

    data object Divider : MarkdownBlock

    data class PlainFallback(val text: String) : MarkdownBlock
}

internal sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline

    data class Code(val code: String) : MarkdownInline

    data class Bold(val children: List<MarkdownInline>) : MarkdownInline

    data class Italic(val children: List<MarkdownInline>) : MarkdownInline

    data class BoldItalic(val children: List<MarkdownInline>) : MarkdownInline

    data class Strike(val children: List<MarkdownInline>) : MarkdownInline

    data class Link(val children: List<MarkdownInline>, val url: String?) : MarkdownInline
}

/**
 * 零依赖离线 GFM 子集块级解析器。
 *
 * 支持 ATX 标题、围栏代码块、GFM 表格（含列对齐与 `\|` 转义）、引用块、多级无序/有序/任务列表与分割线，
 * 行内语法委托给 [MarkdownInlineParser]。
 */
internal object MarkdownParser {
    internal const val MAX_MARKDOWN_CHARS = 100_000
    internal const val MAX_BLOCKS = 1_500
    internal const val MAX_TABLE_ROWS = 200
    internal const val MAX_TABLE_COLS = 24
    internal const val MAX_TABLE_CELLS = 2_000

    private val FENCE_START_REGEX = Regex("""^\s{0,3}(`{3,}|~{3,})\s*([^\s`~]*).*$""")
    private val HEADING_REGEX = Regex("""^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
    private val HR_REGEX = Regex("""^\s{0,3}([-*_])(?:\s*\1){2,}\s*$""")
    private val QUOTE_REGEX = Regex("""^\s{0,3}>\s?(.*)$""")
    private val UNORDERED_LIST_REGEX = Regex("""^(\s*)[-*+]\s+(.*)$""")
    private val ORDERED_LIST_REGEX = Regex("""^(\s*)(\d{1,4})[.)]\s+(.*)$""")
    private val TASK_PREFIX_REGEX = Regex("""^\[([ xX])\]\s+(.*)$""")
    private val TABLE_SEP_REGEX =
        Regex("""^\s*\|?\s*:?-{3,}:?\s*(?:\|\s*:?-{3,}:?\s*)*\|?\s*$""")
    private val SUMMARY_HEADING_REGEX = Regex("""^#{1,6}\s+""")
    private val SUMMARY_QUOTE_REGEX = Regex("""^>\s*""")
    private val SUMMARY_TASK_REGEX = Regex("""^[-*+]\s+\[[ xX]\]\s+""")
    private val SUMMARY_LIST_REGEX = Regex("""^[-*+]\s+""")
    private val SUMMARY_IMAGE_REGEX = Regex("""!\[([^\]]*)\]\([^)]*\)""")
    private val SUMMARY_NESTED_LINK_REGEX = Regex("""\[(\[[^\]\r\n]+\][^\]\r\n]*)\]\([^)]*\)""")
    private val SUMMARY_LINK_REGEX = Regex("""\[([^\]]+)\]\([^)]*\)""")

    fun parseInlines(text: String): List<MarkdownInline> = MarkdownInlineParser.parseInlines(text)

    fun sanitizeLinkUrl(rawUrl: String): String? = MarkdownInlineParser.sanitizeLinkUrl(rawUrl)

    fun parse(raw: String): List<MarkdownBlock> {
        if (raw.isEmpty()) return emptyList()
        if (raw.length > MAX_MARKDOWN_CHARS) return listOf(MarkdownBlock.PlainFallback(raw))

        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0

        while (i < lines.size) {
            if (blocks.size >= MAX_BLOCKS) {
                val rest = lines.subList(i, lines.size).joinToString("\n")
                if (rest.isNotBlank()) blocks.add(MarkdownBlock.PlainFallback(rest))
                break
            }
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            val fenceMatch = FENCE_START_REGEX.matchEntire(line)
            if (fenceMatch != null) {
                val fence = fenceMatch.groupValues[1]
                val lang = fenceMatch.groupValues[2].lowercase()
                val fenceChar = fence[0]
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size) {
                    val trimmed = lines[i].trim()
                    if (trimmed.length >= fence.length && trimmed.all { it == fenceChar }) {
                        i++
                        break
                    }
                    codeLines.add(lines[i])
                    i++
                }
                blocks.add(MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n")))
                continue
            }

            if (i + 1 < lines.size && isTableStart(line, lines[i + 1])) {
                val headerCells = splitTableRow(line).take(MAX_TABLE_COLS)
                val sepCells = splitTableRow(lines[i + 1])
                val colCount = headerCells.size.coerceAtLeast(1)
                val maxRowsByCells = (MAX_TABLE_CELLS / colCount).coerceIn(1, MAX_TABLE_ROWS)
                val alignments =
                    List(colCount) { idx -> parseAlignment(sepCells.getOrNull(idx).orEmpty()) }
                val headers = headerCells.map { parseInlines(it) }
                val rows = mutableListOf<List<List<MarkdownInline>>>()
                var truncatedRows = 0
                i += 2
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    if (FENCE_START_REGEX.matches(lines[i]) || HEADING_REGEX.matches(lines[i])) break
                    if (rows.size < maxRowsByCells) {
                        val rawCells = splitTableRow(lines[i])
                        rows.add(
                            List(colCount) { idx -> parseInlines(rawCells.getOrNull(idx).orEmpty()) },
                        )
                    } else {
                        truncatedRows++
                    }
                    i++
                }
                blocks.add(MarkdownBlock.Table(headers, alignments, rows, truncatedRows))
                continue
            }

            val headingMatch = HEADING_REGEX.matchEntire(line)
            if (headingMatch != null) {
                blocks.add(
                    MarkdownBlock.Heading(
                        level = headingMatch.groupValues[1].length,
                        inlines = parseInlines(headingMatch.groupValues[2]),
                    ),
                )
                i++
                continue
            }

            if (HR_REGEX.matches(line)) {
                blocks.add(MarkdownBlock.Divider)
                i++
                continue
            }

            if (QUOTE_REGEX.matches(line)) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size) {
                    val qm = QUOTE_REGEX.matchEntire(lines[i]) ?: break
                    quoteLines.add(qm.groupValues[1])
                    i++
                }
                blocks.add(MarkdownBlock.BlockQuote(parseInlines(quoteLines.joinToString("\n"))))
                continue
            }

            val ulMatch = UNORDERED_LIST_REGEX.matchEntire(line)
            if (ulMatch != null) {
                val depth = (ulMatch.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(4)
                val body = ulMatch.groupValues[2]
                val taskMatch = TASK_PREFIX_REGEX.matchEntire(body)
                if (taskMatch != null) {
                    val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
                    blocks.add(
                        MarkdownBlock.ListItem(depth, "", checked, parseInlines(taskMatch.groupValues[2])),
                    )
                } else {
                    val bullet =
                        when (depth) {
                            0 -> "•"
                            1 -> "◦"
                            else -> "▪"
                        }
                    blocks.add(MarkdownBlock.ListItem(depth, bullet, null, parseInlines(body)))
                }
                i++
                continue
            }

            val olMatch = ORDERED_LIST_REGEX.matchEntire(line)
            if (olMatch != null) {
                val depth = (olMatch.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(4)
                blocks.add(
                    MarkdownBlock.ListItem(
                        depth = depth,
                        marker = "${olMatch.groupValues[2]}.",
                        checked = null,
                        inlines = parseInlines(olMatch.groupValues[3]),
                    ),
                )
                i++
                continue
            }

            val paraLines = mutableListOf(line)
            i++
            while (i < lines.size && lines[i].isNotBlank()) {
                if (isBlockStarter(lines, i)) break
                paraLines.add(lines[i])
                i++
            }
            blocks.add(MarkdownBlock.Paragraph(parseInlines(paraLines.joinToString("\n"))))
        }
        return blocks
    }

    // ── 块级辅助与列表摘要 ──

    private fun isBlockStarter(lines: List<String>, index: Int): Boolean {
        val line = lines[index]
        return FENCE_START_REGEX.matches(line) ||
            HEADING_REGEX.matches(line) ||
            HR_REGEX.matches(line) ||
            QUOTE_REGEX.matches(line) ||
            UNORDERED_LIST_REGEX.matches(line) ||
            ORDERED_LIST_REGEX.matches(line) ||
            (index + 1 < lines.size && isTableStart(line, lines[index + 1]))
    }

    private fun isTableStart(headerLine: String, sepLine: String): Boolean {
        if (!headerLine.contains('|') || !sepLine.contains('-')) return false
        if (!TABLE_SEP_REGEX.matches(sepLine)) return false
        return splitTableRow(headerLine).isNotEmpty() && splitTableRow(sepLine).isNotEmpty()
    }

    internal fun splitTableRow(line: String): List<String> {
        var trimmed = line.trim()
        if (trimmed.startsWith('|')) trimmed = trimmed.substring(1)
        if (trimmed.endsWith('|') && !trimmed.endsWith("\\|")) {
            trimmed = trimmed.substring(0, trimmed.length - 1)
        }
        val cells = mutableListOf<String>()
        val current = StringBuilder()
        var inCode = false
        var idx = 0
        while (idx < trimmed.length) {
            val ch = trimmed[idx]
            if (ch == '\\' && idx + 1 < trimmed.length && trimmed[idx + 1] == '|') {
                current.append('|')
                idx += 2
                continue
            }
            if (ch == '`') {
                inCode = !inCode
                current.append(ch)
                idx++
                continue
            }
            if (ch == '|' && !inCode) {
                cells.add(current.toString().trim())
                current.clear()
                idx++
                continue
            }
            current.append(ch)
            idx++
        }
        cells.add(current.toString().trim())
        return cells
    }

    private fun parseAlignment(cell: String): TableAlignment {
        val t = cell.trim()
        return when {
            t.startsWith(':') && t.endsWith(':') -> TableAlignment.CENTER
            t.endsWith(':') -> TableAlignment.RIGHT
            else -> TableAlignment.LEFT
        }
    }

    /** 将 Markdown 文本轻度转为可读纯文本摘要，供列表卡片前 3 行清晰预览。 */
    fun toPlainSummary(raw: String): String {
        return raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { line ->
                line.trimStart()
                    .replace(SUMMARY_HEADING_REGEX, "")
                    .replace(SUMMARY_QUOTE_REGEX, "")
                    .replace(SUMMARY_TASK_REGEX, "")
                    .replace(SUMMARY_LIST_REGEX, "• ")
                    .replace(SUMMARY_IMAGE_REGEX, "[$1]")
                    .replace(SUMMARY_NESTED_LINK_REGEX, "$1")
                    .replace(SUMMARY_LINK_REGEX, "$1")
                    .replace("**", "")
                    .replace("~~", "")
                    .replace("`", "")
                    .trimEnd()
            }
            .filter { it.isNotBlank() && !HR_REGEX.matches(it) && !TABLE_SEP_REGEX.matches(it) }
            .take(5)
            .joinToString("\n")
            .ifBlank { raw }
    }
}

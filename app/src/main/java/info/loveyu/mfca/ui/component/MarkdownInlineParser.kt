package info.loveyu.mfca.ui.component

/**
 * Markdown 单遍线性行内解析器。
 *
 * 优先保护行内代码与转义字符，兼容嵌套方括号链接、裸 URL 自动链接与安全协议白名单，
 * 不对单 `_` 做斜体解析以避免误伤代码中的 `snake_case` 标识符。
 */
internal object MarkdownInlineParser {
    private const val MAX_INLINE_DEPTH = 6
    private val ESCAPABLE_CHARS = setOf('\\', '`', '*', '_', '[', ']', '(', ')', '#', '~', '|', '>', '-')
    private val CASE_INSENSITIVE_URL_REGEX =
        Regex("""https?://[^\u0000-\u0020\u007F-\uFFFF<>"{}|\\^`\[\]]+""", RegexOption.IGNORE_CASE)

    fun parseInlines(text: String, depth: Int = 0): List<MarkdownInline> {
        if (text.isEmpty()) return emptyList()
        if (depth >= MAX_INLINE_DEPTH) return listOf(MarkdownInline.Text(text))

        val result = mutableListOf<MarkdownInline>()
        val buf = StringBuilder()

        fun flushBuf() {
            if (buf.isNotEmpty()) {
                result.add(MarkdownInline.Text(buf.toString()))
                buf.clear()
            }
        }

        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]

            if (ch == '\\' && i + 1 < n && text[i + 1] in ESCAPABLE_CHARS) {
                buf.append(text[i + 1])
                i += 2
                continue
            }

            if (ch == '`') {
                var tickCount = 1
                while (i + tickCount < n && text[i + tickCount] == '`') tickCount++
                val delim = "`".repeat(tickCount)
                val closeIdx = text.indexOf(delim, i + tickCount)
                if (closeIdx > i + tickCount) {
                    flushBuf()
                    result.add(MarkdownInline.Code(text.substring(i + tickCount, closeIdx)))
                    i = closeIdx + tickCount
                    continue
                }
            }

            if (ch == '!' && i + 1 < n && text[i + 1] == '[') {
                val parsed = parseLinkAt(text, i + 1)
                if (parsed != null) {
                    flushBuf()
                    val label = parsed.label.ifBlank { "图片" }
                    result.add(MarkdownInline.Text("[$label]"))
                    i = parsed.nextIndex
                    continue
                }
            }

            if (ch == '[') {
                val parsed = parseLinkAt(text, i)
                if (parsed != null) {
                    flushBuf()
                    val safeUrl = sanitizeLinkUrl(parsed.url)
                    result.add(MarkdownInline.Link(parseInlines(parsed.label, depth + 1), safeUrl))
                    i = parsed.nextIndex
                    continue
                }
            }

            if (
                (ch == 'h' || ch == 'H') &&
                    (text.startsWith("https://", i, ignoreCase = true) ||
                        text.startsWith("http://", i, ignoreCase = true))
            ) {
                val match = CASE_INSENSITIVE_URL_REGEX.matchAt(text, i)
                if (match != null) {
                    val cleaned = match.value.trimEnd(',', '.', ';', '!', '?', ':', ')', '\'', '"')
                    val safeUrl = sanitizeLinkUrl(cleaned)
                    if (safeUrl != null && cleaned.length > 8) {
                        flushBuf()
                        result.add(
                            MarkdownInline.Link(listOf(MarkdownInline.Text(cleaned)), safeUrl),
                        )
                        i += cleaned.length
                        continue
                    }
                }
            }

            if (text.startsWith("***", i)) {
                val closeIdx = findClosingDelimiter(text, "***", i + 3)
                if (closeIdx > i + 3) {
                    flushBuf()
                    result.add(
                        MarkdownInline.BoldItalic(
                            parseInlines(text.substring(i + 3, closeIdx), depth + 1),
                        ),
                    )
                    i = closeIdx + 3
                    continue
                }
            }

            if (text.startsWith("**", i)) {
                val closeIdx = findClosingDelimiter(text, "**", i + 2)
                if (closeIdx > i + 2) {
                    flushBuf()
                    result.add(
                        MarkdownInline.Bold(parseInlines(text.substring(i + 2, closeIdx), depth + 1)),
                    )
                    i = closeIdx + 2
                    continue
                }
            }

            if (text.startsWith("~~", i)) {
                val closeIdx = findClosingDelimiter(text, "~~", i + 2)
                if (closeIdx > i + 2) {
                    flushBuf()
                    result.add(
                        MarkdownInline.Strike(parseInlines(text.substring(i + 2, closeIdx), depth + 1)),
                    )
                    i = closeIdx + 2
                    continue
                }
            }

            if (ch == '*' && i + 1 < n && !text[i + 1].isWhitespace() && text[i + 1] != '*') {
                val closeIdx = findSingleStarClose(text, i + 1)
                if (closeIdx > i + 1) {
                    flushBuf()
                    result.add(
                        MarkdownInline.Italic(parseInlines(text.substring(i + 1, closeIdx), depth + 1)),
                    )
                    i = closeIdx + 1
                    continue
                }
            }

            buf.append(ch)
            i++
        }
        flushBuf()
        return result
    }

    fun sanitizeLinkUrl(rawUrl: String): String? {
        val url = rawUrl.trim()
        val schemePrefixLen =
            when {
                url.startsWith("https://", ignoreCase = true) -> 8
                url.startsWith("http://", ignoreCase = true) -> 7
                else -> return null
            }
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
        val afterScheme = url.substring(schemePrefixLen)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it >= 0) it else afterScheme.length
        }
        val authority = afterScheme.substring(0, authorityEnd)
        val hostPort = authority.substringAfterLast('@')
        val host =
            if (hostPort.startsWith('[')) {
                hostPort.substringAfter('[').substringBefore(']', "")
            } else {
                hostPort.substringBefore(':')
            }
        if (host.isBlank()) return null
        return url
    }

    private data class ParsedLink(val label: String, val url: String, val nextIndex: Int)

    private fun parseLinkAt(text: String, openBracketIdx: Int): ParsedLink? {
        var bracketDepth = 0
        var closeBracket = -1
        var idx = openBracketIdx
        while (idx < text.length) {
            val c = text[idx]
            if (c == '\\' && idx + 1 < text.length) {
                idx += 2
                continue
            }
            if (c == '[') bracketDepth++
            else if (c == ']') {
                bracketDepth--
                if (bracketDepth == 0) {
                    closeBracket = idx
                    break
                }
            }
            if (c == '\n') return null
            idx++
        }
        if (closeBracket < 0 || closeBracket + 1 >= text.length || text[closeBracket + 1] != '(') {
            return null
        }
        var parenDepth = 0
        var closeParen = -1
        idx = closeBracket + 1
        while (idx < text.length) {
            val c = text[idx]
            if (c == '\\' && idx + 1 < text.length) {
                idx += 2
                continue
            }
            if (c == '(') parenDepth++
            else if (c == ')') {
                parenDepth--
                if (parenDepth == 0) {
                    closeParen = idx
                    break
                }
            }
            if (c == '\n') return null
            idx++
        }
        if (closeParen < 0) return null
        val label = text.substring(openBracketIdx + 1, closeBracket)
        val url = text.substring(closeBracket + 2, closeParen).trim()
        return ParsedLink(label, url, closeParen + 1)
    }

    private fun skipCodeSpan(text: String, start: Int): Int {
        var tickCount = 1
        while (start + tickCount < text.length && text[start + tickCount] == '`') tickCount++
        val delim = "`".repeat(tickCount)
        val close = text.indexOf(delim, start + tickCount)
        return if (close > start + tickCount) close + tickCount else start + tickCount
    }

    private fun findClosingDelimiter(text: String, delim: String, start: Int): Int {
        var idx = start
        while (idx < text.length) {
            val ch = text[idx]
            if (ch == '\n') return -1
            if (ch == '`') {
                idx = skipCodeSpan(text, idx)
                continue
            }
            if (text.startsWith(delim, idx)) return idx
            idx++
        }
        return -1
    }

    private fun findSingleStarClose(text: String, start: Int): Int {
        var idx = start
        while (idx < text.length) {
            val ch = text[idx]
            if (ch == '\n') return -1
            if (ch == '`') {
                idx = skipCodeSpan(text, idx)
                continue
            }
            if (ch == '*' && !text[idx - 1].isWhitespace()) {
                val nextIsStar = idx + 1 < text.length && text[idx + 1] == '*'
                if (!nextIsStar) return idx
            }
            idx++
        }
        return -1
    }
}

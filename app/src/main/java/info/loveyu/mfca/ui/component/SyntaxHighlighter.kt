package info.loveyu.mfca.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import info.loveyu.mfca.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 支持的原生语法高亮语言类型。 */
enum class SyntaxLanguage {
    AUTO,
    JSON,
    YAML,
    PLAIN,
}

/** 亮/暗双主题语法高亮配色板。 */
internal data class SyntaxColorPalette(
    val key: Color,
    val string: Color,
    val number: Color,
    val keyword: Color,
    val comment: Color,
    val punctuation: Color,
)

private val LightSyntaxPalette =
    SyntaxColorPalette(
        key = Color(0xFF0550AE),
        string = Color(0xFF116329),
        number = Color(0xFF953800),
        keyword = Color(0xFF8250DF),
        comment = Color(0xFF6E7781),
        punctuation = Color(0xFF57606A),
    )

private val DarkSyntaxPalette =
    SyntaxColorPalette(
        key = Color(0xFF79C0FF),
        string = Color(0xFFA5D6A7),
        number = Color(0xFFFFAB70),
        keyword = Color(0xFFD2A8FF),
        comment = Color(0xFF8B949E),
        punctuation = Color(0xFF8B949E),
    )

/**
 * 轻量级、零依赖、支持亮暗双主题的原生语法高亮工具。
 *
 * 面向 JSON / YAML 展示场景采用单遍线性扫描生成 [AnnotatedString]，
 * 兼容 Compose `SelectionContainer` 划选复制；超长文本自动降级为纯文本保证滚动流畅。
 */
object SyntaxHighlighter {

    internal const val MAX_HIGHLIGHT_CHARS = 80_000

    private val NUMBER_REGEX = Regex("""^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$""")
    private val YAML_KEYWORDS = setOf("true", "false", "null", "yes", "no", "on", "off", "~")

    /** 根据当前亮/暗主题与语言生成高亮后的 [AnnotatedString]。 */
    fun highlight(
        text: String,
        language: SyntaxLanguage = SyntaxLanguage.AUTO,
        isDark: Boolean,
    ): AnnotatedString {
        if (text.isEmpty() || text.length > MAX_HIGHLIGHT_CHARS) return AnnotatedString(text)
        val resolved = if (language == SyntaxLanguage.AUTO) detectLanguage(text) else language
        val palette = if (isDark) DarkSyntaxPalette else LightSyntaxPalette
        return when (resolved) {
            SyntaxLanguage.JSON -> highlightJson(text, palette)
            SyntaxLanguage.YAML -> highlightYaml(text, palette)
            SyntaxLanguage.PLAIN,
            SyntaxLanguage.AUTO -> AnnotatedString(text)
        }
    }

    internal fun detectLanguage(text: String): SyntaxLanguage {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return SyntaxLanguage.PLAIN
        if ((trimmed.startsWith("{") && trimmed.trimEnd().endsWith("}")) ||
            (trimmed.startsWith("[") && trimmed.trimEnd().endsWith("]"))
        ) {
            return SyntaxLanguage.JSON
        }
        val sampleLines = trimmed.lineSequence().take(12).map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (sampleLines.any { it == "---" } || sampleLines.count { findYamlColonIndex(it) > 0 } >= 2) {
            return SyntaxLanguage.YAML
        }
        return SyntaxLanguage.PLAIN
    }

    // ── JSON 词法高亮 ──

    private fun highlightJson(text: String, palette: SyntaxColorPalette): AnnotatedString =
        buildAnnotatedString {
            append(text)
            val keyStyle = SpanStyle(color = palette.key, fontWeight = FontWeight.Medium)
            val stringStyle = SpanStyle(color = palette.string)
            val numberStyle = SpanStyle(color = palette.number)
            val keywordStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
            val punctStyle = SpanStyle(color = palette.punctuation)

            val len = text.length
            var i = 0
            while (i < len) {
                val c = text[i]
                when {
                    c == '"' -> {
                        val end = scanJsonStringEnd(text, i)
                        val isKey = nextNonWhitespaceChar(text, end) == ':'
                        addStyle(if (isKey) keyStyle else stringStyle, i, end)
                        i = end
                    }
                    c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',' -> {
                        addStyle(punctStyle, i, i + 1)
                        i++
                    }
                    c == '-' || c.isDigit() -> {
                        val end = scanJsonNumberEnd(text, i)
                        if (end > i) {
                            addStyle(numberStyle, i, end)
                            i = end
                        } else {
                            i++
                        }
                    }
                    c == 't' && matchWord(text, i, "true") -> {
                        addStyle(keywordStyle, i, i + 4)
                        i += 4
                    }
                    c == 'f' && matchWord(text, i, "false") -> {
                        addStyle(keywordStyle, i, i + 5)
                        i += 5
                    }
                    c == 'n' && matchWord(text, i, "null") -> {
                        addStyle(keywordStyle, i, i + 4)
                        i += 4
                    }
                    else -> i++
                }
            }
        }

    private fun scanJsonStringEnd(text: String, start: Int): Int {
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                else -> i++
            }
        }
        return text.length
    }

    private fun nextNonWhitespaceChar(text: String, start: Int): Char? {
        var i = start
        while (i < text.length) {
            if (!text[i].isWhitespace()) return text[i]
            i++
        }
        return null
    }

    private fun scanJsonNumberEnd(text: String, start: Int): Int {
        var i = start
        if (text[i] == '-') i++
        val digitsStart = i
        while (i < text.length && text[i].isDigit()) i++
        if (i == digitsStart) return start
        if (i < text.length && text[i] == '.') {
            i++
            while (i < text.length && text[i].isDigit()) i++
        }
        if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
            i++
            if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
            while (i < text.length && text[i].isDigit()) i++
        }
        return i
    }

    private fun matchWord(text: String, start: Int, word: String): Boolean {
        if (!text.regionMatches(start, word, 0, word.length)) return false
        val after = start + word.length
        return after >= text.length || !text[after].isLetterOrDigit()
    }

    // ── YAML 逐行词法高亮 ──

    private fun highlightYaml(text: String, palette: SyntaxColorPalette): AnnotatedString =
        buildAnnotatedString {
            append(text)
            val keyStyle = SpanStyle(color = palette.key, fontWeight = FontWeight.Medium)
            val stringStyle = SpanStyle(color = palette.string)
            val numberStyle = SpanStyle(color = palette.number)
            val keywordStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
            val commentStyle = SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
            val punctStyle = SpanStyle(color = palette.punctuation)

            var lineStart = 0
            while (lineStart <= text.length) {
                val nl = text.indexOf('\n', lineStart)
                val lineEnd = if (nl == -1) text.length else nl
                // 剥离 Windows CRLF 的尾随 \r，避免影响 --- 与独立 - 列表头判定
                val cleanEnd =
                    if (lineEnd > lineStart && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
                val line = text.substring(lineStart, cleanEnd)
                highlightYamlLine(
                    line = line,
                    offset = lineStart,
                    keyStyle = keyStyle,
                    stringStyle = stringStyle,
                    numberStyle = numberStyle,
                    keywordStyle = keywordStyle,
                    commentStyle = commentStyle,
                    punctStyle = punctStyle,
                )
                if (nl == -1) break
                lineStart = nl + 1
            }
        }

    private fun AnnotatedString.Builder.highlightYamlLine(
        line: String,
        offset: Int,
        keyStyle: SpanStyle,
        stringStyle: SpanStyle,
        numberStyle: SpanStyle,
        keywordStyle: SpanStyle,
        commentStyle: SpanStyle,
        punctStyle: SpanStyle,
    ) {
        val indent = line.indexOfFirst { !it.isWhitespace() }
        if (indent < 0) return
        val trimmed = line.substring(indent)
        if (trimmed.startsWith("#")) {
            addStyle(commentStyle, offset + indent, offset + line.length)
            return
        }
        if (trimmed == "---" || trimmed == "...") {
            addStyle(punctStyle, offset + indent, offset + line.length)
            return
        }

        var cursor = indent
        if (line.startsWith("- ", cursor) || (cursor == line.length - 1 && line[cursor] == '-')) {
            addStyle(punctStyle, offset + cursor, offset + cursor + 1)
            cursor++
            while (cursor < line.length && line[cursor] == ' ') cursor++
        }

        val commentIdx = findYamlInlineComment(line, cursor)
        val contentEnd = if (commentIdx >= 0) commentIdx else line.length
        if (commentIdx >= 0) {
            addStyle(commentStyle, offset + commentIdx, offset + line.length)
        }

        val colonIdx = findYamlColonIndex(line, cursor, contentEnd)
        if (colonIdx > cursor) {
            addStyle(keyStyle, offset + cursor, offset + colonIdx)
            addStyle(punctStyle, offset + colonIdx, offset + colonIdx + 1)
            val valStart = line.indexOfFirstFrom(colonIdx + 1, contentEnd) { !it.isWhitespace() }
            if (valStart >= 0) {
                styleYamlScalar(line, offset, valStart, contentEnd, stringStyle, numberStyle, keywordStyle)
            }
        } else if (cursor < contentEnd) {
            styleYamlScalar(line, offset, cursor, contentEnd, stringStyle, numberStyle, keywordStyle)
        }
    }

    private fun AnnotatedString.Builder.styleYamlScalar(
        line: String,
        offset: Int,
        start: Int,
        end: Int,
        stringStyle: SpanStyle,
        numberStyle: SpanStyle,
        keywordStyle: SpanStyle,
    ) {
        var trimmedEnd = end
        while (trimmedEnd > start && line[trimmedEnd - 1].isWhitespace()) trimmedEnd--
        if (trimmedEnd <= start) return
        val token = line.substring(start, trimmedEnd)
        val style =
            when {
                token.startsWith("&") || token.startsWith("*") || token.lowercase() in YAML_KEYWORDS ->
                    keywordStyle
                NUMBER_REGEX.matches(token) -> numberStyle
                else -> stringStyle
            }
        addStyle(style, offset + start, offset + trimmedEnd)
    }

    /** 定位 YAML 键分隔冒号（要求冒号不在引号内，且紧随空白或行尾，避免误判 URL）。 */
    private fun findYamlColonIndex(line: String, start: Int = 0, end: Int = line.length): Int {
        var quote: Char? = null
        var i = start
        while (i < end) {
            val c = line[i]
            if (quote != null) {
                if (c == '\\' && quote == '"') i++
                else if (c == quote) quote = null
            } else {
                when {
                    c == '"' || c == '\'' -> quote = c
                    c == ':' && (i + 1 >= end || line[i + 1].isWhitespace()) -> return i
                }
            }
            i++
        }
        return -1
    }

    private fun findYamlInlineComment(line: String, start: Int): Int {
        var quote: Char? = null
        var i = start
        while (i < line.length) {
            val c = line[i]
            if (quote != null) {
                if (c == '\\' && quote == '"') i++
                else if (c == quote) quote = null
            } else {
                if (c == '"' || c == '\'') quote = c
                else if (c == '#' && (i == start || line[i - 1].isWhitespace())) return i
            }
            i++
        }
        return -1
    }

    private inline fun String.indexOfFirstFrom(start: Int, end: Int, predicate: (Char) -> Boolean): Int {
        for (i in start until end) {
            if (predicate(this[i])) return i
        }
        return -1
    }
}

private const val ASYNC_HIGHLIGHT_THRESHOLD_CHARS = 16_384

/** 记忆化生成适配当前亮/暗主题的高亮文本，避免无关重组时重复解析。 */
@Composable
fun rememberHighlightedCode(
    text: String,
    language: SyntaxLanguage = SyntaxLanguage.AUTO,
): AnnotatedString {
    val isDark = LocalIsDarkTheme.current
    return remember(text, language, isDark) {
        SyntaxHighlighter.highlight(text = text, language = language, isDark = isDark)
    }
}

/**
 * 面向大段配置/代码文本的高亮 Hook：小文本同步返回避免首帧闪烁，
 * 大于 16KB 时切至 [Dispatchers.Default] 异步计算防止阻塞主线程。
 */
@Composable
fun rememberAsyncHighlightedCode(
    text: String,
    language: SyntaxLanguage = SyntaxLanguage.AUTO,
): AnnotatedString {
    val isDark = LocalIsDarkTheme.current
    if (text.length <= ASYNC_HIGHLIGHT_THRESHOLD_CHARS || text.length > SyntaxHighlighter.MAX_HIGHLIGHT_CHARS) {
        return remember(text, language, isDark) {
            SyntaxHighlighter.highlight(text = text, language = language, isDark = isDark)
        }
    }
    var highlighted by remember(text, language, isDark) { mutableStateOf(AnnotatedString(text)) }
    LaunchedEffect(text, language, isDark) {
        highlighted =
            withContext(Dispatchers.Default) {
                SyntaxHighlighter.highlight(text = text, language = language, isDark = isDark)
            }
    }
    return highlighted
}

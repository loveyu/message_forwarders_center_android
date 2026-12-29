package info.loveyu.mfca.clipboard

private const val MAX_DETECT_PREFIX_CHARS = 16 * 1024

private val htmlTagRegex = Regex("</[a-zA-Z][a-zA-Z0-9]*>")
private val fenceLineRegex = Regex("""^\s{0,3}(`{3,}|~{3,})""")
private val yamlKeyLineRegex = Regex("""^[a-zA-Z_][a-zA-Z0-9_.-]*:\s""", RegexOption.MULTILINE)
private val gfmTableSepLineRegex =
    Regex("""^\s*\|?\s*:?-{3,}:?\s*(?:\|\s*:?-{3,}:?\s*)+\|?\s*$""")
private val markdownPatterns =
    listOf(
        Regex("""^\s{0,3}#{1,6}\s+\S""", RegexOption.MULTILINE),
        Regex("""\*\*[^*\r\n]+\*\*"""),
        Regex("""\[[^\]\r\n]+\]\([^)\r\n]+\)"""),
        Regex("""^\s{0,6}[-*+]\s+\S""", RegexOption.MULTILINE),
        Regex("""^\s{0,6}\d{1,3}\.\s+\S""", RegexOption.MULTILINE),
        Regex("""^\s{0,3}>\s+\S""", RegexOption.MULTILINE),
        Regex("""^\s{0,3}(?:`{3,}|~{3,})""", RegexOption.MULTILINE),
        Regex("""^\s*\|.+\|\s*$""", RegexOption.MULTILINE),
        Regex("""`[^`\r\n]+`"""),
    )

internal fun detectContentType(content: String): String {
    val trimmed = content.trimStart()
    if (trimmed.startsWith('<')) {
        if (
            htmlTagRegex.containsMatchIn(trimmed.take(MAX_DETECT_PREFIX_CHARS)) ||
                trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
                trimmed.startsWith("<html", ignoreCase = true)
        ) {
            return "html"
        }
    }
    if (isJsonContent(trimmed)) return "json"
    if (isMarkdownContent(content)) return "markdown"
    if (isYamlContent(trimmed)) return "yaml"
    return "text"
}

internal fun isMarkdownContent(content: String): Boolean {
    // 仅扫描前 16KB 样本并以线性按行检查替代跨行回溯正则，避免超长文本 ReDoS
    val sample =
        if (content.length > MAX_DETECT_PREFIX_CHARS) content.take(MAX_DETECT_PREFIX_CHARS) else content
    if (hasPairedFencedCodeBlock(sample) || hasGfmTable(sample)) {
        return true
    }
    var matchCount = 0
    for (pattern in markdownPatterns) {
        if (pattern.containsMatchIn(sample)) {
            matchCount++
            if (matchCount >= 2) return true
        }
    }
    return false
}

private fun hasPairedFencedCodeBlock(sample: String): Boolean {
    var openChar: Char? = null
    var openLen = 0
    for (rawLine in sample.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        if (openChar == null) {
            val match = fenceLineRegex.find(line) ?: continue
            val fence = match.groupValues[1]
            openChar = fence[0]
            openLen = fence.length
        } else {
            val trimmed = line.trim()
            if (trimmed.length >= openLen && trimmed.all { it == openChar }) {
                return true
            }
        }
    }
    return false
}

private fun hasGfmTable(sample: String): Boolean {
    var prevHasPipe = false
    for (rawLine in sample.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        if (prevHasPipe && line.contains('-') && gfmTableSepLineRegex.matches(line)) {
            return true
        }
        prevHasPipe = line.contains('|')
    }
    return false
}

internal fun isStrictJson(content: String): Boolean = info.loveyu.mfca.util.isStrictJson(content)

private fun isJsonContent(content: String): Boolean = isStrictJson(content)

private fun isYamlContent(content: String): Boolean {
    val trimmed = content.trim().take(MAX_DETECT_PREFIX_CHARS)
    if (trimmed.startsWith('{') || trimmed.startsWith('[') || trimmed.startsWith('<')) return false
    val hasSeparator = trimmed.startsWith("---")
    val keyCount = yamlKeyLineRegex.findAll(trimmed).count()
    return hasSeparator && keyCount >= 1 || keyCount >= 3
}

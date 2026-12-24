package info.loveyu.mfca.pipeline.expression

import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap

private const val MAX_REGEX_CACHE_SIZE = 256
private val compiledRegexCache = ConcurrentHashMap<String, Regex>()

/**
 * 执行正则子串匹配（支持普通正则及 `/pattern/flags`，带轻量编译缓存；非法正则安全返回 false）。
 */
internal fun evaluateRegexMatch(text: String, rawPattern: String): Boolean {
    val trimmed = rawPattern.trim()
    if (trimmed.isEmpty()) return false
    val regex =
        compiledRegexCache[trimmed]
            ?: compileFilterRegex(trimmed)?.also { compiled ->
                if (compiledRegexCache.size >= MAX_REGEX_CACHE_SIZE) {
                    compiledRegexCache.clear()
                }
                compiledRegexCache[trimmed] = compiled
            }
            ?: return false
    return regex.containsMatchIn(text)
}

private fun compileFilterRegex(raw: String): Regex? {
    val (pattern, options) =
        if (raw.startsWith('/')) {
            val lastSlash = raw.lastIndexOf('/')
            if (lastSlash > 0) {
                val body = raw.substring(1, lastSlash)
                val flags = raw.substring(lastSlash + 1)
                val opts =
                    buildSet {
                        if ('i' in flags) add(RegexOption.IGNORE_CASE)
                        if ('m' in flags) add(RegexOption.MULTILINE)
                        if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
                    }
                body to opts
            } else {
                raw to emptySet()
            }
        } else {
            raw to emptySet()
        }
    return try {
        Regex(pattern, options)
    } catch (e: Exception) {
        LogManager.logWarn("EXPR", "Invalid regexMatch pattern '$raw': ${e.message}")
        null
    }
}

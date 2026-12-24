package info.loveyu.mfca.pipeline.expression

import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap

private const val MAX_REGEX_CACHE_SIZE = 256
private val INVALID_REGEX_SENTINEL = Any()
private val compiledRegexCache = ConcurrentHashMap<String, Any>()

/**
 * 执行正则子串匹配（支持普通正则及 `/pattern/flags`，带正/负结果缓存；空正则或非法正则安全返回 false）。
 */
internal fun evaluateRegexMatch(text: String, rawPattern: String): Boolean {
    if (rawPattern.isEmpty()) return false
    val cached = compiledRegexCache[rawPattern]
    val regex =
        when {
            cached is Regex -> cached
            cached === INVALID_REGEX_SENTINEL -> return false
            else -> {
                val compiled = compileRegexPattern(rawPattern, logTag = "EXPR")
                if (compiledRegexCache.size >= MAX_REGEX_CACHE_SIZE) {
                    compiledRegexCache.clear()
                }
                compiledRegexCache[rawPattern] = compiled ?: INVALID_REGEX_SENTINEL
                compiled ?: return false
            }
        }
    return regex.containsMatchIn(text)
}

/**
 * 编译正则表达式，支持普通正则与 `/pattern/flags`（`flags` 仅允许 `i`/`m`/`s`/`u`）。
 *
 * 仅当尾段全部为受支持标志字符且主体非空时才按 `/pattern/flags` 解析，避免误切 `/api/v1/users` 等普通路径；
 * 空模式或 `//` 返回 null，避免匹配所有字符串导致过滤失效。
 */
internal fun compileRegexPattern(raw: String, logTag: String = "EXPR"): Regex? {
    if (raw.isEmpty()) return null
    val (pattern, options) =
        if (raw.startsWith('/')) {
            val lastSlash = raw.lastIndexOf('/')
            val flags = if (lastSlash > 0) raw.substring(lastSlash + 1) else ""
            if (lastSlash > 0 && flags.all { it in "imsu" }) {
                val body = raw.substring(1, lastSlash)
                if (body.isEmpty()) return null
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
    if (pattern.isEmpty()) return null
    return try {
        Regex(pattern, options)
    } catch (e: Exception) {
        LogManager.logWarn(logTag, "Invalid regex pattern '$raw': ${e.message}")
        null
    }
}

/** 清空正则编译缓存（供 [ExpressionEngine.shutdown] 调用）。 */
internal fun clearRegexCache() {
    compiledRegexCache.clear()
}

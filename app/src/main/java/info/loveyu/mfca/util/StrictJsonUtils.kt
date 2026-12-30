package info.loveyu.mfca.util

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 严格 JSON 校验与格式化工具。
 *
 * Android 内置 `org.json.JSONArray` / `JSONObject` 默认采用宽松解析，会将 `[PROD]信息:...`
 * 等方括号开头纯文本误解析为 `JSONArray(["PROD"])` 并静默丢弃后续内容。
 * 本工具强制校验首尾配对、首 token 合法性以及完整消费无残余字符，供规则引擎与 UI 共用。
 */
internal fun parseStrictJsonOrNull(content: String): Any? {
    val trimmed = content.trim()
    if (trimmed.length < 2) return null
    val isObj = trimmed.startsWith('{') && trimmed.endsWith('}')
    val isArr = trimmed.startsWith('[') && trimmed.endsWith(']')
    if (!isObj && !isArr) return null

    // 拦截 org.json 对无引号键或无引号数组元素的宽松解析（如 "[PROD]..."、"{ handler: ... }"）
    // 使用下标扫描避免对 MB 级载荷执行 drop(1) 全量字符串拷贝
    var firstIdx = 1
    while (firstIdx < trimmed.length && trimmed[firstIdx].isWhitespace()) {
        firstIdx++
    }
    if (firstIdx >= trimmed.length) return null
    val innerFirst = trimmed[firstIdx]
    if (isObj && innerFirst != '"' && innerFirst != '}') return null
    if (
        isArr &&
            innerFirst !in charArrayOf('"', '{', '[', '-', ']', 't', 'f', 'n') &&
            !innerFirst.isDigit()
    ) {
        return null
    }
    return try {
        val tokener = JSONTokener(trimmed)
        val parsed = tokener.nextValue()
        val validRoot = (isObj && parsed is JSONObject) || (isArr && parsed is JSONArray)
        if (validRoot && tokener.nextClean() == '\u0000') parsed else null
    } catch (_: Exception) {
        null
    }
}

/** 判断文本是否为严格合法的 JSON 对象或数组。 */
internal fun isStrictJson(content: String): Boolean = parseStrictJsonOrNull(content) != null

/** 严格校验 JSON 后缩进美化并还原 `\/` 为 `/`，非合法 JSON 返回 null（单次解析同时完成校验与格式化）。 */
internal fun formatStrictJsonOrNull(content: String): String? {
    return when (val parsed = parseStrictJsonOrNull(content)) {
        is JSONObject -> parsed.toString(2).replace("\\/", "/")
        is JSONArray -> parsed.toString(2).replace("\\/", "/")
        else -> null
    }
}

/** 严格校验 JSON 后缩进美化并还原 `\/` 为 `/`，非合法 JSON 原样透传。 */
internal fun formatStrictJson(content: String): String = formatStrictJsonOrNull(content) ?: content

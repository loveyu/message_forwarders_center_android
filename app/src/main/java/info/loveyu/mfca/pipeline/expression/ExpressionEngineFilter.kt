package info.loveyu.mfca.pipeline.expression

import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import org.json.JSONObject

internal fun ExpressionEngine.compileFilter(expression: String): CompiledFilter {
    compiledFilters[expression]?.let { return it }
    val compiled = compileFilterUncached(expression)
    if (compiledFilters.size >= maxCompiledFilters) {
        // 简单有界防 OOM 保护：超出上限时回收旧缓存，静态规则会在下次命中时重新编译
        compiledFilters.clear()
    }
    compiledFilters.putIfAbsent(expression, compiled)
    return compiled
}

internal fun compileFilterUncached(
    expression: String,
    redactExpressionInLog: Boolean = false,
): CompiledFilter {
    return try {
        CompiledFilter(expression, parseFilterExpression(expression), null)
    } catch (e: Exception) {
        val safeExpr = if (redactExpressionInLog) "***" else truncateForLog(SensitiveRedactor.redactText(expression))
        LogManager.logWarn("EXPR", "Failed to compile filter: $safeExpr - ${e.message}")
        CompiledFilter(expression, null, e)
    }
}

private fun parseFilterExpression(expression: String): ParsedFilter {
    val tokens = tokenize(expression)
    return parseExpression(tokens)
}

internal fun ExpressionEngine.executeFilter(expression: String, data: ByteArray, headers: Map<String, String>? = null): Boolean {
    val compiled = compileFilter(expression)
    if (compiled.error != null) return false

    val json = try {
        JSONObject(String(data))
    } catch (e: Exception) {
        null
    }

    return evaluateCompiledFilter(compiled.parsed!!, json, data, headers)
}

internal fun ExpressionEngine.executeFilter(expression: String, preParsedJson: JSONObject?, data: ByteArray, headers: Map<String, String>? = null): Boolean {
    val compiled = compileFilter(expression)
    if (compiled.error != null) return false

    val json = preParsedJson ?: try {
        JSONObject(String(data))
    } catch (e: Exception) {
        null
    }

    return evaluateCompiledFilter(compiled.parsed!!, json, data, headers)
}

private fun ExpressionEngine.executeFilterUncached(
    expression: String,
    preParsedJson: JSONObject?,
    data: ByteArray,
    headers: Map<String, String>?,
    redactLiterals: Boolean = false,
): Boolean {
    val compiled = compileFilterUncached(expression, redactExpressionInLog = redactLiterals)
    if (compiled.error != null) return false
    val json = preParsedJson ?: try {
        JSONObject(String(data))
    } catch (e: Exception) {
        null
    }
    return evaluateCompiledFilter(compiled.parsed!!, json, data, headers, redactLiterals = redactLiterals)
}

internal fun ExpressionEngine.executeTwoPhaseFilter(expression: String, data: ByteArray, headers: Map<String, String>? = null): Boolean {
    if (!expression.contains("{")) {
        return executeFilter(expression, data, headers)
    }

    val dataStr = String(data)
    val json = try { JSONObject(dataStr) } catch (_: Exception) { null }
    val resolved = resolveFilterTemplate(expression, dataStr, json, headers ?: emptyMap())
    val hasSensitiveHeaderRef = referencesSensitiveHeaderInTemplate(expression)
    if (LogManager.isDebugEnabled()) {
        LogManager.logDebug(
            "EXPR",
            if (hasSensitiveHeaderRef) {
                "TwoPhaseFilter: original=<redacted sensitive header filter>, resolved=***"
            } else {
                "TwoPhaseFilter: original=${truncateForLog(SensitiveRedactor.redactText(expression.take(1024)))}, resolved=${truncateForLog(SensitiveRedactor.redactText(resolved.take(1024)))}"
            },
        )
    }
    // 动态展开结果随消息内容变化，不写入 compiledFilters 缓存，避免长期运行 OOM 与滞留消息原文
    return executeFilterUncached(resolved, json, data, headers, redactLiterals = hasSensitiveHeaderRef)
}

internal fun ExpressionEngine.executeTwoPhaseFilter(expression: String, preParsedJson: JSONObject?, data: ByteArray, headers: Map<String, String>? = null): Boolean {
    if (!expression.contains("{")) {
        return executeFilter(expression, preParsedJson, data, headers)
    }

    val dataStr = String(data)
    val json = preParsedJson ?: try { JSONObject(dataStr) } catch (_: Exception) { null }
    val resolved = resolveFilterTemplate(expression, dataStr, json, headers ?: emptyMap())
    val hasSensitiveHeaderRef = referencesSensitiveHeaderInTemplate(expression)
    if (LogManager.isDebugEnabled()) {
        LogManager.logDebug(
            "EXPR",
            if (hasSensitiveHeaderRef) {
                "TwoPhaseFilter: original=<redacted sensitive header filter>, resolved=***"
            } else {
                "TwoPhaseFilter: original=${truncateForLog(SensitiveRedactor.redactText(expression.take(1024)))}, resolved=${truncateForLog(SensitiveRedactor.redactText(resolved.take(1024)))}"
            },
        )
    }
    return executeFilterUncached(resolved, json, data, headers, redactLiterals = hasSensitiveHeaderRef)
}

private val HEADER_REF_IN_TEMPLATE_REGEX =
    Regex("""\{\s*(?:(\$?headers)(?:\.([A-Za-z0-9_-]+))?)(?:\s*\|[^}]*)?\s*\}""")

private fun referencesSensitiveHeaderInTemplate(expression: String): Boolean =
    HEADER_REF_IN_TEMPLATE_REGEX.findAll(expression).any { m ->
        val root = m.groupValues[1]
        val key = m.groupValues[2]
        if (key.isEmpty()) {
            root == "headers" || root == "\$headers"
        } else {
            val lower = key.lowercase()
            SensitiveRedactor.isSensitiveHeader(key) ||
                lower == "queryraw" ||
                lower == "x-query-params"
        }
    }

private val REGEX_QUANTIFIER_REGEX = Regex("""^\d+(?:,\d*)?$""")
private val BARE_NUMBER_REGEX = Regex("""^-?\d+(?:\.\d+)?$""")

private fun escapeQuotedLiteral(value: String, quoteChar: Char): String {
    val escapedBackslash = value.replace("\\", "\\\\")
    return if (quoteChar == '\'') {
        escapedBackslash.replace("'", "\\'")
    } else {
        escapedBackslash.replace("\"", "\\\"")
    }
}

internal fun ExpressionEngine.resolveFilterTemplate(
    expression: String,
    dataStr: String,
    json: JSONObject?,
    headers: Map<String, String>,
): String {
    val result = StringBuilder()
    var i = 0
    var inQuote: Char? = null
    while (i < expression.length) {
        val c = expression[i]
        // 引号内保留转义序列，防止 \" / \' 误判引号边界
        if (inQuote != null && c == '\\' && i + 1 < expression.length) {
            result.append(c).append(expression[i + 1])
            i += 2
            continue
        }
        if (c == '"' || c == '\'') {
            inQuote =
                when {
                    inQuote == null -> c
                    inQuote == c -> null
                    else -> inQuote
                }
            result.append(c)
            i++
            continue
        }
        if (c == '}' && i + 1 < expression.length && expression[i + 1] == '}') {
            result.append('}')
            i += 2
            continue
        }
        if (c == '{') {
            if (i + 1 < expression.length && expression[i + 1] == '{') {
                result.append('{')
                i += 2
                continue
            }
            val closeIdx = expression.indexOf('}', i + 1)
            if (closeIdx < 0) {
                result.append(c)
                i++
                continue
            }
            val rawInner = expression.substring(i + 1, closeIdx)
            // 引号内的纯正则量词（如 \d{4}、\w{2,5}）原样保留，不当作模板占位符展开
            if (inQuote != null && REGEX_QUANTIFIER_REGEX.matches(rawInner)) {
                result.append('{').append(rawInner).append('}')
                i = closeIdx + 1
                continue
            }
            val resolved = resolveFormatExpression(rawInner.trim(), dataStr, json, headers)
            if (inQuote != null) {
                result.append(escapeQuotedLiteral(resolved, inQuote))
            } else if (BARE_NUMBER_REGEX.matches(resolved)) {
                result.append(resolved)
            } else {
                result.append('"').append(escapeQuotedLiteral(resolved, '"')).append('"')
            }
            i = closeIdx + 1
        } else {
            result.append(c)
            i++
        }
    }
    return result.toString()
}

internal fun ExpressionEngine.resolvePathValue(path: String, json: JSONObject?, headers: Map<String, String>?): Any? {
    when {
        path.startsWith("\$headers.") -> return getHeaderIgnoreCase(headers, path.substring(9))
        path.startsWith("headers.") -> return getHeaderIgnoreCase(headers, path.substring(8))
    }
    if (json == null) return null
    if (path.startsWith("data.")) {
        return extractPath(json, path.substring(5), headers)
    }
    return extractPath(json, path, headers)
}

private fun compareValues(left: Any?, operator: String, rightStr: String): Boolean {
    val leftNum = (left as? Number)?.toDouble() ?: left?.toString()?.toDoubleOrNull()
    val rightNum = rightStr.toDoubleOrNull()
    return when (operator) {
        "==" -> if (leftNum != null && rightNum != null && left is Number) leftNum == rightNum else left?.toString() == rightStr
        "!=" -> if (leftNum != null && rightNum != null && left is Number) leftNum != rightNum else left?.toString() != rightStr
        ">" -> if (leftNum != null && rightNum != null) leftNum > rightNum else false
        "<" -> if (leftNum != null && rightNum != null) leftNum < rightNum else false
        ">=" -> if (leftNum != null && rightNum != null) leftNum >= rightNum else false
        "<=" -> if (leftNum != null && rightNum != null) leftNum <= rightNum else false
        else -> false
    }
}

internal fun ExpressionEngine.evaluateCompiledFilter(
    filter: ParsedFilter,
    json: JSONObject?,
    data: ByteArray,
    headers: Map<String, String>?,
    redactLiterals: Boolean = false,
): Boolean {
    val debugEnabled = LogManager.isDebugEnabled()
    return when (filter.type) {
        ParsedNodeType.CONSTANT -> filter.constantValue == true
        ParsedNodeType.PATH -> {
            val path = filter.path ?: ""
            val isHeadersPath = path.startsWith("headers.") || path.startsWith("\$headers.")
            if (json == null && !isHeadersPath) return true
            val extracted = resolvePathValue(path, json, headers)
            val result = extracted != null && extracted != JSONObject.NULL
            if (debugEnabled) {
                LogManager.logDebug("EXPR", "Filter PATH [${filter.path}] -> extracted=${redactExpressionValueForLog(path, extracted, headers)}, result=$result")
            }
            result
        }
        ParsedNodeType.COMPARISON -> {
            val path = filter.path ?: ""
            val isHeadersPath = path.startsWith("headers.") || path.startsWith("\$headers.")
            if (json == null && !isHeadersPath) return true
            val extracted = resolvePathValue(path, json, headers)
            val value = filter.value ?: ""

            val result =
                when (filter.operator) {
                    "==" -> extracted?.toString() == value
                    "!=" -> extracted?.toString() != value
                    ">", "<", ">=", "<=" -> compareValues(extracted, filter.operator, value)
                    else -> false
                }
            if (debugEnabled) {
                val safeRight = if (isSensitiveHeaderExpr(path)) "***" else truncateForLog(SensitiveRedactor.redactText(value))
                LogManager.logDebug(
                    "EXPR",
                    "Filter CMP [${filter.path}] ${filter.operator} [$safeRight] -> left=${redactExpressionValueForLog(path, extracted, headers)}, result=$result",
                )
            }
            result
        }
        ParsedNodeType.LITERAL_COMPARISON -> {
            val left = filter.path ?: ""
            val right = filter.value ?: ""
            val leftNum = left.toDoubleOrNull()
            val rightNum = right.toDoubleOrNull()

            val result = when (filter.operator) {
                "==" -> left == right
                "!=" -> left != right
                ">" -> if (leftNum != null && rightNum != null) leftNum > rightNum else left > right
                "<" -> if (leftNum != null && rightNum != null) leftNum < rightNum else left < right
                ">=" -> if (leftNum != null && rightNum != null) leftNum >= rightNum else left >= right
                "<=" -> if (leftNum != null && rightNum != null) leftNum <= rightNum else left <= right
                else -> false
            }
            if (debugEnabled) {
                val safeLeft =
                    if (redactLiterals) "***" else truncateForLog(SensitiveRedactor.redactText(left.take(1024)))
                val safeRight =
                    if (redactLiterals) "***" else truncateForLog(SensitiveRedactor.redactText(right.take(1024)))
                LogManager.logDebug("EXPR", "Filter LITERAL_CMP [$safeLeft] ${filter.operator} [$safeRight] -> result=$result")
            }
            result
        }
        ParsedNodeType.AND -> {
            val left = filter.left?.let { evaluateCompiledFilter(it, json, data, headers, redactLiterals) } ?: true
            if (!left) return false
            val right = filter.right?.let { evaluateCompiledFilter(it, json, data, headers, redactLiterals) } ?: true
            val result = left && right
            if (debugEnabled) {
                LogManager.logDebug("EXPR", "Filter AND -> left=$left, right=$right, result=$result")
            }
            result
        }
        ParsedNodeType.OR -> {
            val left = filter.left?.let { evaluateCompiledFilter(it, json, data, headers, redactLiterals) } ?: false
            if (left) return true
            val right = filter.right?.let { evaluateCompiledFilter(it, json, data, headers, redactLiterals) } ?: false
            val result = left || right
            if (debugEnabled) {
                LogManager.logDebug("EXPR", "Filter OR -> left=$left, right=$right, result=$result")
            }
            result
        }
        ParsedNodeType.NOT -> {
            val operand = filter.left?.let { evaluateCompiledFilter(it, json, data, headers, redactLiterals) } ?: false
            val result = !operand
            if (debugEnabled) {
                LogManager.logDebug("EXPR", "Filter NOT -> operand=$operand, result=$result")
            }
            result
        }
        ParsedNodeType.FUNCTION -> {
            val rawFn = rawDataFunctions[filter.path]
            if (rawFn != null) {
                val evaluatedArgs = (filter.args ?: emptyList()).map { arg ->
                    parseRawArg(arg)
                }.toTypedArray()
                val fnResult = rawFn.invoke(data, evaluatedArgs)
                val result =
                    if (filter.operator != null) {
                        compareValues(fnResult, filter.operator, filter.value ?: "")
                    } else {
                        fnResult == true || (fnResult is Number && fnResult.toLong() != 0L)
                    }
                if (debugEnabled) {
                    val safeArgs =
                        if (redactLiterals) "***"
                        else truncateForLog(SensitiveRedactor.redactText((filter.args?.joinToString(",") ?: "").take(1024)))
                    LogManager.logDebug("EXPR", "Filter RAW_FN [${filter.path}]($safeArgs) -> result=${truncateForLog(fnResult)}")
                }
                return result
            }
            val args = filter.args ?: emptyList()
            val hasNonHeaderJsonArg =
                args.indices.any { idx ->
                    val isIdent =
                        filter.argTypes?.getOrNull(idx) == FilterTokenType.IDENT ||
                            (filter.argTypes == null && filter.argIsLiteral?.getOrNull(idx) != true)
                    if (!isIdent) return@any false
                    val arg = args[idx]
                    !arg.startsWith("headers.") && !arg.startsWith("\$headers.")
                }
            if (json == null && hasNonHeaderJsonArg) return true
            val fnValue =
                evaluateFunctionRaw(
                    name = filter.path ?: "",
                    args = args,
                    argIsLiteral = filter.argIsLiteral,
                    argTypes = filter.argTypes,
                    json = json,
                    headers = headers,
                )
            val result =
                when {
                    fnValue === UNKNOWN_FUNCTION_SENTINEL -> false
                    filter.operator != null -> compareValues(fnValue, filter.operator, filter.value ?: "")
                    else -> fnValue == true || (fnValue is Number && fnValue.toLong() != 0L)
                }
            if (debugEnabled) {
                val safeArgs =
                    if (redactLiterals) "***"
                    else truncateForLog(SensitiveRedactor.redactText((filter.args?.joinToString(",") ?: "").take(1024)))
                LogManager.logDebug("EXPR", "Filter FN [${filter.path}]($safeArgs) -> result=$result")
            }
            result
        }
    }
}

private val UNKNOWN_FUNCTION_SENTINEL = Any()

internal fun ExpressionEngine.evaluateFunctionRaw(
    name: String,
    args: List<String>,
    argIsLiteral: List<Boolean>?,
    json: JSONObject?,
    headers: Map<String, String>?,
    argTypes: List<FilterTokenType>? = null,
): Any? {
    val fn = builtinFunctions[name]
    if (fn == null) {
        LogManager.logWarn("EXPR", "Unknown filter function: $name")
        return UNKNOWN_FUNCTION_SENTINEL
    }
    val evaluatedArgs =
        args.mapIndexed { idx, arg ->
            when (argTypes?.getOrNull(idx)) {
                FilterTokenType.STRING -> arg
                FilterTokenType.NUMBER -> arg.toLongOrNull() ?: arg.toDoubleOrNull() ?: arg
                FilterTokenType.BOOLEAN ->
                    when (arg) {
                        "true" -> true
                        "false" -> false
                        "null" -> null
                        else -> arg
                    }
                FilterTokenType.IDENT -> resolvePathValue(arg, json, headers)
                null ->
                    if (argIsLiteral?.getOrNull(idx) == true) {
                        arg.toLongOrNull() ?: arg.toDoubleOrNull() ?: arg
                    } else {
                        resolvePathValue(arg, json, headers)
                    }
                else -> arg
            }
        }.toTypedArray()
    return fn.invoke(evaluatedArgs)
}

internal fun ExpressionEngine.evaluateFunction(
    name: String,
    args: List<String>,
    json: JSONObject,
    headers: Map<String, String>?,
): Boolean {
    val result = evaluateFunctionRaw(name, args, null, json, headers)
    if (result === UNKNOWN_FUNCTION_SENTINEL) return false
    return result == true || (result is Number && result.toLong() != 0L)
}

internal fun ExpressionEngine.precompileExpressions(expressions: List<String>) {
    expressions.forEach { expr ->
        if (!expr.contains("{")) {
            compileFilter(expr)
        }
    }
}

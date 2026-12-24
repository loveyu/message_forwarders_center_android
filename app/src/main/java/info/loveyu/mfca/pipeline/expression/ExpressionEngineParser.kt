package info.loveyu.mfca.pipeline.expression

private const val MAX_PARSE_DEPTH = 64

internal fun parseExpression(tokens: List<FilterToken>): ParsedFilter {
    if (tokens.isEmpty()) return ParsedFilter(ParsedNodeType.CONSTANT, true)

    val (parsed, remaining) = parseOr(tokens, mutableListOf(), 0)
    if (remaining.isNotEmpty()) {
        throw IllegalArgumentException("Unexpected token in filter expression: '${remaining.first().value}'")
    }
    return parsed
}

internal fun parseOr(
    tokens: List<FilterToken>,
    accumulated: MutableList<FilterToken>,
    depth: Int = 0,
): Pair<ParsedFilter, List<FilterToken>> {
    if (depth > MAX_PARSE_DEPTH) {
        throw IllegalArgumentException("Filter expression nesting depth exceeds $MAX_PARSE_DEPTH")
    }
    var (left, remaining) = parseAnd(tokens, accumulated, depth + 1)

    while (remaining.isNotEmpty() && remaining.first().type == FilterTokenType.LOGICAL && remaining.first().value == "||") {
        remaining = remaining.drop(1)
        val (right, newRemaining) = parseAnd(remaining, mutableListOf(), depth + 1)
        left = ParsedFilter(type = ParsedNodeType.OR, left = left, right = right)
        remaining = newRemaining
    }

    return Pair(left, remaining)
}

internal fun parseAnd(
    tokens: List<FilterToken>,
    accumulated: MutableList<FilterToken>,
    depth: Int = 0,
): Pair<ParsedFilter, List<FilterToken>> {
    if (depth > MAX_PARSE_DEPTH) {
        throw IllegalArgumentException("Filter expression nesting depth exceeds $MAX_PARSE_DEPTH")
    }
    var (left, remaining) = parsePrimary(tokens, accumulated, depth + 1)

    while (remaining.isNotEmpty() && remaining.first().type == FilterTokenType.LOGICAL && remaining.first().value == "&&") {
        remaining = remaining.drop(1)
        val (right, newRemaining) = parsePrimary(remaining, mutableListOf(), depth + 1)
        left = ParsedFilter(type = ParsedNodeType.AND, left = left, right = right)
        remaining = newRemaining
    }

    return Pair(left, remaining)
}

internal fun parsePrimary(
    tokens: List<FilterToken>,
    accumulated: MutableList<FilterToken>,
    depth: Int = 0,
): Pair<ParsedFilter, List<FilterToken>> {
    if (depth > MAX_PARSE_DEPTH) {
        throw IllegalArgumentException("Filter expression nesting depth exceeds $MAX_PARSE_DEPTH")
    }
    if (tokens.isEmpty()) return Pair(ParsedFilter(ParsedNodeType.CONSTANT, true), emptyList())

    val token = tokens.first()
    val remaining = tokens.drop(1)

    return when {
        token.type == FilterTokenType.PAREN && token.value == "(" -> {
            val (expr, rest) = parseOr(remaining, mutableListOf(), depth + 1)
            if (rest.isNotEmpty() && rest.first().type == FilterTokenType.PAREN && rest.first().value == ")") {
                Pair(expr, rest.drop(1))
            } else {
                throw IllegalArgumentException("Unclosed '(' in filter expression")
            }
        }
        token.type == FilterTokenType.NOT -> {
            val (operand, rest) = parsePrimary(remaining, mutableListOf(), depth + 1)
            Pair(ParsedFilter(ParsedNodeType.NOT, left = operand), rest)
        }
        token.type == FilterTokenType.IDENT -> {
            parseComparison(token.value, remaining)
        }
        token.type == FilterTokenType.NUMBER -> {
            parseLiteralComparison(token.value, remaining)
        }
        token.type == FilterTokenType.STRING -> {
            parseLiteralComparison(token.value, remaining)
        }
        token.type == FilterTokenType.BOOLEAN -> {
            Pair(ParsedFilter(ParsedNodeType.CONSTANT, token.value.toBoolean()), remaining)
        }
        else -> Pair(ParsedFilter(ParsedNodeType.CONSTANT, false), remaining)
    }
}

internal fun parseComparison(path: String, tokens: List<FilterToken>): Pair<ParsedFilter, List<FilterToken>> {
    if (tokens.isEmpty()) {
        return Pair(ParsedFilter(ParsedNodeType.PATH, path = path), tokens)
    }

    val op = tokens.first()
    if (op.type == FilterTokenType.OPERATOR) {
        val remaining = tokens.drop(1)
        if (remaining.isNotEmpty()) {
            val value = remaining.first()
            return Pair(
                ParsedFilter(
                    ParsedNodeType.COMPARISON,
                    path = path,
                    operator = op.value,
                    value = value.value,
                ),
                remaining.drop(1),
            )
        }
    }

    if (tokens.isNotEmpty() && tokens.first().type == FilterTokenType.PAREN && tokens.first().value == "(") {
        return parseFunctionCall(path, tokens)
    }

    return Pair(ParsedFilter(ParsedNodeType.PATH, path = path), tokens)
}

internal fun parseLiteralComparison(literalValue: String, tokens: List<FilterToken>): Pair<ParsedFilter, List<FilterToken>> {
    if (tokens.isEmpty()) {
        val numVal = literalValue.toDoubleOrNull()
        return if (numVal != null) {
            Pair(ParsedFilter(ParsedNodeType.CONSTANT, numVal != 0.0), tokens)
        } else {
            Pair(ParsedFilter(ParsedNodeType.CONSTANT, literalValue.isNotEmpty()), tokens)
        }
    }

    val op = tokens.first()
    if (op.type == FilterTokenType.OPERATOR) {
        val remaining = tokens.drop(1)
        if (remaining.isNotEmpty()) {
            val value = remaining.first()
            return Pair(
                ParsedFilter(
                    ParsedNodeType.LITERAL_COMPARISON,
                    path = literalValue,
                    operator = op.value,
                    value = value.value,
                ),
                remaining.drop(1),
            )
        }
    }

    val numVal = literalValue.toDoubleOrNull()
    return if (numVal != null) {
        Pair(ParsedFilter(ParsedNodeType.CONSTANT, numVal != 0.0), tokens)
    } else {
        Pair(ParsedFilter(ParsedNodeType.CONSTANT, literalValue.isNotEmpty()), tokens)
    }
}

internal fun parseFunctionCall(name: String, tokens: List<FilterToken>): Pair<ParsedFilter, List<FilterToken>> {
    var remaining = tokens.drop(1)
    val args = mutableListOf<String>()
    val argIsLiteral = mutableListOf<Boolean>()
    val argTypes = mutableListOf<FilterTokenType>()

    while (remaining.isNotEmpty() && !(remaining.first().type == FilterTokenType.PAREN && remaining.first().value == ")")) {
        val tok = remaining.first()
        when (tok.type) {
            FilterTokenType.IDENT -> {
                args.add(tok.value)
                argIsLiteral.add(false)
                argTypes.add(tok.type)
            }
            FilterTokenType.STRING, FilterTokenType.NUMBER, FilterTokenType.BOOLEAN -> {
                args.add(tok.value)
                argIsLiteral.add(true)
                argTypes.add(tok.type)
            }
            else -> throw IllegalArgumentException("Unexpected token '${tok.value}' in function call '$name'")
        }
        remaining = remaining.drop(1)
        if (remaining.isNotEmpty() && remaining.first().type == FilterTokenType.COMMA) {
            remaining = remaining.drop(1)
        }
    }

    if (remaining.isNotEmpty() && remaining.first().type == FilterTokenType.PAREN && remaining.first().value == ")") {
        remaining = remaining.drop(1)
    } else {
        throw IllegalArgumentException("Unclosed function call '$name'")
    }

    // 支持函数调用后紧跟比较运算符（例如 length(items) > 2）
    var operator: String? = null
    var valueStr: String? = null
    if (remaining.isNotEmpty() && remaining.first().type == FilterTokenType.OPERATOR) {
        val afterOp = remaining.drop(1)
        if (afterOp.isNotEmpty()) {
            operator = remaining.first().value
            valueStr = afterOp.first().value
            remaining = afterOp.drop(1)
        }
    }

    return Pair(
        ParsedFilter(
            ParsedNodeType.FUNCTION,
            path = name,
            operator = operator,
            value = valueStr,
            args = args,
            argIsLiteral = argIsLiteral,
            argTypes = argTypes,
        ),
        remaining,
    )
}

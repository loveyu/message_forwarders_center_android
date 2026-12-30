package info.loveyu.mfca.util

/**
 * 统一敏感信息脱敏与安全文件名工具。
 *
 * 用于日志输出、调试调用链追踪、诊断包导出前的凭据擦除，
 * 以及将外部/配置名称安全转换为单层文件名。
 */
object SensitiveRedactor {

    private const val REDACTED = "***"

    private val URL_USERINFO_REGEX =
        Regex(
            """((?:https?|wss?|mqtts?|tcp|ssl|udp2raw|tls|quic|h3|udp|doh|dot|doq|socks(?:[45][ah]?)?|ss|trojan|vless|vmess|hysteria2|hy2|tuic)://)([^/?#\s'",}\]>\[()]+)@""",
            RegexOption.IGNORE_CASE,
        )

    private val SDNS_STAMP_REGEX =
        Regex("""sdns://[^\s'",}\])]+""", RegexOption.IGNORE_CASE)

    private val QUERY_SECRET_REGEX =
        Regex(
            """([?&#])(token|key|api[_-]?key|api[_-]?secret|secret|secret[_-]?key|private[_-]?key|password|pwd|pass|auth|auth[_-]?token|access[_-]?token|client[_-]?secret|bearer[_-]?token|query[_-]?token[_-]?value|cookie[_-]?token[_-]?value)=([^&\s#'",}\])]+)""",
            RegexOption.IGNORE_CASE,
        )

    private val CLI_SECRET_FLAG_REGEX =
        Regex("""(^|\s)(?:(-k|--key|-p|--password)(\s+|=)(\S+)|(-k)(\S+))""")

    private val BEARER_TOKEN_REGEX =
        Regex("""\b(Bearer\s+)([A-Za-z0-9._~+/=-]{8,})""", RegexOption.IGNORE_CASE)

    private const val YAML_SECRET_KEY_PATTERN =
        "secret|password|token|uuid|psk|auth|authentication|private[_-]?key|api[_-]?key|api[_-]?secret|access[_-]?key|" +
            "pre[_-]?shared[_-]?key|obfs[_-]?password|auth[_-]?str|" +
            "client[_-]?secret|access[_-]?token|bearer[_-]?token|auth[_-]?token|" +
            "passphrase|authorization|proxy[_-]?authorization|cookie|set[_-]?cookie|" +
            "x[_-]?api[_-]?key|x[_-]?gotify[_-]?key|x[_-]?auth[_-]?token|x[_-]?debug[_-]?token|x[_-]?access[_-]?token"

    private val PEM_PRIVATE_KEY_REGEX =
        Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""")

    private val YAML_SECRET_LINE_REGEX =
        Regex(
            """^(\s*)(-\s+)?(["']?(?:$YAML_SECRET_KEY_PATTERN)["']?\s*:\s*)(.*)$""",
            RegexOption.IGNORE_CASE,
        )

    private val YAML_BLOCK_SCALAR_VALUE_REGEX = Regex("""^[|>][+-]?\d*[+-]?$""")

    // 匹配 Clash/mihomo 订阅高频使用的 YAML Flow-Style 单行节点密钥（支持列表值、转义引号与引号键名）
    private val YAML_FLOW_SECRET_REGEX =
        Regex(
            """([{,]\s*["']?(?:$YAML_SECRET_KEY_PATTERN)["']?\s*:\s*)(?:\[[^\]\r\n]*\]|"(?:\\.|[^"\\])*"|'(?:''|[^'])*'|[^,}\r\n]+)""",
            RegexOption.IGNORE_CASE,
        )

    private val SAFE_FILENAME_CHARS_REGEX = Regex("[^a-zA-Z0-9._-]")

    private val QUERY_HEADER_NAMES = setOf("queryraw", "x-query-params")

    private val SENSITIVE_HEADER_NAMES =
        setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "set-cookie",
            "x-api-key",
            "x-gotify-key",
            "x-auth-token",
            "x-debug-token",
            "x-access-token",
        )

    /** 判断指定 Header 名称是否包含敏感凭据。 */
    fun isSensitiveHeader(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower in SENSITIVE_HEADER_NAMES) return true
        return lower.contains("token") ||
            lower.contains("secret") ||
            lower.contains("password") ||
            lower.contains("apikey") ||
            lower.contains("api-key") ||
            lower.contains("cookie") ||
            lower.contains("authorization")
    }

    /** 脱敏 URL 中的 userinfo（含 http/ws/mqtt/dns/socks 等协议）、sdns stamp 与敏感查询参数。 */
    fun redactUrl(url: String): String {
        if (url.isBlank()) return url
        var masked = URL_USERINFO_REGEX.replace(url) { match ->
            "${match.groupValues[1]}$REDACTED@"
        }
        masked = SDNS_STAMP_REGEX.replace(masked, "sdns://$REDACTED")
        masked = QUERY_SECRET_REGEX.replace(masked) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}=$REDACTED"
        }
        return masked
    }

    /** 对任意多值 Header Map（如 OkHttp toMultimap）做脱敏副本。 */
    fun redactHeadersMultimap(headers: Map<String, List<String>>): Map<String, List<String>> {
        if (headers.isEmpty()) return headers
        val result = LinkedHashMap<String, List<String>>(headers.size)
        for ((k, v) in headers) {
            result[k] = if (isSensitiveHeader(k)) listOf(REDACTED) else v
        }
        return result
    }

    /** 对单值 Header Map 做脱敏副本（含 queryRaw / X-Query-Params 值级敏感参数脱敏）。 */
    fun redactHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return headers
        val result = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val lower = k.trim().lowercase()
            result[k] =
                when {
                    isSensitiveHeader(k) -> REDACTED
                    lower in QUERY_HEADER_NAMES -> redactQueryString(v)
                    else -> v
                }
        }
        return result
    }

    /** 对原始查询参数串或 JSON 化的查询参数执行敏感键脱敏。 */
    private fun redactQueryString(raw: String): String {
        if (raw.isBlank()) return raw
        val prefixed = if (raw.startsWith("?")) raw else "?$raw"
        val maskedQuery = QUERY_SECRET_REGEX.replace(prefixed) { m -> "${m.groupValues[1]}${m.groupValues[2]}=$REDACTED" }
        val restored = if (raw.startsWith("?")) maskedQuery else maskedQuery.removePrefix("?")
        return YAML_FLOW_SECRET_REGEX.replace(restored) { m -> "${m.groupValues[1]}\"$REDACTED\"" }
    }

    /** 脱敏命令行参数列表（如 udp2raw `-k <key>`）。 */
    fun redactCliArgs(args: List<String>): String {
        val out = ArrayList<String>(args.size)
        var maskNext = false
        for (arg in args) {
            if (maskNext) {
                out.add(REDACTED)
                maskNext = false
                continue
            }
            when {
                arg == "-k" || arg == "--key" || arg == "-p" || arg == "--password" -> {
                    out.add(arg)
                    maskNext = true
                }
                arg.startsWith("-k") && arg.length > 2 -> out.add("-k$REDACTED")
                arg.startsWith("--key=") -> out.add("--key=$REDACTED")
                arg.startsWith("--password=") -> out.add("--password=$REDACTED")
                else -> out.add(redactUrl(arg))
            }
        }
        return out.joinToString(" ")
    }

    /** 对自由文本日志执行 URL 与 CLI 凭据脱敏。 */
    fun redactText(text: String): String {
        if (text.isBlank()) return text
        var result = redactUrl(text)
        result = CLI_SECRET_FLAG_REGEX.replace(result) { match ->
            if (match.groupValues[5].isNotEmpty()) {
                "${match.groupValues[1]}${match.groupValues[5]}$REDACTED"
            } else {
                "${match.groupValues[1]}${match.groupValues[2]}${match.groupValues[3]}$REDACTED"
            }
        }
        result = BEARER_TOKEN_REGEX.replace(result) { match ->
            "${match.groupValues[1]}$REDACTED"
        }
        return result
    }

    /** 对诊断导出的 YAML 文本执行 PEM 私钥区块、多行块标量、密钥行、Flow-Style 单行节点密钥与 URL 凭据脱敏。 */
    fun redactYamlSecrets(yaml: String): String {
        if (yaml.isBlank()) return yaml
        val pemRedacted = PEM_PRIVATE_KEY_REGEX.replace(yaml, REDACTED)
        val urlRedacted = redactUrl(pemRedacted)
        val lines = urlRedacted.split('\n')
        val out = ArrayList<String>(lines.size)
        var skipBlockIndent: Int? = null
        for (rawLine in lines) {
            val hasCr = rawLine.endsWith('\r')
            val line = if (hasCr) rawLine.dropLast(1) else rawLine
            val cr = if (hasCr) "\r" else ""
            if (skipBlockIndent != null) {
                if (line.isBlank()) {
                    continue
                }
                val indent = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) line.length else it }
                val trimmed = line.substring(indent)
                // 同时覆盖零缩进块序列（如 SnakeYAML / Go yaml.v3 输出 `authentication:\n- "user:pass"`）
                val isSameIndentSequenceItem =
                    indent == skipBlockIndent && (trimmed == "-" || trimmed.startsWith("- "))
                if (indent > skipBlockIndent || isSameIndentSequenceItem) {
                    continue
                }
                skipBlockIndent = null
            }
            val match = YAML_SECRET_LINE_REGEX.matchEntire(line)
            if (match != null) {
                val leading = match.groupValues[1]
                val listPrefix = match.groupValues[2]
                val keyColon = match.groupValues[3]
                val rawVal = match.groupValues[4]
                val valNoComment = rawVal.substringBefore(" #").trim()
                val hasUnclosedFlow =
                    valNoComment.count { it == '[' } > valNoComment.count { it == ']' } ||
                        valNoComment.count { it == '{' } > valNoComment.count { it == '}' }
                if (YAML_BLOCK_SCALAR_VALUE_REGEX.matches(valNoComment) || valNoComment.isEmpty() || hasUnclosedFlow) {
                    skipBlockIndent = leading.length + listPrefix.length
                    out.add("""$leading$listPrefix$keyColon"$REDACTED"$cr""")
                    continue
                }
                out.add("""$leading$listPrefix$keyColon"$REDACTED"$cr""")
                continue
            }
            out.add(rawLine)
        }
        val lineRedacted = out.joinToString("\n")
        return YAML_FLOW_SECRET_REGEX.replace(lineRedacted) { match ->
            "${match.groupValues[1]}\"$REDACTED\""
        }
    }

    /**
     * 将任意名称清洗为安全的单层文件名/目录名，阻断 `.`、`..` 与路径分隔符。
     */
    fun sanitizeSafeFileName(name: String, fallback: String = "unnamed"): String {
        val cleaned = name.trim().replace(SAFE_FILENAME_CHARS_REGEX, "_")
        if (cleaned.isEmpty() || cleaned.all { it == '.' } || cleaned.contains("..")) {
            return fallback
        }
        return cleaned.trimStart('.').ifEmpty { fallback }
    }
}

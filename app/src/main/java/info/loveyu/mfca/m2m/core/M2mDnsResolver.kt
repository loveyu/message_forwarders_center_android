package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.m2m.models.M2mDnsRuleStatus
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.util.network.NetworkChecker
import java.security.MessageDigest

/**
 * 按当前网络条件评估顶层 `m2mDns` 规则，合并生成 mihomo 运行时需要的 hosts、
 * nameserver-policy、自动 DIRECT 规则列表及确定性指纹。
 *
 * 合并优先级：全部网络规则（未配置 when/deny） < 特定网络规则（配置了 when 或 deny）；
 * 同级别内按配置声明顺序后者覆盖前者。
 */
internal object M2mDnsResolver {
    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    fun resolve(context: Context, rules: List<M2mDnsRuleConfig>): M2mEffectiveDnsConfig {
        if (rules.isEmpty()) return M2mEffectiveDnsConfig.EMPTY
        return resolveWithMatcher(rules) { whenCond, denyCond ->
            NetworkChecker.getEnableReason(context, whenCond, denyCond)
        }
    }

    internal fun resolveWithMatcher(
        rules: List<M2mDnsRuleConfig>,
        matcher: (whenCondition: String?, deny: String?) -> NetworkChecker.EnableResult,
    ): M2mEffectiveDnsConfig {
        if (rules.isEmpty()) return M2mEffectiveDnsConfig.EMPTY

        val matchedGlobal = mutableListOf<M2mDnsRuleConfig>()
        val matchedScoped = mutableListOf<M2mDnsRuleConfig>()
        val statuses = ArrayList<M2mDnsRuleStatus>(rules.size)

        rules.forEachIndexed { index, rule ->
            val displayName = rule.name.ifBlank { "规则 #${index + 1}" }
            val isGlobal = rule.whenCondition.isNullOrBlank() && rule.deny.isNullOrBlank()
            if (!rule.enabled) {
                statuses +=
                    M2mDnsRuleStatus(
                        name = displayName,
                        enabled = false,
                        whenCondition = rule.whenCondition,
                        deny = rule.deny,
                        direct = rule.direct,
                        matched = false,
                        reason = "已在配置中禁用",
                        hostsCount = rule.hosts.size,
                        nameserverPolicyCount = rule.nameserverPolicy.size,
                    )
                return@forEachIndexed
            }

            val eval = matcher(rule.whenCondition, rule.deny)
            val reason =
                if (eval.enabled) {
                    when {
                        isGlobal -> "全部网络生效"
                        !rule.whenCondition.isNullOrBlank() -> "命中 when: ${rule.whenCondition}"
                        else -> "满足当前网络条件"
                    }
                } else {
                    eval.reason ?: "未满足当前网络条件"
                }

            statuses +=
                M2mDnsRuleStatus(
                    name = displayName,
                    enabled = true,
                    whenCondition = rule.whenCondition,
                    deny = rule.deny,
                    direct = rule.direct,
                    matched = eval.enabled,
                    reason = reason,
                    hostsCount = rule.hosts.size,
                    nameserverPolicyCount = rule.nameserverPolicy.size,
                )

            if (eval.enabled) {
                if (isGlobal) {
                    matchedGlobal += rule
                } else {
                    matchedScoped += rule
                }
            }
        }

        val mergedHosts = LinkedHashMap<String, List<String>>()
        val mergedPolicy = LinkedHashMap<String, List<String>>()
        val directRules = LinkedHashSet<String>()

        fun applyHostsAndDirect(rule: M2mDnsRuleConfig) {
            rule.hosts.forEach { (rawDomain, values) ->
                val domain = normalizeHostKey(rawDomain)
                if (domain.isNotEmpty() && values.isNotEmpty()) {
                    mergedHosts[domain] = values
                }
            }
            if (rule.direct) {
                rule.hosts.keys.forEach { directRules.addAll(toDirectRules(it)) }
                rule.nameserverPolicy.keys.forEach { directRules.addAll(toDirectRules(it)) }
            }
        }

        // hosts 为精确哈希查找，低优全局先写、高优特定网络后覆盖
        matchedGlobal.forEach(::applyHostsAndDirect)
        matchedScoped.forEach(::applyHostsAndDirect)

        // nameserver-policy 在 mihomo 中按声明顺序优先匹配：高优特定网络规则必须排在低优全局规则之前；
        // 同层级内仍保持后声明覆盖前声明，因此先按同级归并再按「特定网络 -> 全局」顺序写入
        fun collectLayerPolicy(layer: List<M2mDnsRuleConfig>): LinkedHashMap<String, List<String>> {
            val layerMap = LinkedHashMap<String, List<String>>()
            layer.forEach { rule ->
                rule.nameserverPolicy.forEach { (rawPattern, values) ->
                    val pattern = normalizePolicyKey(rawPattern)
                    if (pattern.isNotEmpty() && values.isNotEmpty()) {
                        layerMap.remove(pattern)
                        layerMap[pattern] = values
                    }
                }
            }
            return layerMap
        }

        collectLayerPolicy(matchedScoped).forEach { (k, v) -> mergedPolicy[k] = v }
        collectLayerPolicy(matchedGlobal).forEach { (k, v) ->
            if (!mergedPolicy.containsKey(k)) {
                mergedPolicy[k] = v
            }
        }

        val finalDirectRules = directRules.toList()
        val fingerprint = computeFingerprint(mergedHosts, mergedPolicy, finalDirectRules)
        return M2mEffectiveDnsConfig(
            hosts = mergedHosts,
            nameserverPolicy = mergedPolicy,
            directRules = finalDirectRules,
            ruleStatuses = statuses,
            fingerprint = fingerprint,
        )
    }

    /** 归一化 hosts 域名键为小写，避免与源配置或跨规则出现大小写重复键。 */
    internal fun normalizeHostKey(rawKey: String): String = rawKey.trim().lowercase()

    /** 归一化 nameserver-policy 键：`rule-set:<name>` 仅规范前缀并保留集合名原大小写，其余统一小写。 */
    internal fun normalizePolicyKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase()
        return if (lower.startsWith("rule-set:")) {
            "rule-set:" + trimmed.substring("rule-set:".length).trim()
        } else {
            lower
        }
    }

    /**
     * 将 mihomo hosts / nameserver-policy 的域名键转换为对应的 DIRECT 规则。
     * 支持逗号多模式（含 `geosite:a,b` / `rule-set:a,b` 前缀延续）、`+.`、`*.`/`.` 通配符与精确域名，
     * 并拒绝裸 `*`/`+`、空段 `..`、尾随点等可能导致全流量劫持或 mihomo 校验失败的畸形模式。
     */
    internal fun toDirectRules(patternKey: String): List<String> {
        val trimmedKey = patternKey.trim()
        if (trimmedKey.isEmpty()) return emptyList()
        val lowerKey = trimmedKey.lowercase()
        // mihomo 允许 geosite:cn,private 或 rule-set:corp,lan，整键前缀延续至逗号分隔的全部标签
        if (lowerKey.startsWith("geosite:")) {
            return trimmedKey
                .substring("geosite:".length)
                .split(",")
                .mapNotNull { tag ->
                    val clean = tag.trim().lowercase()
                    clean.takeIf { it.isNotEmpty() && !it.any(Char::isWhitespace) }?.let { "GEOSITE,$it,DIRECT" }
                }
                .distinct()
        }
        if (lowerKey.startsWith("rule-set:")) {
            return trimmedKey
                .substring("rule-set:".length)
                .split(",")
                .mapNotNull { name ->
                    val clean = name.trim()
                    clean.takeIf { it.isNotEmpty() && !it.any(Char::isWhitespace) }?.let { "RULE-SET,$it,DIRECT" }
                }
                .distinct()
        }
        return trimmedKey
            .split(",")
            .mapNotNull { raw -> convertSinglePattern(raw.trim()) }
            .distinct()
    }

    private fun convertSinglePattern(rawPattern: String): String? {
        if (rawPattern.isEmpty() || rawPattern.any(Char::isWhitespace)) return null
        val lower = rawPattern.lowercase()
        if (lower.startsWith("geosite:")) {
            val tag = lower.substring("geosite:".length).trim()
            return tag.takeIf { it.isNotEmpty() }?.let { "GEOSITE,$it,DIRECT" }
        }
        if (lower.startsWith("rule-set:")) {
            val name = rawPattern.substring("rule-set:".length).trim()
            return name.takeIf { it.isNotEmpty() }?.let { "RULE-SET,$it,DIRECT" }
        }
        if (lower.contains(':') || lower.contains('/') || IPV4_REGEX.matches(lower)) {
            return null
        }
        // 拦截裸通配符、空段、尾随点等会造成全流量劫持或 mihomo 严格域名校验失败的模式
        if (lower == "*" || lower == "+" || lower == "+.*" || lower.endsWith('.') || lower.contains("..")) {
            return null
        }
        if (lower.startsWith("+.")) {
            val suffix = lower.removePrefix("+.")
            if (suffix.isEmpty() || suffix == "*" || suffix.contains('+')) return null
            return if (suffix.contains('*') || suffix.contains('?')) {
                "DOMAIN-WILDCARD,*.$suffix,DIRECT"
            } else {
                "DOMAIN-SUFFIX,$suffix,DIRECT"
            }
        }
        if (lower.contains('+')) return null
        if (lower.startsWith(".")) {
            val suffix = lower.removePrefix(".")
            if (suffix.isEmpty() || suffix == "*") return null
            // mihomo DOMAIN-WILDCARD 中 leading '.' 会按字面匹配永不命中，转换为 '*.<suffix>'
            return "DOMAIN-WILDCARD,*.$suffix,DIRECT"
        }
        if (lower.contains('*') || lower.contains('?')) {
            // 禁止纯通配或缺乏实体的模式（如 "*.*"、"?"）误劫持泛流量
            if (lower.all { it == '*' || it == '?' || it == '.' }) return null
            return "DOMAIN-WILDCARD,$lower,DIRECT"
        }
        return "DOMAIN,$lower,DIRECT"
    }

    internal fun computeFingerprint(
        hosts: Map<String, List<String>>,
        nameserverPolicy: Map<String, List<String>>,
        directRules: List<String>,
    ): String {
        if (hosts.isEmpty() && nameserverPolicy.isEmpty() && directRules.isEmpty()) return ""
        val canonical = buildString {
            append("hosts:")
            hosts.entries.sortedBy { it.key }.forEach { (k, v) ->
                append(k).append('=').append(v.joinToString("\u0001")).append('\n')
            }
            // nameserver-policy 在 mihomo 中按声明顺序匹配，保留原插入顺序参与指纹计算
            append("policy:")
            nameserverPolicy.entries.forEach { (k, v) ->
                append(k).append('=').append(v.joinToString("\u0001")).append('\n')
            }
            append("direct:")
            directRules.forEach { append(it).append('\n') }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}

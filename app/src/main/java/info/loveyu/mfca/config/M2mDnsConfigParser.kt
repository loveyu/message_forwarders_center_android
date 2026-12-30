package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.util.LogManager

/** 解析顶层 `m2mDns` 按网络条件生效的域名固定 IP 与指定上游 DNS 规则列表。 */
internal fun parseM2mDns(raw: Any?): List<M2mDnsRuleConfig> {
    val list = raw as? List<*> ?: return emptyList()
    return list.mapIndexedNotNull { index, item ->
        val map = item as? Map<*, *>
        if (map == null) {
            LogManager.logWarn("CONFIG", "m2mDns[$index] 结构非法（需为映射对象），已忽略")
            return@mapIndexedNotNull null
        }
        val name = (map["name"] as? String)?.trim().orEmpty()
        val enabled = map["enabled"] as? Boolean ?: true
        val whenCondition = (map["when"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val deny = (map["deny"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val direct = map["direct"] as? Boolean ?: false
        val hosts = parseM2mDnsMapping(map["hosts"], "m2mDns[$index].hosts")
        val nameserverPolicy = parseM2mDnsMapping(map["nameserverPolicy"], "m2mDns[$index].nameserverPolicy")
        M2mDnsRuleConfig(
            name = name,
            enabled = enabled,
            whenCondition = whenCondition,
            deny = deny,
            direct = direct,
            hosts = hosts,
            nameserverPolicy = nameserverPolicy,
        )
    }
}

private fun parseM2mDnsMapping(raw: Any?, path: String): Map<String, List<String>> {
    val map = raw as? Map<*, *> ?: return emptyMap()
    val result = LinkedHashMap<String, List<String>>()
    map.forEach { (rawKey, rawValue) ->
        val key = rawKey?.toString()?.trim().orEmpty()
        if (key.isEmpty()) return@forEach
        val values =
            when (rawValue) {
                is String, is Number -> listOf(rawValue.toString().trim()).filter { it.isNotEmpty() }
                is List<*> ->
                    rawValue
                        .mapIndexedNotNull { idx, entry ->
                            when (entry) {
                                is String, is Number -> entry.toString().trim().takeIf { it.isNotEmpty() }
                                null -> null
                                else -> {
                                    LogManager.logWarn("CONFIG", "$path.$key[$idx] 仅支持字符串或数字，已忽略")
                                    null
                                }
                            }
                        }
                        .distinct()
                else -> {
                    LogManager.logWarn("CONFIG", "$path.$key 仅支持字符串或字符串列表，已忽略")
                    emptyList()
                }
            }
        if (values.isNotEmpty()) {
            result[key] = values
        }
    }
    return result
}

package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.LinkRole

internal fun parseStringOrList(value: Any?): List<String> {
    return when (value) {
        is String -> if (value.isBlank()) emptyList() else listOf(value)
        is List<*> -> value.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }
        else -> emptyList()
    }
}

internal fun parseLinkRole(
    role: String?,
    default: LinkRole = LinkRole.consumer,
): LinkRole {
    return when (role?.lowercase()) {
        "consumer" -> LinkRole.consumer
        "producer" -> LinkRole.producer
        else -> default
    }
}

internal fun parseStringMap(value: Any?): Map<String, String> {
    return (value as? Map<*, *>)
        ?.entries
        ?.mapNotNull { e ->
            val k = e.key as? String ?: return@mapNotNull null
            val v = e.value?.toString() ?: return@mapNotNull null
            k to v
        }
        ?.toMap() ?: emptyMap()
}

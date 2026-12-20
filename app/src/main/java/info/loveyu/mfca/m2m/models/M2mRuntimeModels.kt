package info.loveyu.mfca.m2m.models

/** 单条代理节点测速历史记录。 */
data class M2mProxyDelayRecord(
    val time: String = "",
    val delay: Int = 0,
)

/** mihomo 代理节点或策略组运行时状态。 */
data class M2mProxyInfo(
    val name: String,
    val type: String,
    val alive: Boolean = true,
    val now: String = "",
    val all: List<String> = emptyList(),
    val udp: Boolean = false,
    val history: List<M2mProxyDelayRecord> = emptyList(),
) {
    val isGroup: Boolean
        get() = all.isNotEmpty() || type.equals("Selector", ignoreCase = true) ||
            type.equals("URLTest", ignoreCase = true) ||
            type.equals("Fallback", ignoreCase = true) ||
            type.equals("LoadBalance", ignoreCase = true) ||
            type.equals("Relay", ignoreCase = true)

    val isSelectable: Boolean
        get() = type.equals("Selector", ignoreCase = true)

    val lastDelay: Int?
        get() = history.lastOrNull()?.delay?.takeIf { it > 0 }
}

/** Proxy Provider 订阅流量与到期信息。 */
data class M2mSubscriptionInfo(
    val upload: Long = 0L,
    val download: Long = 0L,
    val total: Long = 0L,
    val expire: Long = 0L,
)

/** 带节点明细的 Proxy/Rule Provider 运行时状态。 */
data class M2mProviderDetail(
    val name: String,
    val type: M2mProviderType,
    val vehicleType: M2mVehicleType,
    val updatedAt: String = "",
    val proxyCount: Int = 0,
    val ruleCount: Int = 0,
    val subscriptionUrl: String = "",
    val subscriptionInfo: M2mSubscriptionInfo? = null,
    val proxies: List<M2mProxyInfo> = emptyList(),
) {
    fun hasValidUpdatedAt(): Boolean {
        if (updatedAt.isBlank() || updatedAt == "0") return false
        if (updatedAt.startsWith("0001")) return false
        return true
    }
}

/** 单条 mihomo 活跃连接。 */
data class M2mConnectionItem(
    val id: String,
    val host: String = "",
    val destinationIp: String = "",
    val destinationPort: String = "",
    val sourceIp: String = "",
    val sourcePort: String = "",
    val network: String = "",
    val type: String = "",
    val rule: String = "",
    val rulePayload: String = "",
    val chains: List<String> = emptyList(),
    val upload: Long = 0L,
    val download: Long = 0L,
    val start: String = "",
    val process: String = "",
)

/** mihomo 活跃连接快照。 */
data class M2mConnectionsSnapshot(
    val downloadTotal: Long = 0L,
    val uploadTotal: Long = 0L,
    val memory: Long = 0L,
    val connections: List<M2mConnectionItem> = emptyList(),
)

/** 单条 DNS Answer 记录。 */
data class M2mDnsAnswer(
    val name: String = "",
    val type: Int = 0,
    val ttl: Int = 0,
    val data: String = "",
)

/** mihomo 主动 DNS 查询结果（GET /dns/query）。 */
data class M2mDnsQueryResult(
    val status: Int = 0,
    val questionName: String = "",
    val questionType: String = "A",
    val answers: List<M2mDnsAnswer> = emptyList(),
)

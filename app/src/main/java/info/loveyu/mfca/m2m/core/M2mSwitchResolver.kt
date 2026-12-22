package info.loveyu.mfca.m2m.core

import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mSwitchMode

/**
 * m2m 候选切换决策结果。
 * 所有决策均遵循硬性约束：enabled=false 或 when/deny 未命中的候选永远不可被选中。
 */
internal data class M2mSwitchDecision(
    val effectiveMode: M2mSwitchMode,
    val effectiveManualCandidateName: String?,
    val activeCandidateName: String?,
    val prefetchCandidateName: String? = null,
    val resetManualToAuto: Boolean = false,
    val reason: String,
)

internal object M2mSwitchResolver {
    /** 生成用于判断“是否切网”的稳定指纹，不包含易抖动的 IP 地址。 */
    fun formatNetworkFingerprint(networkType: String?, ssid: String?, bssid: String?): String {
        val type = networkType?.trim()?.lowercase()?.ifBlank { "none" } ?: "none"
        val cleanSsid = ssid?.trim().orEmpty()
        val cleanBssid = bssid?.trim()?.lowercase().orEmpty()
        return "$type|$cleanSsid|$cleanBssid"
    }

    /** 生成面向 UI 与切换历史的简洁网络摘要。 */
    fun formatNetworkSummary(networkType: String?, ssid: String?, ipAddress: String?): String {
        val parts = mutableListOf<String>()
        when (networkType?.lowercase()) {
            "wifi" -> parts.add("Wi-Fi")
            "mobile" -> parts.add("蜂窝网络")
            "ethernet" -> parts.add("以太网")
            null, "", "unknown" -> parts.add("无网络")
            else -> parts.add(networkType)
        }
        if (!ssid.isNullOrBlank()) parts.add(ssid)
        if (!ipAddress.isNullOrBlank()) parts.add(ipAddress)
        return parts.joinToString(" · ")
    }

    /**
     * 按优先级（降序，同值保持输入顺序）排序候选。
     */
    fun sortByPriority(candidates: List<M2mCandidateState>): List<M2mCandidateState> {
        return candidates
            .withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<M2mCandidateState>> { it.value.effectivePriority }
                    .thenBy { it.index },
            )
            .map { it.value }
    }

    /**
     * 计算当前应激活的候选与是否需要自动恢复 auto / 预下载未缓存候选。
     * 自动模式下若最高优候选处于 [cooldownCandidates] 故障冷却中，将优先降级到下一个健康匹配候选；
     * 若所有匹配候选均在冷却中，仍按原优先级兜底，避免无候选可用。
     */
    fun resolve(
        sortedCandidates: List<M2mCandidateState>,
        switchMode: M2mSwitchMode,
        manualCandidateName: String?,
        manualNetworkFingerprint: String?,
        currentNetworkFingerprint: String,
        runningCandidateName: String?,
        cooldownCandidates: Set<String> = emptySet(),
    ): M2mSwitchDecision {
        var effectiveMode = switchMode
        var effectiveManualName = manualCandidateName
        var resetManual = false
        var resetReason: String? = null

        if (effectiveMode == M2mSwitchMode.manual) {
            val manualCandidate = sortedCandidates.firstOrNull { it.config.name == manualCandidateName }
            when {
                manualNetworkFingerprint == null || manualNetworkFingerprint != currentNetworkFingerprint -> {
                    effectiveMode = M2mSwitchMode.auto
                    effectiveManualName = null
                    resetManual = true
                    resetReason = "网络已切换，自动恢复规则模式"
                }
                manualCandidate == null -> {
                    effectiveMode = M2mSwitchMode.auto
                    effectiveManualName = null
                    resetManual = true
                    resetReason = "手动候选已移除，自动恢复规则模式"
                }
                !manualCandidate.config.enabled || !manualCandidate.networkMatched -> {
                    effectiveMode = M2mSwitchMode.auto
                    effectiveManualName = null
                    resetManual = true
                    resetReason = "手动候选 ${manualCandidate.config.name} 在当前环境不可用，已恢复自动规则"
                }
                manualCandidate.configCacheState.isCached -> {
                    return M2mSwitchDecision(
                        effectiveMode = M2mSwitchMode.manual,
                        effectiveManualCandidateName = manualCandidate.config.name,
                        activeCandidateName = manualCandidate.config.name,
                        reason = "当前网络临时手动选中 ${manualCandidate.config.name}",
                    )
                }
                else -> {
                    val fallback = resolveMatchedFallback(sortedCandidates, runningCandidateName, cooldownCandidates)
                    return M2mSwitchDecision(
                        effectiveMode = M2mSwitchMode.manual,
                        effectiveManualCandidateName = manualCandidate.config.name,
                        activeCandidateName = fallback?.config?.name,
                        prefetchCandidateName = manualCandidate.config.name,
                        reason = "手动候选 ${manualCandidate.config.name} 未缓存，正在准备下载",
                    )
                }
            }
        }

        val matchedCandidates = sortedCandidates.filter { it.config.enabled && it.networkMatched }
        val topMatched = matchedCandidates.firstOrNull()
            ?: return M2mSwitchDecision(
                effectiveMode = M2mSwitchMode.auto,
                effectiveManualCandidateName = null,
                activeCandidateName = null,
                resetManualToAuto = resetManual,
                reason = resetReason ?: "当前网络无匹配规则",
            )

        val healthyMatched = matchedCandidates.firstOrNull { it.config.name !in cooldownCandidates }
        val bestMatched = healthyMatched ?: topMatched
        val degradedFromTop = healthyMatched != null && healthyMatched.config.name != topMatched.config.name

        if (bestMatched.configCacheState.isCached) {
            val baseReason =
                if (degradedFromTop) {
                    "主候选 ${topMatched.config.name} 故障冷却中，自动降级至 ${bestMatched.config.name} (P${bestMatched.effectivePriority})"
                } else {
                    "自动规则命中 ${bestMatched.config.name} (P${bestMatched.effectivePriority})"
                }
            return M2mSwitchDecision(
                effectiveMode = M2mSwitchMode.auto,
                effectiveManualCandidateName = null,
                activeCandidateName = bestMatched.config.name,
                resetManualToAuto = resetManual,
                reason = resetReason?.let { "$it；$baseReason" } ?: baseReason,
            )
        }

        val fallback = resolveMatchedFallback(sortedCandidates, runningCandidateName, cooldownCandidates)
        val baseReason =
            if (fallback != null) {
                "高优候选 ${bestMatched.config.name} 未缓存，先保持 ${fallback.config.name} 并后台下载"
            } else {
                "命中 ${bestMatched.config.name} 但配置未缓存，等待下载"
            }
        return M2mSwitchDecision(
            effectiveMode = M2mSwitchMode.auto,
            effectiveManualCandidateName = null,
            activeCandidateName = fallback?.config?.name,
            prefetchCandidateName = bestMatched.config.name,
            resetManualToAuto = resetManual,
            reason = resetReason?.let { "$it；$baseReason" } ?: baseReason,
        )
    }

    private fun resolveMatchedFallback(
        sortedCandidates: List<M2mCandidateState>,
        runningCandidateName: String?,
        cooldownCandidates: Set<String> = emptySet(),
    ): M2mCandidateState? {
        val availableMatched = sortedCandidates.filter {
            it.config.enabled && it.networkMatched && it.configCacheState.isCached
        }
        val healthyAvailable = availableMatched.filter { it.config.name !in cooldownCandidates }
        val pool = healthyAvailable.ifEmpty { availableMatched }
        return pool.firstOrNull { it.config.name == runningCandidateName }
            ?: pool.firstOrNull()
    }
}

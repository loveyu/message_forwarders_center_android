package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.ConcurrentHashMap

/**
 * 负责候选手动/自动切换控制、5 秒自动切换防抖窗口管理、故障候选冷却降级以及主配置重载时的差量联动判定。
 */
internal class M2mSwitchCoordinator(
    private val debounceMs: Long,
) {
    @Volatile var pendingTargetKey: String? = null
        private set
    val pendingSwitchCandidateName: String?
        get() = pendingTargetKey?.takeUnless { it.isEmpty() || it.startsWith(PENDING_DNS_PREFIX) }
    @Volatile private var pendingSinceMs: Long = 0L
    @Volatile private var lastObservedNetworkFingerprint: String? = null
    private val failedCooldownUntilMs = ConcurrentHashMap<String, Long>()

    fun clearPending() {
        pendingTargetKey = null
        pendingSinceMs = 0L
    }

    /** 将连续启动失败的候选加入故障冷却窗口，自动规则将优先降级至其他健康候选。 */
    fun markCandidateCooldown(
        name: String,
        nowMs: Long = MonotonicClock.elapsedRealtimeMs(),
        durationMs: Long = CANDIDATE_FAILURE_COOLDOWN_MS,
    ) {
        failedCooldownUntilMs[name] = nowMs + durationMs
        LogManager.logWarn("VPN", "Candidate $name entered failure cooldown for ${durationMs / 1000}s")
    }

    fun clearCandidateCooldown(name: String) {
        if (failedCooldownUntilMs.remove(name) != null) {
            LogManager.logInfo("VPN", "Cleared failure cooldown for candidate $name")
        }
    }

    fun clearAllCooldowns() {
        if (failedCooldownUntilMs.isNotEmpty()) {
            LogManager.logInfo("VPN", "Cleared all candidate failure cooldowns (${failedCooldownUntilMs.keys})")
            failedCooldownUntilMs.clear()
        }
    }

    /** 观测最新网络指纹并返回当前生效的冷却候选集；切网时自动清空旧网络下的故障冷却。 */
    fun activeCooldownNamesForNetwork(
        networkFingerprint: String,
        nowMs: Long = MonotonicClock.elapsedRealtimeMs(),
    ): Set<String> {
        val prevFp = lastObservedNetworkFingerprint
        lastObservedNetworkFingerprint = networkFingerprint
        if (prevFp != null && prevFp != networkFingerprint && failedCooldownUntilMs.isNotEmpty()) {
            LogManager.logInfo("VPN", "Network changed ($prevFp -> $networkFingerprint), clearing candidate cooldowns")
            failedCooldownUntilMs.clear()
            return emptySet()
        }
        return activeCooldownNames(nowMs)
    }

    fun activeCooldownNames(nowMs: Long = MonotonicClock.elapsedRealtimeMs()): Set<String> {
        if (failedCooldownUntilMs.isEmpty()) return emptySet()
        val active = mutableSetOf<String>()
        val iter = failedCooldownUntilMs.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value <= nowMs) {
                iter.remove()
            } else {
                active.add(entry.key)
            }
        }
        return active
    }

    fun selectManualCandidate(
        context: Context?,
        stateStore: M2mStateStore?,
        configs: List<M2mInputConfig>,
        currentState: M2mUiState,
        name: String,
    ): Result<Unit> {
        val ctx = context ?: return Result.failure(IllegalStateException("M2mManager 未初始化"))
        val store = stateStore ?: return Result.failure(IllegalStateException("M2mManager 未初始化"))
        val config =
            configs.firstOrNull { it.name == name }
                ?: return Result.failure(IllegalArgumentException("未找到候选配置: $name"))
        if (!config.enabled) {
            return Result.failure(IllegalStateException("候选 $name 已在配置中禁用"))
        }
        val networkResult = NetworkChecker.getEnableReason(ctx, config.whenCondition, config.deny)
        if (!networkResult.enabled) {
            return Result.failure(
                IllegalStateException(
                    "候选 $name 在当前网络环境不可用: ${networkResult.reason ?: "未满足条件"}",
                ),
            )
        }
        if (!M2mConfigCacheManager.inspect(ctx, config).isCached) {
            return Result.failure(IllegalStateException("候选 $name 配置尚未缓存，请先下载"))
        }
        val snapshot = NetworkChecker.getCurrentSnapshot(ctx)
        val fp = M2mSwitchResolver.formatNetworkFingerprint(snapshot.networkType, snapshot.ssid, snapshot.bssid)
        val summary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
        val from = currentState.runningCandidateName ?: currentState.activeCandidateName
        store.setManualSelection(name, fp)
        clearCandidateCooldown(name)
        clearPending()
        store.appendSwitchRecord(
            M2mSwitchRecord(
                timestampMs = System.currentTimeMillis(),
                fromCandidate = from,
                toCandidate = name,
                mode = M2mSwitchMode.manual,
                reason = "手动临时切换（下次切网自动恢复规则）",
                networkSummary = summary,
            ),
        )
        LogManager.logInfo("VPN", "Manual candidate selected for current network: $name ($summary)")
        return Result.success(Unit)
    }

    fun switchToAutoMode(context: Context?, stateStore: M2mStateStore?) {
        val ctx = context ?: return
        val store = stateStore ?: return
        val wasManual = store.getSwitchMode() == M2mSwitchMode.manual
        store.clearManualSelection()
        clearPending()
        if (wasManual) {
            val snapshot = NetworkChecker.getCurrentSnapshot(ctx)
            val summary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
            LogManager.logInfo("VPN", "Switch mode reset to auto manually ($summary)")
        }
    }

    /**
     * 评估自动切换防抖窗口，返回 `(remainingMs, shouldRebuild)`。
     * - 无网络且运行中时保持原运行态不动，取消待切换倒计时；
     * - 有网络但无匹配候选（target == null）或同候选下命中 DNS 规则变更时纳入防抖，避免切网瞬态误重连。
     */
    fun checkDebounceLocked(
        currentState: M2mUiState,
        targetCandidateName: String?,
        nowMs: Long,
        targetDnsFingerprint: String = currentState.effectiveDns.fingerprint,
    ): Pair<Long, Boolean> {
        val dnsChanged =
            targetCandidateName != null &&
                targetCandidateName == currentState.runningCandidateName &&
                currentState.runningDnsFingerprint != null &&
                targetDnsFingerprint != currentState.runningDnsFingerprint
        if (targetCandidateName == currentState.runningCandidateName && !dnsChanged) {
            val changed = pendingTargetKey != null
            if (changed) clearPending()
            return 0L to changed
        }
        if (!currentState.hasActiveNetwork && (targetCandidateName == null || dnsChanged)) {
            val changed = pendingTargetKey != null
            if (changed) clearPending()
            return 0L to changed
        }
        if (currentState.runningCandidateName == null || currentState.isBusy) {
            clearPending()
            return 0L to false
        }
        if (currentState.switchMode == M2mSwitchMode.manual && !dnsChanged) {
            clearPending()
            return 0L to false
        }
        val targetKey =
            when {
                targetCandidateName == null -> PENDING_STOP_SENTINEL
                dnsChanged -> "$PENDING_DNS_PREFIX$targetDnsFingerprint"
                else -> targetCandidateName
            }
        if (pendingTargetKey != targetKey) {
            pendingTargetKey = targetKey
            pendingSinceMs = nowMs
            val targetDesc =
                when {
                    targetCandidateName == null -> "<pause:no-match>"
                    dnsChanged -> "$targetCandidateName(dns=${targetDnsFingerprint.ifEmpty { "none" }})"
                    else -> targetCandidateName
                }
            LogManager.logInfo("VPN", "Auto-switch debouncing: waiting ${debounceMs}ms before switching to $targetDesc")
            return debounceMs to true
        }
        val elapsed = nowMs - pendingSinceMs
        if (elapsed >= debounceMs) {
            clearPending()
            return 0L to false
        }
        return (debounceMs - elapsed) to false
    }

    fun computeConfigSyncAction(
        hasLiveRuntime: Boolean,
        runningName: String?,
        prevConfigs: List<M2mInputConfig>,
        newConfigs: List<M2mInputConfig>,
        prevProfiles: Map<String, AppMatchProfileConfig>,
        newProfiles: Map<String, AppMatchProfileConfig>,
        prevCoreUrl: String?,
        newCoreUrl: String?,
        rebuiltState: M2mUiState,
        prevDnsFingerprint: String = "",
        newDnsFingerprint: String = rebuiltState.effectiveDns.fingerprint,
    ): M2mManager.ConfigSyncAction {
        if (!hasLiveRuntime) return M2mManager.ConfigSyncAction.NONE
        if (newConfigs.isEmpty()) return M2mManager.ConfigSyncAction.STOP

        val coreChanged = prevCoreUrl != newCoreUrl
        val oldCandidate = runningName?.let { name -> prevConfigs.firstOrNull { it.name == name } }
        val newCandidate = runningName?.let { name -> newConfigs.firstOrNull { it.name == name } }
        val candidateChanged = oldCandidate != newCandidate
        val runningProfileName =
            runningName?.let { name ->
                rebuiltState.candidates.firstOrNull { it.config.name == name }?.effectiveAppMatchProfileName
            }
        val profileChanged =
            runningProfileName != null && prevProfiles[runningProfileName] != newProfiles[runningProfileName]
        val activeChanged =
            rebuiltState.activeCandidateName != runningName &&
                (rebuiltState.activeCandidateName != null || rebuiltState.hasActiveNetwork)
        val dnsChanged = prevDnsFingerprint != newDnsFingerprint && rebuiltState.hasActiveNetwork
        return if (coreChanged || candidateChanged || profileChanged || activeChanged || dnsChanged) {
            M2mManager.ConfigSyncAction.RESTART
        } else {
            M2mManager.ConfigSyncAction.NONE
        }
    }

    companion object {
        private const val PENDING_STOP_SENTINEL = ""
        private const val PENDING_DNS_PREFIX = "\u0000dns:"
        const val CANDIDATE_FAILURE_COOLDOWN_MS = 10 * 60_000L
    }
}

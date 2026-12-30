package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.util.M2mPortConflictDiagnosis
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

object M2mManager : M2mManagerConfigFacade() {
    const val AUTO_SWITCH_DEBOUNCE_MS = 5_000L
    internal const val PREFETCH_RETRY_BACKOFF_MS = 5 * 60_000L

    /** 主配置重载后建议对正在运行的 M2M 执行的联动动作。 */
    enum class ConfigSyncAction {
        NONE,
        STOP,
        RESTART,
    }

    data class M2mBatchResult(
        val name: String,
        val success: Boolean,
        val message: String,
    )

    override val switchCoordinator = M2mSwitchCoordinator(AUTO_SWITCH_DEBOUNCE_MS)

    private val stateFlow = MutableStateFlow(M2mUiState())
    val state: StateFlow<M2mUiState> = stateFlow.asStateFlow()
    override val stateLock = Any()
    override val prefetchRetryAfterMs = ConcurrentHashMap<String, Long>()

    @Volatile private var appContext: Context? = null
    @Volatile private var store: M2mStateStore? = null
    @Volatile private var configs: List<M2mInputConfig> = emptyList()
    @Volatile private var appMatchProfiles: Map<String, AppMatchProfileConfig> = emptyMap()
    @Volatile private var dnsRules: List<M2mDnsRuleConfig> = emptyList()
    @Volatile private var m2mCoreUrl: String? = null
    @Volatile private var configDownloadProxy: String? = null

    @Volatile private var lastPrefetchCandidateName: String? = null
    @Volatile private var lastDecisionReason: String? = null
    @Volatile private var pendingRestartReason: String? = null
    @Volatile private var portConflictDiagnosis: M2mPortConflictDiagnosis? = null

    override fun currentStateStore(): M2mStateStore? = store
    override fun currentUiState(): M2mUiState = stateFlow.value
    override fun currentConfigs(): List<M2mInputConfig> = configs
    override fun currentAppMatchProfiles(): Map<String, AppMatchProfileConfig> = appMatchProfiles
    override fun currentDnsRules(): List<M2mDnsRuleConfig> = dnsRules
    override fun currentM2mCoreUrl(): String? = m2mCoreUrl
    override fun currentEffectiveDownloadProxy(): String? = effectiveDownloadProxy()
    override fun currentLastPrefetchCandidateName(): String? = lastPrefetchCandidateName
    override fun requestStateRebuild() = rebuildState()
    override fun notifyRuntimeStatus(status: M2mRuntimeStatus, message: String) = updateRuntimeStatus(status, message)

    override fun onPreferenceUpdated(
        restartReason: String?,
        targetCandidateName: String?,
        clearPortConflict: Boolean,
    ) {
        synchronized(stateLock) {
            if (restartReason != null) {
                markNeedsRestartIfRunning(restartReason, targetCandidateName = targetCandidateName)
            }
            if (clearPortConflict) {
                portConflictDiagnosis = null
            }
            rebuildState()
        }
    }

    override fun onRuntimeLogLevelApplied(level: M2mLogLevel) {
        // 已通过 PATCH /configs 实时热生效，仅同步持久化偏好与 UI 状态，不误触重启横幅
        synchronized(stateLock) {
            val currentName = stateFlow.value.runningCandidateName ?: stateFlow.value.activeCandidateName ?: return
            store?.setLogLevel(currentName, level)
            rebuildState()
        }
    }

    override fun markNeedsRestartIfRunning(reason: String, targetCandidateName: String?) {
        synchronized(stateLock) {
            val running = stateFlow.value.runningCandidateName ?: return
            if (targetCandidateName != null && targetCandidateName != running) return
            pendingRestartReason = reason
            LogManager.logInfo("VPN", "Pending restart marked: $reason (running=$running)")
        }
    }

    private fun effectiveDownloadProxy(): String? {
        val override = store?.getDownloadProxy()?.trim()?.takeIf { it.isNotBlank() }
        return override ?: configDownloadProxy
    }

    fun initialize(
        context: Context,
        vpnConfigs: List<M2mInputConfig>,
        pluginUrl: String? = null,
        downloadProxy: String? = null,
        globalAppMatchProfiles: Map<String, AppMatchProfileConfig> = emptyMap(),
        globalDnsRules: List<M2mDnsRuleConfig> = emptyList(),
    ): ConfigSyncAction =
        synchronized(stateLock) {
            val prevConfigs = configs
            val prevProfiles = appMatchProfiles
            val prevCoreUrl = m2mCoreUrl
            val runningCore = M2mProcessManager.current()
            val runningName = stateFlow.value.runningCandidateName ?: runningCore?.candidateName
            val prevDnsFingerprint = runningCore?.effectiveDnsFingerprint ?: stateFlow.value.effectiveDns.fingerprint
            val hasLiveRuntime =
                runningName != null ||
                    runningCore != null ||
                    M2mProcessManager.isStarting() ||
                    M2mBridgeProcessManager.isRunning() ||
                    stateFlow.value.isBusy

            appContext = context.applicationContext
            store = M2mStateStore(context.applicationContext)
            configs = vpnConfigs
            appMatchProfiles = globalAppMatchProfiles
            dnsRules = globalDnsRules
            m2mCoreUrl = pluginUrl
            configDownloadProxy = downloadProxy
            LogManager.logInfo(
                "VPN",
                "M2mManager initialized: ${vpnConfigs.size} configs, ${globalAppMatchProfiles.size} appMatchProfiles, ${globalDnsRules.size} m2mDns rules, pluginUrl=${pluginUrl?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}, downloadProxy=${downloadProxy?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}",
            )
            rebuildState(runningCandidateName = runningName)
            switchCoordinator.computeConfigSyncAction(
                hasLiveRuntime = hasLiveRuntime,
                runningName = runningName,
                prevConfigs = prevConfigs,
                newConfigs = vpnConfigs,
                prevProfiles = prevProfiles,
                newProfiles = globalAppMatchProfiles,
                prevCoreUrl = prevCoreUrl,
                newCoreUrl = pluginUrl,
                rebuiltState = stateFlow.value,
                prevDnsFingerprint = prevDnsFingerprint,
                newDnsFingerprint = stateFlow.value.effectiveDns.fingerprint,
            )
        }

    fun clear() {
        val prevCount = configs.size
        synchronized(stateLock) {
            configs = emptyList()
            appMatchProfiles = emptyMap()
            dnsRules = emptyList()
            m2mCoreUrl = null
            configDownloadProxy = null
            pendingRestartReason = null
            portConflictDiagnosis = null
            onTunDestroyed()
            lastPrefetchCandidateName = null
            lastDecisionReason = null
            clearPendingSwitch()
            switchCoordinator.clearAllCooldowns()
            prefetchRetryAfterMs.clear()
            M2mPreparationOps.clearAutoRefreshBackoff()
            LogManager.logInfo("VPN", "M2mManager cleared: removed $prevCount configs")
            updateState(
                M2mUiState(
                    hasVpnConfig = false,
                    isEnabled = false,
                    runtimeStatus = M2mRuntimeStatus.disabled,
                    statusMessage = "",
                    activeCandidateName = null,
                    candidates = emptyList(),
                )
            )
        }
    }

    fun refresh() {
        LogManager.logDebug("VPN", "M2mManager refresh triggered")
        rebuildState()
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            val prev = stateFlow.value.isEnabled
            store?.setGlobalEnabled(enabled)
            LogManager.logInfo("VPN", "m2m ${if (enabled) "enabled" else "disabled"} (was: $prev)")
            rebuildState(
                runtimeStatus = if (enabled) M2mRuntimeStatus.idle else M2mRuntimeStatus.disabled,
                statusMessage = if (enabled) "m2m 已启用，等待启动核心" else "m2m is disabled",
                runningCandidateName = if (enabled) KEEP_RUNNING_CANDIDATE else null,
            )
        }
    }

    fun selectCandidate(name: String) {
        selectManualCandidate(name).onFailure { LogManager.logWarn("VPN", "Candidate manual selection rejected: ${it.message}") }
    }

    /** 在当前网络环境下临时手动选中指定候选（仅允许 enabled && 网络命中 && 已缓存）。 */
    fun selectManualCandidate(name: String): Result<Unit> =
        synchronized(stateLock) {
            switchCoordinator.selectManualCandidate(appContext, store, configs, stateFlow.value, name).onSuccess { rebuildState() }
        }

    /** 恢复自动规则切换模式，清除当前网络的手动临时选择。 */
    fun switchToAutoMode() = synchronized(stateLock) {
        switchCoordinator.switchToAutoMode(appContext, store)
        rebuildState()
    }

    private fun clearPendingSwitch() = switchCoordinator.clearPending()

    /** 评估自动切换防抖窗口（5 秒），返回 0L 表示可立即执行，否则返回剩余等待毫秒数。 */
    fun checkSwitchDebounceRemainingMs(
        targetCandidateName: String?,
        nowMs: Long = MonotonicClock.elapsedRealtimeMs(),
        targetDnsFingerprint: String = stateFlow.value.effectiveDns.fingerprint,
    ): Long {
        val (remaining, shouldRebuild) =
            synchronized(stateLock) {
                switchCoordinator.checkDebounceLocked(stateFlow.value, targetCandidateName, nowMs, targetDnsFingerprint)
            }
        if (shouldRebuild) rebuildState()
        return remaining
    }

    /** 记录或清空当前本地代理端口冲突诊断结果（用于 UI 展示根因与一键改端口）。 */
    internal fun setPortConflictDiagnosis(diagnosis: M2mPortConflictDiagnosis?) {
        synchronized(stateLock) {
            if (portConflictDiagnosis == diagnosis) return
            portConflictDiagnosis = diagnosis
            rebuildState()
        }
    }

    /** 将连续启动失败的候选加入冷却窗口，自动规则将优先降级至其他健康候选。 */
    fun markCandidateFailedCooldown(candidateName: String) {
        synchronized(stateLock) {
            switchCoordinator.markCandidateCooldown(candidateName)
            rebuildState()
        }
    }

    fun clearCandidateCooldown(candidateName: String) {
        synchronized(stateLock) {
            switchCoordinator.clearCandidateCooldown(candidateName)
            rebuildState()
        }
    }

    fun clearAllCandidateCooldowns() {
        synchronized(stateLock) {
            switchCoordinator.clearAllCooldowns()
            rebuildState()
        }
    }

    fun markRunning(candidateName: String, message: String) {
        synchronized(stateLock) {
            val prevRunning = stateFlow.value.runningCandidateName
            val prevStatus = stateFlow.value.runtimeStatus
            if (prevRunning != candidateName || prevStatus != M2mRuntimeStatus.running) {
                LogManager.logInfo("VPN", "Candidate $candidateName is now RUNNING: $message")
            } else {
                LogManager.logDebug("VPN", "Candidate $candidateName is still RUNNING: $message")
            }
            val stateStore = store
            val context = appContext
            switchCoordinator.clearCandidateCooldown(candidateName)
            if (context != null) {
                M2mConfigCacheManager.markLastGood(context, candidateName)
            }
            if (prevRunning != candidateName && stateStore != null && context != null) {
                val snapshot = NetworkChecker.getCurrentSnapshot(context)
                val summary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
                val mode = stateStore.getSwitchMode()
                val reason = lastDecisionReason ?: if (mode == M2mSwitchMode.manual) "手动临时切换" else "自动规则切换"
                stateStore.appendSwitchRecord(
                    M2mSwitchRecord(
                        timestampMs = System.currentTimeMillis(),
                        fromCandidate = prevRunning,
                        toCandidate = candidateName,
                        mode = mode,
                        reason = reason,
                        networkSummary = summary,
                    ),
                )
            }
            clearPendingSwitch()
            pendingRestartReason = null
            // 若当前运行态仅是“对外某固定端口失败而 VPN 正常”，保留诊断信息供 UI 展示一键修复
            if (M2mProcessManager.current()?.portConflictDiagnosis == null) {
                portConflictDiagnosis = null
            }
            rebuildState(
                runtimeStatus = M2mRuntimeStatus.running,
                statusMessage = message,
                runningCandidateName = candidateName,
            )
        }
    }

    fun clearRunningCandidate(status: M2mRuntimeStatus, message: String) {
        synchronized(stateLock) {
            val prev = stateFlow.value.runningCandidateName
            LogManager.logInfo("VPN", "Candidate $prev cleared ($status): $message")
            pendingRestartReason = null
            rebuildState(
                runtimeStatus = status,
                statusMessage = message,
                runningCandidateName = null,
            )
        }
    }

    fun updateRuntimeStatus(status: M2mRuntimeStatus, message: String) {
        synchronized(stateLock) {
            val prevStatus = stateFlow.value.runtimeStatus
            if (prevStatus != status) {
                LogManager.logInfo("VPN", "Runtime status: $prevStatus → $status — $message")
            } else {
                LogManager.logDebug("VPN", "Runtime status unchanged ($status): $message")
            }
            rebuildState(
                runtimeStatus = status,
                statusMessage = message,
            )
        }
    }

    private const val KEEP_RUNNING_CANDIDATE = "\u0000KEEP"

    private fun rebuildState(
        runtimeStatus: M2mRuntimeStatus? = null,
        statusMessage: String? = null,
        runningCandidateName: String? = KEEP_RUNNING_CANDIDATE,
    ) {
        synchronized(stateLock) {
            val context = appContext ?: return
            val stateStore = store ?: return
            val effectiveRunningCandidate =
                if (runningCandidateName === KEEP_RUNNING_CANDIDATE) stateFlow.value.runningCandidateName else runningCandidateName
            val runningDnsFingerprint =
                if (effectiveRunningCandidate != null) M2mProcessManager.current()?.effectiveDnsFingerprint else null
            val built =
                M2mStateBuilder.build(
                    context = context,
                    stateStore = stateStore,
                    configs = configs,
                    appMatchProfiles = appMatchProfiles,
                    dnsRules = dnsRules,
                    m2mCoreUrl = m2mCoreUrl,
                    downloadProxy = effectiveDownloadProxy(),
                    current = stateFlow.value,
                    runtimeStatus = runtimeStatus,
                    statusMessage = statusMessage,
                    runningCandidateName = effectiveRunningCandidate,
                    runningDnsFingerprint = runningDnsFingerprint,
                    pendingSwitchCandidateName = switchCoordinator.pendingSwitchCandidateName,
                    pendingRestartReason = pendingRestartReason,
                    activeVpnInternalPort = getActiveVpnInternalPort(),
                    activeProxyPorts = getActiveExternalProxyPorts(),
                    failedProxyPort = portConflictDiagnosis?.port,
                    portConflictReason = portConflictDiagnosis?.reason,
                    suggestedLocalPort = portConflictDiagnosis?.suggestedPort,
                    cooldownProvider = { networkFp -> switchCoordinator.activeCooldownNamesForNetwork(networkFp) },
                )
            if (built.resetManualToAuto) {
                clearPendingSwitch()
            }
            lastPrefetchCandidateName = built.prefetchCandidateName
            lastDecisionReason = built.decisionReason
            updateState(built.uiState)
        }
    }

    private fun updateState(next: M2mUiState) {
        stateFlow.value = next
    }
}

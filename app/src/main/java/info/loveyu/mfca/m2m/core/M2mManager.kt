package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.util.M2mPortConflictDiagnosis
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

object M2mManager : M2mRuntimeApiFacade() {
    const val AUTO_SWITCH_DEBOUNCE_MS = 5_000L
    internal const val PREFETCH_RETRY_BACKOFF_MS = 5 * 60_000L

    /** 主配置重载后建议对正在运行的 M2M 执行的联动动作。 */
    enum class ConfigSyncAction {
        NONE,
        STOP,
        RESTART,
    }

    private val switchCoordinator = M2mSwitchCoordinator(AUTO_SWITCH_DEBOUNCE_MS)

    private val stateFlow = MutableStateFlow(M2mUiState())
    val state: StateFlow<M2mUiState> = stateFlow.asStateFlow()
    private val stateLock = Any()
    private val prefetchRetryAfterMs = ConcurrentHashMap<String, Long>()

    @Volatile private var appContext: Context? = null
    @Volatile private var store: M2mStateStore? = null
    @Volatile private var configs: List<M2mInputConfig> = emptyList()
    @Volatile private var appMatchProfiles: Map<String, AppMatchProfileConfig> = emptyMap()
    @Volatile private var m2mCoreUrl: String? = null
    @Volatile private var configDownloadProxy: String? = null

    @Volatile private var lastPrefetchCandidateName: String? = null
    @Volatile private var lastDecisionReason: String? = null
    @Volatile private var pendingRestartReason: String? = null
    @Volatile private var portConflictDiagnosis: M2mPortConflictDiagnosis? = null

    override fun currentStateStore(): M2mStateStore? = store

    override fun onPreferenceUpdated(
        restartReason: String?,
        targetCandidateName: String?,
        clearPortConflict: Boolean,
    ) {
        if (restartReason != null) {
            markNeedsRestartIfRunning(restartReason, targetCandidateName = targetCandidateName)
        }
        if (clearPortConflict) {
            portConflictDiagnosis = null
        }
        rebuildState()
    }

    override fun onRuntimeLogLevelApplied(level: M2mLogLevel) {
        val currentName = stateFlow.value.runningCandidateName ?: stateFlow.value.activeCandidateName
        if (currentName != null) {
            setOverrideLogLevel(currentName, level)
        }
    }

    private fun markNeedsRestartIfRunning(reason: String, targetCandidateName: String? = null) {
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
    ): ConfigSyncAction =
        synchronized(stateLock) {
            val prevConfigs = configs
            val prevProfiles = appMatchProfiles
            val prevCoreUrl = m2mCoreUrl
            val runningName = stateFlow.value.runningCandidateName ?: M2mProcessManager.current()?.candidateName
            val hasLiveRuntime =
                runningName != null || M2mProcessManager.isRunning() || M2mBridgeProcessManager.isRunning()

            appContext = context.applicationContext
            store = M2mStateStore(context.applicationContext)
            configs = vpnConfigs
            appMatchProfiles = globalAppMatchProfiles
            m2mCoreUrl = pluginUrl
            configDownloadProxy = downloadProxy
            LogManager.logInfo(
                "VPN",
                "M2mManager initialized: ${vpnConfigs.size} configs, ${globalAppMatchProfiles.size} appMatchProfiles, pluginUrl=${pluginUrl?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}, downloadProxy=${downloadProxy?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}",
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
            )
        }

    fun clear() {
        val prevCount = configs.size
        synchronized(stateLock) {
            configs = emptyList()
            appMatchProfiles = emptyMap()
            m2mCoreUrl = null
            pendingRestartReason = null
            portConflictDiagnosis = null
            clearRuntimePorts()
            lastPrefetchCandidateName = null
            lastDecisionReason = null
            clearPendingSwitch()
            switchCoordinator.clearAllCooldowns()
            prefetchRetryAfterMs.clear()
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
    fun checkSwitchDebounceRemainingMs(targetCandidateName: String?, nowMs: Long = System.currentTimeMillis()): Long {
        val (remaining, shouldRebuild) = synchronized(stateLock) { switchCoordinator.checkDebounceLocked(stateFlow.value, targetCandidateName, nowMs) }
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

    /** 回滚指定候选到最近一次成功运行的配置快照。 */
    fun rollbackCandidateConfig(context: Context, candidateName: String): Result<Boolean> =
        M2mConfigCacheManager.rollbackToLastGood(context, candidateName).onSuccess { restored ->
            if (restored) {
                switchCoordinator.clearCandidateCooldown(candidateName)
                markNeedsRestartIfRunning("配置已回滚至上次可用版本，需重启生效", targetCandidateName = candidateName)
                rebuildState()
            }
        }

    /** 回滚 m2m 核心插件到升级前的 `.so.bak` 备份版本。 */
    fun rollbackCorePlugin(context: Context): Result<Unit> =
        M2mCoreManager.rollbackCore(context).map { Unit }.onSuccess {
            switchCoordinator.clearAllCooldowns()
            markNeedsRestartIfRunning("m2m 核心已回滚至上一版本，需重启生效")
            rebuildState()
        }

    // ── 分应用匹配方案与偏好覆盖 ──

    fun createAppMatchProfile(
        profileName: String,
        mode: M2mAccessControlMode = M2mAccessControlMode.include,
        packages: List<String> = emptyList(),
    ): Result<Unit> =
        synchronized(stateLock) {
            M2mAppMatchProfileOps.create(profileName, mode, packages, appMatchProfiles, store, stateFlow.value) {
                markNeedsRestartIfRunning(it)
            }.onSuccess { rebuildState() }
        }

    fun deleteCustomAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            if (M2mAppMatchProfileOps.deleteCustom(profileName, appMatchProfiles, store, stateFlow.value) { markNeedsRestartIfRunning(it) }) {
                rebuildState()
            }
        }

    fun selectGlobalAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            if (M2mAppMatchProfileOps.selectGlobal(profileName, appMatchProfiles, store, stateFlow.value) { markNeedsRestartIfRunning(it) }) {
                rebuildState()
            }
        }

    fun updateAppMatchProfile(profileName: String, mode: M2mAccessControlMode, packages: List<String>) =
        synchronized(stateLock) {
            if (M2mAppMatchProfileOps.update(profileName, mode, packages, appMatchProfiles, store, stateFlow.value) { markNeedsRestartIfRunning(it) }) {
                rebuildState()
            }
        }

    fun resetAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            M2mAppMatchProfileOps.reset(profileName, store, stateFlow.value) { markNeedsRestartIfRunning(it) }
            rebuildState()
        }

    fun getSelectedCandidate(): M2mCandidateState? {
        return stateFlow.value.candidates.firstOrNull { it.isSelected && it.isAvailable }
    }

    // ── 配置下载、核心插件与产物准备 ──

    fun downloadConfig(context: Context, candidateName: String): Result<M2mConfigCacheState> =
        M2mPreparationOps.downloadConfig(
            context = context,
            configs = configs,
            candidateName = candidateName,
            onChanged = {
                switchCoordinator.clearCandidateCooldown(candidateName)
                markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = candidateName)
            },
            onRebuild = { rebuildState() },
        )

    fun deleteCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.deleteCorePlugin(context) { rebuildState() }

    fun downloadCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.downloadCorePlugin(context, m2mCoreUrl, effectiveDownloadProxy()) {
            switchCoordinator.clearAllCooldowns()
            rebuildState()
        }

    data class M2mBatchResult(
        val name: String,
        val success: Boolean,
        val message: String,
    )

    /** 批量下载配置（有界并发，内部复用 YAML 合法性预检与原子写入）。 */
    fun downloadAllConfigs(context: Context, onlyMatched: Boolean = false): List<M2mBatchResult> {
        val results =
            M2mBatchOps.downloadAllConfigs(context, configs, onlyMatched) { configName, changed ->
                prefetchRetryAfterMs.remove(configName)
                switchCoordinator.clearCandidateCooldown(configName)
                if (changed) {
                    markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = configName)
                }
            }
        if (results.isNotEmpty()) {
            rebuildState()
        }
        return results
    }

    /** 批量校验本地缓存配置是否为合法 YAML 映射，并附带当前环境命中状态。 */
    fun validateAllCachedConfigs(context: Context): List<M2mBatchResult> =
        M2mBatchOps.validateAllCachedConfigs(context, configs)

    /** 批量测试所有候选的远端 configUrl 连通性、耗时与 YAML 有效性（有界并发，不覆盖本地缓存）。 */
    fun testAllConfigUrls(context: Context): List<M2mBatchResult> =
        M2mBatchOps.testAllConfigUrls(context, configs)

    fun deleteConfigCache(context: Context, candidateName: String): Result<M2mConfigCacheState> =
        M2mPreparationOps.deleteConfigCache(context, configs, candidateName) { rebuildState() }

    /**
     * Called on every tick. Checks each candidate's auto-refresh schedule and downloads
     * if due. Returns true if a running candidate's config changed (caller should restart VPN).
     */
    fun onTick(context: Context): Boolean =
        M2mPreparationOps.runPeriodicRefresh(
            context = context,
            configs = configs,
            runningCandidateName = { stateFlow.value.runningCandidateName },
            lastPrefetchCandidateName = lastPrefetchCandidateName,
            prefetchRetryAfterMs = prefetchRetryAfterMs,
            prefetchBackoffMs = PREFETCH_RETRY_BACKOFF_MS,
            onRebuild = { rebuildState() },
        )

    fun prepareSelectedCandidate(context: Context): Result<PreparedM2mArtifacts> =
        M2mPreparationOps.prepareSelectedCandidate(
            context = context,
            selected = getSelectedCandidate(),
            store = store,
            m2mCoreUrl = m2mCoreUrl,
            downloadProxy = effectiveDownloadProxy(),
            onStatusChange = { status, msg -> updateRuntimeStatus(status, msg) },
        )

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
            val built =
                M2mStateBuilder.build(
                    context = context,
                    stateStore = stateStore,
                    configs = configs,
                    appMatchProfiles = appMatchProfiles,
                    m2mCoreUrl = m2mCoreUrl,
                    downloadProxy = effectiveDownloadProxy(),
                    current = stateFlow.value,
                    runtimeStatus = runtimeStatus,
                    statusMessage = statusMessage,
                    runningCandidateName = effectiveRunningCandidate,
                    pendingSwitchCandidateName = switchCoordinator.pendingTargetKey,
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

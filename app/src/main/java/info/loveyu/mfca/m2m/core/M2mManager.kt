package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mProviderClient
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.models.M2mDnsQueryResult
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderInfo
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mTrafficStats
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

object M2mManager {
    const val AUTO_SWITCH_DEBOUNCE_MS = 5_000L
    internal const val PREFETCH_RETRY_BACKOFF_MS = 5 * 60_000L

    /** 主配置重载后建议对正在运行的 M2M 执行的联动动作。 */
    enum class ConfigSyncAction {
        NONE,
        STOP,
        RESTART,
    }

    private val trafficCollector = M2mTrafficStatsCollector()
    private val switchCoordinator = M2mSwitchCoordinator(AUTO_SWITCH_DEBOUNCE_MS)

    val trafficStats: StateFlow<M2mTrafficStats?> get() = trafficCollector.trafficStats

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

    @Volatile private var apiPort: Int = 0
    @Volatile private var apiSecret: String = ""
    @Volatile private var localProxyPort: Int = 0

    @Volatile private var lastPrefetchCandidateName: String? = null
    @Volatile private var lastDecisionReason: String? = null
    @Volatile private var pendingRestartReason: String? = null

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
            lastPrefetchCandidateName = null
            lastDecisionReason = null
            clearPendingSwitch()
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

    fun onTunEstablished(ifaceName: String?) {
        trafficCollector.onTunEstablished(ifaceName)
    }

    fun onApiReady(port: Int, secret: String, scope: CoroutineScope, proxyPort: Int = 0) {
        apiPort = port
        apiSecret = secret
        localProxyPort = proxyPort
        trafficCollector.apiPort = port
        trafficCollector.apiSecret = secret
        trafficCollector.onApiReady(port, secret, scope)
    }

    /** 当前运行态 M2M 本地 mixed-port（未运行时返回 0）。 */
    fun getLocalProxyPort(): Int = localProxyPort

    fun onTunDestroyed() {
        trafficCollector.onTunDestroyed()
        apiPort = 0
        apiSecret = ""
        localProxyPort = 0
    }

    fun stopTrafficPolling() {
        trafficCollector.stopTrafficPolling()
    }

    fun refreshTrafficStats() {
        trafficCollector.refreshTrafficStats()
    }

    fun logTrafficStats() {
        trafficCollector.logTrafficStats()
    }

    fun refresh() {
        LogManager.logDebug("VPN", "M2mManager refresh triggered")
        rebuildState()
    }

    fun setEnabled(enabled: Boolean) {
        val prev = stateFlow.value.isEnabled
        store?.setGlobalEnabled(enabled)
        LogManager.logInfo("VPN", "m2m ${if (enabled) "enabled" else "disabled"} (was: $prev)")
        rebuildState(
            runtimeStatus = if (enabled) M2mRuntimeStatus.idle else M2mRuntimeStatus.disabled,
            statusMessage = if (enabled) "m2m 已启用，等待启动核心" else "m2m is disabled",
            runningCandidateName = if (enabled) stateFlow.value.runningCandidateName else null,
        )
    }

    fun selectCandidate(name: String) {
        selectManualCandidate(name).onFailure { error ->
            LogManager.logWarn("VPN", "Candidate manual selection rejected: ${error.message}")
        }
    }

    /** 在当前网络环境下临时手动选中指定候选（仅允许 enabled && 网络命中 && 已缓存）。 */
    fun selectManualCandidate(name: String): Result<Unit> =
        switchCoordinator.selectManualCandidate(appContext, store, configs, stateFlow.value, name).onSuccess {
            rebuildState()
        }

    /** 恢复自动规则切换模式，清除当前网络的手动临时选择。 */
    fun switchToAutoMode() {
        switchCoordinator.switchToAutoMode(appContext, store)
        rebuildState()
    }

    private fun clearPendingSwitch() {
        switchCoordinator.clearPending()
    }

    /** 评估自动切换防抖窗口（5 秒），返回 0L 表示可立即执行，否则返回剩余等待毫秒数。 */
    fun checkSwitchDebounceRemainingMs(targetCandidateName: String?, nowMs: Long = System.currentTimeMillis()): Long {
        val (remaining, shouldRebuild) =
            synchronized(stateLock) {
                switchCoordinator.checkDebounceLocked(stateFlow.value, targetCandidateName, nowMs)
            }
        if (shouldRebuild) rebuildState()
        return remaining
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

    private inline fun <T> updateSetting(
        prev: T,
        next: T,
        restartReason: String,
        targetCandidateName: String? = null,
        applyValue: (M2mStateStore) -> Unit,
    ) {
        val stateStore = store ?: return
        applyValue(stateStore)
        if (prev != next) {
            markNeedsRestartIfRunning(restartReason, targetCandidateName = targetCandidateName)
            rebuildState()
        }
    }

    fun setCandidateAppMatchProfileOverride(candidateName: String, profileName: String?) =
        updateSetting(
            prev = store?.getCandidateAppMatchProfileOverride(candidateName),
            next = profileName,
            restartReason = "分应用匹配绑定已修改，需重启生效",
            targetCandidateName = candidateName,
        ) { it.setCandidateAppMatchProfileOverride(candidateName, profileName) }

    fun getCandidateAppMatchProfileOverride(candidateName: String): String? =
        store?.getCandidateAppMatchProfileOverride(candidateName)

    fun getGlobalLocalPort(): Int? = store?.getGlobalLocalPort()

    fun setGlobalLocalPort(port: Int?) =
        updateSetting(store?.getGlobalLocalPort(), port, "全局本地端口已修改，需重启生效") {
            it.setGlobalLocalPort(port)
        }

    fun getOverridePort(candidateName: String): Int? = store?.getGlobalLocalPort()

    fun setOverridePort(candidateName: String, port: Int?) = setGlobalLocalPort(port)

    fun getOverrideRuleMode(candidateName: String): M2mRuleMode? = store?.getRuleMode(candidateName)

    fun setOverrideRuleMode(candidateName: String, mode: M2mRuleMode?) =
        updateSetting(store?.getRuleMode(candidateName), mode, "规则模式已修改，需重启生效", candidateName) {
            it.setRuleMode(candidateName, mode)
        }

    fun getOverrideLogLevel(candidateName: String): M2mLogLevel? = store?.getLogLevel(candidateName)

    fun setOverrideLogLevel(candidateName: String, level: M2mLogLevel?) =
        updateSetting(store?.getLogLevel(candidateName), level, "日志级别已修改，需重启生效", candidateName) {
            it.setLogLevel(candidateName, level)
        }

    fun getUdpRelay(candidateName: String): Boolean = store?.getUdpRelay(candidateName) ?: false

    fun setUdpRelay(candidateName: String, enabled: Boolean?) =
        updateSetting(store?.getUdpRelay(candidateName), enabled, "UDP 转发设置已修改，需重启生效", candidateName) {
            it.setUdpRelay(candidateName, enabled)
        }

    fun getIpv6(candidateName: String): Boolean = store?.getIpv6(candidateName) ?: false

    fun setIpv6(candidateName: String, enabled: Boolean?) =
        updateSetting(store?.getIpv6(candidateName), enabled, "IPv6 设置已修改，需重启生效", candidateName) {
            it.setIpv6(candidateName, enabled)
        }

    fun getDnsHijack(candidateName: String): Boolean = store?.getDnsHijack(candidateName) ?: true

    fun setDnsHijack(candidateName: String, enabled: Boolean?) =
        updateSetting(store?.getDnsHijack(candidateName), enabled, "DNS 劫持设置已修改，需重启生效", candidateName) {
            it.setDnsHijack(candidateName, enabled)
        }

    fun getDownloadProxyOverride(): String? = store?.getDownloadProxy()

    fun setDownloadProxyOverride(proxy: String?) {
        store?.setDownloadProxy(proxy)
        rebuildState()
    }

    fun getGlobalExcludePackages(): List<String> = store?.getGlobalExcludePackages() ?: emptyList()

    fun setGlobalExcludePackages(packages: List<String>) =
        updateSetting(
            prev = (store?.getGlobalExcludePackages() ?: emptyList()).toSet(),
            next = packages.toSet(),
            restartReason = "全局排除应用已修改，需重启生效",
        ) { it.setGlobalExcludePackages(packages) }

    fun getSelectedCandidate(): M2mCandidateState? {
        return stateFlow.value.candidates.firstOrNull { it.isSelected && it.isAvailable }
    }

    // ── 配置下载、核心插件与产物准备 ──

    fun downloadConfig(context: Context, candidateName: String): Result<M2mConfigCacheState> =
        M2mPreparationOps.downloadConfig(
            context = context,
            configs = configs,
            candidateName = candidateName,
            onChanged = { markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = candidateName) },
            onRebuild = { rebuildState() },
        )

    fun deleteCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.deleteCorePlugin(context) { rebuildState() }

    fun downloadCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.downloadCorePlugin(context, m2mCoreUrl, effectiveDownloadProxy()) { rebuildState() }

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
                runningCandidateName = stateFlow.value.runningCandidateName,
            )
        }
    }

    private fun rebuildState(
        runtimeStatus: M2mRuntimeStatus? = null,
        statusMessage: String? = null,
        runningCandidateName: String? = stateFlow.value.runningCandidateName,
    ) {
        synchronized(stateLock) {
            val context = appContext ?: return
            val stateStore = store ?: return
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
                    runningCandidateName = runningCandidateName,
                    pendingSwitchCandidateName = switchCoordinator.pendingTargetKey,
                    pendingRestartReason = pendingRestartReason,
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

    // ── Provider (external resource) API via m2m core REST API ──

    fun isApiReady(): Boolean = apiPort > 0

    fun getApiPort(): Int = apiPort

    fun getApiSecret(): String = apiSecret

    fun fetchProviders(): Result<Map<String, M2mProviderInfo>> =
        M2mProviderClient.fetchProviders(apiPort, apiSecret)

    fun updateProvider(name: String, type: M2mProviderType): Result<Unit> =
        M2mProviderClient.updateProvider(apiPort, apiSecret, name, type)

    fun updateAllProviders(type: M2mProviderType): Result<Unit> =
        M2mProviderClient.updateAllProviders(apiPort, apiSecret, type)

    // ── Runtime Proxy / Provider Detail / Connections API ──

    fun fetchProxies(): Result<List<M2mProxyInfo>> =
        M2mRuntimeApiClient.fetchProxies(apiPort, apiSecret)

    fun selectProxy(groupName: String, proxyName: String): Result<Unit> =
        M2mRuntimeApiClient.selectProxy(apiPort, apiSecret, groupName, proxyName)

    fun testProxyDelay(
        name: String,
        url: String = M2mRuntimeApiClient.DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = M2mRuntimeApiClient.DEFAULT_DELAY_TIMEOUT_MS,
    ): Result<Int> = M2mRuntimeApiClient.testProxyDelay(apiPort, apiSecret, name, url, timeoutMs)

    fun fetchProviderDetails(): Result<List<M2mProviderDetail>> =
        M2mRuntimeApiClient.fetchProviderDetails(apiPort, apiSecret)

    fun healthcheckProvider(name: String): Result<Unit> =
        M2mRuntimeApiClient.healthcheckProvider(apiPort, apiSecret, name)

    fun fetchConnections(): Result<M2mConnectionsSnapshot> =
        M2mRuntimeApiClient.fetchConnections(apiPort, apiSecret)

    fun closeConnection(id: String): Result<Unit> =
        M2mRuntimeApiClient.closeConnection(apiPort, apiSecret, id)

    fun closeAllConnections(): Result<Unit> =
        M2mRuntimeApiClient.closeAllConnections(apiPort, apiSecret)

    fun flushDnsCache(): Result<Unit> =
        M2mRuntimeApiClient.flushDnsCache(apiPort, apiSecret)

    fun queryDns(name: String, type: String = "A"): Result<M2mDnsQueryResult> =
        M2mRuntimeApiClient.queryDns(apiPort, apiSecret, name, type)

    /** 热更新运行中 mihomo 的 log-level，并同步刷新当前活跃候选状态。 */
    fun applyRuntimeLogLevel(level: M2mLogLevel): Result<Unit> =
        M2mRuntimeApiClient.patchLogLevel(apiPort, apiSecret, level).onSuccess {
            val currentName = stateFlow.value.runningCandidateName ?: stateFlow.value.activeCandidateName
            if (currentName != null) {
                setOverrideLogLevel(currentName, level)
            }
        }
}

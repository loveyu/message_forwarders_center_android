package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.config.M2mProfileManager
import info.loveyu.mfca.m2m.config.M2mProviderClient
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.models.M2mAppMatchProfileState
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
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object M2mManager {
    private const val LOCAL_PROXY_PORT = 17890
    const val AUTO_SWITCH_DEBOUNCE_MS = 5_000L
    internal const val PREFETCH_RETRY_BACKOFF_MS = 5 * 60_000L
    private const val BATCH_MAX_CONCURRENCY = 4

    private val trafficCollector = M2mTrafficStatsCollector()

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

    @Volatile private var pendingSwitchCandidateName: String? = null
    @Volatile private var pendingSwitchSinceMs: Long = 0L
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
    ) {
        appContext = context.applicationContext
        store = M2mStateStore(context.applicationContext)
        configs = vpnConfigs
        appMatchProfiles = globalAppMatchProfiles
        m2mCoreUrl = pluginUrl
        configDownloadProxy = downloadProxy
        LogManager.logInfo(
            "VPN",
            "M2mManager initialized: ${vpnConfigs.size} configs, ${globalAppMatchProfiles.size} appMatchProfiles, pluginUrl=${pluginUrl?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}, downloadProxy=${downloadProxy?.let { info.loveyu.mfca.util.SensitiveRedactor.redactUrl(it) }}"
        )
        rebuildState()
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

    /**
     * 在当前网络环境下临时手动选中指定候选。
     * 硬性约束：仅允许选择 enabled=true 且满足 when/deny（未被 deny）且已缓存的候选。
     */
    fun selectManualCandidate(name: String): Result<Unit> {
        val context = appContext ?: return Result.failure(IllegalStateException("M2mManager 未初始化"))
        val stateStore = store ?: return Result.failure(IllegalStateException("M2mManager 未初始化"))
        val config =
            configs.firstOrNull { it.name == name }
                ?: return Result.failure(IllegalArgumentException("未找到候选配置: $name"))
        if (!config.enabled) {
            return Result.failure(IllegalStateException("候选 $name 已在配置中禁用"))
        }
        val networkResult = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
        if (!networkResult.enabled) {
            return Result.failure(
                IllegalStateException(
                    "候选 $name 在当前网络环境不可用: ${networkResult.reason ?: "未满足条件"}",
                ),
            )
        }
        if (!M2mConfigCacheManager.inspect(context, config).isCached) {
            return Result.failure(IllegalStateException("候选 $name 配置尚未缓存，请先下载"))
        }
        val snapshot = NetworkChecker.getCurrentSnapshot(context)
        val fp = M2mSwitchResolver.formatNetworkFingerprint(snapshot.networkType, snapshot.ssid, snapshot.bssid)
        val summary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
        val from = stateFlow.value.runningCandidateName ?: stateFlow.value.activeCandidateName
        stateStore.setManualSelection(name, fp)
        clearPendingSwitch()
        stateStore.appendSwitchRecord(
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
        rebuildState()
        return Result.success(Unit)
    }

    /** 恢复自动规则切换模式，清除当前网络的手动临时选择。 */
    fun switchToAutoMode() {
        val context = appContext ?: return
        val stateStore = store ?: return
        val wasManual = stateStore.getSwitchMode() == M2mSwitchMode.manual
        stateStore.clearManualSelection()
        clearPendingSwitch()
        if (wasManual) {
            val snapshot = NetworkChecker.getCurrentSnapshot(context)
            val summary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
            LogManager.logInfo("VPN", "Switch mode reset to auto manually ($summary)")
        }
        rebuildState()
    }

    private fun clearPendingSwitch() {
        pendingSwitchCandidateName = null
        pendingSwitchSinceMs = 0L
    }

    /**
     * 评估自动切换防抖窗口（5 秒）。
     * - 手动模式跳过防抖，立即允许切换；
     * - 自动模式目标变化后等待 [AUTO_SWITCH_DEBOUNCE_MS] 毫秒再返回 0L（可执行）。
     * @return 0L 表示可以立即切换；大于 0 表示还需等待的毫秒数。
     */
    fun checkSwitchDebounceRemainingMs(targetCandidateName: String?, nowMs: Long = System.currentTimeMillis()): Long {
        var shouldRebuild = false
        val remaining = synchronized(stateLock) {
            val currentState = stateFlow.value
            if (targetCandidateName == null || targetCandidateName == currentState.runningCandidateName) {
                if (pendingSwitchCandidateName != null) {
                    clearPendingSwitch()
                    shouldRebuild = true
                }
                return@synchronized 0L
            }
            // 冷启动或正在切换中时不进入防抖，避免首启延迟和重复打印防抖日志
            if (currentState.runningCandidateName == null || currentState.isBusy) {
                clearPendingSwitch()
                return@synchronized 0L
            }
            if (currentState.switchMode == M2mSwitchMode.manual) {
                clearPendingSwitch()
                return@synchronized 0L
            }
            if (pendingSwitchCandidateName != targetCandidateName) {
                pendingSwitchCandidateName = targetCandidateName
                pendingSwitchSinceMs = nowMs
                LogManager.logInfo("VPN", "Auto-switch debouncing: waiting ${AUTO_SWITCH_DEBOUNCE_MS}ms before switching to $targetCandidateName")
                shouldRebuild = true
                return@synchronized AUTO_SWITCH_DEBOUNCE_MS
            }
            val elapsed = nowMs - pendingSwitchSinceMs
            if (elapsed >= AUTO_SWITCH_DEBOUNCE_MS) {
                clearPendingSwitch()
                return@synchronized 0L
            }
            AUTO_SWITCH_DEBOUNCE_MS - elapsed
        }
        if (shouldRebuild) rebuildState()
        return remaining
    }

    private val builtInLockedProfiles = setOf("global", "proxyOnly")

    private val defaultAppMatchProfiles: Map<String, AppMatchProfileConfig> =
        linkedMapOf(
            "global" to AppMatchProfileConfig(mode = M2mAccessControlMode.acceptAll, packages = emptyList()),
            "proxyOnly" to AppMatchProfileConfig(mode = M2mAccessControlMode.proxyOnly, packages = emptyList()),
        )

    private fun effectiveAppMatchProfileDefs(): Map<String, AppMatchProfileConfig> {
        val base = appMatchProfiles.ifEmpty { defaultAppMatchProfiles }
        val customNames = store?.getCustomAppMatchProfileNames().orEmpty()
        if (customNames.isEmpty()) return base
        val merged = LinkedHashMap(base)
        customNames.forEach { name ->
            if (name !in builtInLockedProfiles && !merged.containsKey(name)) {
                merged[name] = AppMatchProfileConfig(mode = M2mAccessControlMode.include, packages = emptyList())
            }
        }
        return merged
    }

    fun createAppMatchProfile(
        profileName: String,
        mode: M2mAccessControlMode = M2mAccessControlMode.include,
        packages: List<String> = emptyList(),
    ): Result<Unit> {
        val trimmed = profileName.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("方案名称不能为空"))
        }
        if (!trimmed.matches(Regex("^[a-zA-Z0-9._-]+$"))) {
            return Result.failure(IllegalArgumentException("方案名称仅支持字母、数字、点、下划线和短横线"))
        }
        if (trimmed in builtInLockedProfiles) {
            return Result.failure(IllegalArgumentException("不能覆盖内置方案 $trimmed"))
        }
        synchronized(stateLock) {
            val stateStore = store ?: return Result.failure(IllegalStateException("M2mManager 尚未初始化"))
            val baseDefs = appMatchProfiles.ifEmpty { defaultAppMatchProfiles }
            if (!baseDefs.containsKey(trimmed)) {
                stateStore.addCustomAppMatchProfileName(trimmed)
            }
            stateStore.setAppMatchProfileOverride(trimmed, mode, packages)
            val running = stateFlow.value.runningCandidateName
            val runningProfile =
                running?.let { name ->
                    stateFlow.value.candidates.firstOrNull { it.config.name == name }?.effectiveAppMatchProfileName
                }
            if (running != null && runningProfile == trimmed) {
                markNeedsRestartIfRunning("分应用方案 $trimmed 已更新，需重启生效")
            }
            rebuildState()
        }
        return Result.success(Unit)
    }

    fun deleteCustomAppMatchProfile(profileName: String) {
        synchronized(stateLock) {
            val stateStore = store ?: return
            if (profileName in builtInLockedProfiles) return
            val baseDefs = appMatchProfiles.ifEmpty { defaultAppMatchProfiles }
            if (baseDefs.containsKey(profileName)) {
                // YAML 中已定义的方案只允许恢复默认，不删除
                resetAppMatchProfile(profileName)
                return
            }
            val running = stateFlow.value.runningCandidateName
            val runningProfile =
                running?.let { name ->
                    stateFlow.value.candidates.firstOrNull { it.config.name == name }?.effectiveAppMatchProfileName
                }
            stateStore.removeCustomAppMatchProfileName(profileName)
            stateStore.clearAppMatchProfileOverride(profileName)
            if (stateStore.getSelectedAppMatchProfile() == profileName) {
                stateStore.setSelectedAppMatchProfile(null)
            }
            if (running != null && runningProfile == profileName) {
                markNeedsRestartIfRunning("分应用方案 $profileName 已删除，需重启生效")
            }
            rebuildState()
        }
    }

    fun selectGlobalAppMatchProfile(profileName: String) {
        synchronized(stateLock) {
            if (!effectiveAppMatchProfileDefs().containsKey(profileName)) {
                LogManager.logWarn("VPN", "Attempted to select unknown appMatchProfile: $profileName")
                return
            }
            val stateStore = store ?: return
            val prev = stateStore.getSelectedAppMatchProfile()
            stateStore.setSelectedAppMatchProfile(profileName)
            if (prev != profileName) {
                val running = stateFlow.value.runningCandidateName
                val runningBound =
                    running?.let { name ->
                        stateFlow.value.candidates.firstOrNull { it.config.name == name }?.boundAppMatchProfileName
                    }
                if (running != null && runningBound == null) {
                    markNeedsRestartIfRunning("全局分应用方案已切换至 $profileName，需重启生效")
                }
                rebuildState()
            }
        }
    }

    fun updateAppMatchProfile(profileName: String, mode: M2mAccessControlMode, packages: List<String>) {
        if (profileName in builtInLockedProfiles) {
            LogManager.logWarn("VPN", "Attempted to modify built-in read-only appMatchProfile: $profileName")
            return
        }
        synchronized(stateLock) {
            if (!effectiveAppMatchProfileDefs().containsKey(profileName)) {
                LogManager.logWarn("VPN", "Attempted to update unknown appMatchProfile: $profileName")
                return
            }
            store?.setAppMatchProfileOverride(profileName, mode, packages)
            val running = stateFlow.value.runningCandidateName
            val runningProfile =
                running?.let { name ->
                    stateFlow.value.candidates.firstOrNull { it.config.name == name }?.effectiveAppMatchProfileName
                }
            if (running != null && runningProfile == profileName) {
                markNeedsRestartIfRunning("分应用方案 $profileName 已修改，需重启生效")
            }
            rebuildState()
        }
    }

    fun resetAppMatchProfile(profileName: String) {
        synchronized(stateLock) {
            store?.clearAppMatchProfileOverride(profileName)
            val running = stateFlow.value.runningCandidateName
            val runningProfile =
                running?.let { name ->
                    stateFlow.value.candidates.firstOrNull { it.config.name == name }?.effectiveAppMatchProfileName
                }
            if (running != null && runningProfile == profileName) {
                markNeedsRestartIfRunning("分应用方案 $profileName 已恢复 YAML 默认，需重启生效")
            }
            rebuildState()
        }
    }

    fun setCandidateAppMatchProfileOverride(candidateName: String, profileName: String?) {
        val stateStore = store ?: return
        val prev = stateStore.getCandidateAppMatchProfileOverride(candidateName)
        stateStore.setCandidateAppMatchProfileOverride(candidateName, profileName)
        if (prev != profileName) {
            markNeedsRestartIfRunning("分应用匹配绑定已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getCandidateAppMatchProfileOverride(candidateName: String): String? =
        store?.getCandidateAppMatchProfileOverride(candidateName)

    fun getGlobalLocalPort(): Int? = store?.getGlobalLocalPort()

    fun setGlobalLocalPort(port: Int?) {
        val prev = store?.getGlobalLocalPort()
        store?.setGlobalLocalPort(port)
        if (prev != port) {
            markNeedsRestartIfRunning("全局本地端口已修改，需重启生效")
            rebuildState()
        }
    }

    fun getOverridePort(candidateName: String): Int? = store?.getGlobalLocalPort()

    fun setOverridePort(candidateName: String, port: Int?) {
        setGlobalLocalPort(port)
    }

    fun getOverrideRuleMode(candidateName: String): M2mRuleMode? = store?.getRuleMode(candidateName)

    fun setOverrideRuleMode(candidateName: String, mode: M2mRuleMode?) {
        val prev = store?.getRuleMode(candidateName)
        store?.setRuleMode(candidateName, mode)
        if (prev != mode) {
            markNeedsRestartIfRunning("规则模式已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getOverrideLogLevel(candidateName: String): M2mLogLevel? = store?.getLogLevel(candidateName)

    fun setOverrideLogLevel(candidateName: String, level: M2mLogLevel?) {
        val prev = store?.getLogLevel(candidateName)
        store?.setLogLevel(candidateName, level)
        if (prev != level) {
            markNeedsRestartIfRunning("日志级别已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getUdpRelay(candidateName: String): Boolean = store?.getUdpRelay(candidateName) ?: false

    fun setUdpRelay(candidateName: String, enabled: Boolean?) {
        val prev = store?.getUdpRelay(candidateName)
        store?.setUdpRelay(candidateName, enabled)
        if (prev != enabled) {
            markNeedsRestartIfRunning("UDP 转发设置已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getIpv6(candidateName: String): Boolean = store?.getIpv6(candidateName) ?: false

    fun setIpv6(candidateName: String, enabled: Boolean?) {
        val prev = store?.getIpv6(candidateName)
        store?.setIpv6(candidateName, enabled)
        if (prev != enabled) {
            markNeedsRestartIfRunning("IPv6 设置已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getDnsHijack(candidateName: String): Boolean = store?.getDnsHijack(candidateName) ?: true

    fun setDnsHijack(candidateName: String, enabled: Boolean?) {
        val prev = store?.getDnsHijack(candidateName)
        store?.setDnsHijack(candidateName, enabled)
        if (prev != enabled) {
            markNeedsRestartIfRunning("DNS 劫持设置已修改，需重启生效", targetCandidateName = candidateName)
            rebuildState()
        }
    }

    fun getDownloadProxyOverride(): String? = store?.getDownloadProxy()

    fun setDownloadProxyOverride(proxy: String?) {
        store?.setDownloadProxy(proxy)
        rebuildState()
    }

    fun getGlobalExcludePackages(): List<String> = store?.getGlobalExcludePackages() ?: emptyList()

    fun setGlobalExcludePackages(packages: List<String>) {
        val prev = store?.getGlobalExcludePackages() ?: emptyList()
        store?.setGlobalExcludePackages(packages)
        if (prev.toSet() != packages.toSet()) {
            markNeedsRestartIfRunning("全局排除应用已修改，需重启生效")
            rebuildState()
        }
    }

    fun getSelectedCandidate(): M2mCandidateState? {
        return stateFlow.value.candidates.firstOrNull { it.isSelected && it.isAvailable }
    }

    fun downloadConfig(context: Context, candidateName: String): Result<M2mConfigCacheState> {
        val config =
            configs.firstOrNull { it.name == candidateName }
                ?: return Result.failure(IllegalArgumentException("Unknown m2m candidate: $candidateName"))
        LogManager.logInfo("VPN", "Downloading config for $candidateName: ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(config.configUrl)}")
        val result = M2mConfigCacheManager.downloadConfig(context, config)
        result.onSuccess { changed ->
            LogManager.logInfo("VPN", "Config download succeeded for $candidateName (changed=$changed)")
            if (changed) {
                markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = candidateName)
            }
        }
            .onFailure { LogManager.logError("VPN", "Config download failed for $candidateName: ${it.message}") }
        return result.map {
            rebuildState()
            M2mConfigCacheManager.inspect(context, config)
        }
    }

    fun deleteCorePlugin(context: Context): Result<Unit> = runCatching {
        LogManager.logInfo("VPN", "Deleting m2m core plugin")
        M2mCoreManager.deleteCore(context)
        rebuildState()
    }.onFailure { LogManager.logError("VPN", "Failed to delete m2m core plugin: ${it.message}") }

    fun downloadCorePlugin(context: Context): Result<Unit> = runCatching {
        val url = m2mCoreUrl ?: throw IllegalStateException("未配置 plugin.m2mCore 下载地址")
        LogManager.logInfo("VPN", "Downloading m2m core plugin from ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url)}")
        M2mCoreManager.downloadCore(context, url, effectiveDownloadProxy()).getOrThrow()
        rebuildState()
    }.onFailure { LogManager.logError("VPN", "Failed to download m2m core plugin: ${it.message}") }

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

    fun deleteConfigCache(context: Context, candidateName: String): Result<M2mConfigCacheState> {
        val config =
            configs.firstOrNull { it.name == candidateName }
                ?: return Result.failure(IllegalArgumentException("Unknown m2m candidate: $candidateName"))
        return M2mConfigCacheManager.deleteCache(context, candidateName).map {
            rebuildState()
            M2mConfigCacheManager.inspect(context, config)
        }
    }

    /**
     * Called on every tick. Checks each candidate's auto-refresh schedule and downloads
     * if due. Returns true if a running candidate's config changed (caller should restart VPN).
     */
    fun onTick(context: Context): Boolean {
        val now = System.currentTimeMillis()
        var runningConfigChanged = false
        configs.forEach { config ->
            if (config.refreshIntervalMs <= 0) return@forEach
            val cacheState = M2mConfigCacheManager.inspect(context, config)
            val nextRefreshMs = cacheState.nextRefreshMs ?: return@forEach
            if (now < nextRefreshMs) return@forEach
            LogManager.logInfo("VPN", "Auto-refreshing config for ${config.name}")
            M2mConfigCacheManager.downloadConfig(context, config)
                .onSuccess { changed ->
                    rebuildState()
                    if (changed && stateFlow.value.runningCandidateName == config.name) {
                        LogManager.logInfo(
                            "VPN",
                            "Config changed for running candidate ${config.name}, signalling restart",
                        )
                        runningConfigChanged = true
                    }
                }
                .onFailure { error ->
                    LogManager.logWarn(
                        "VPN",
                        "Auto-refresh failed for ${config.name}: ${error.message}",
                    )
                }
        }
        // 高优命中但未缓存的候选，在后台单飞线程中自动预下载（失败后冷却避免每个 tick 重复请求）
        val prefetchName = lastPrefetchCandidateName
        if (prefetchName != null && now >= (prefetchRetryAfterMs[prefetchName] ?: 0L)) {
            val prefetchConfig = configs.firstOrNull { it.name == prefetchName }
            if (prefetchConfig != null && !M2mConfigCacheManager.inspect(context, prefetchConfig).isCached) {
                LogManager.logInfo("VPN", "Prefetching matched uncached candidate: $prefetchName")
                M2mConfigCacheManager.downloadConfig(context, prefetchConfig)
                    .onSuccess {
                        prefetchRetryAfterMs.remove(prefetchName)
                        rebuildState()
                        LogManager.logInfo("VPN", "Prefetch succeeded for $prefetchName")
                    }
                    .onFailure { error ->
                        prefetchRetryAfterMs[prefetchName] = System.currentTimeMillis() + PREFETCH_RETRY_BACKOFF_MS
                        LogManager.logWarn(
                            "VPN",
                            "Prefetch failed for $prefetchName (backoff ${PREFETCH_RETRY_BACKOFF_MS / 1000}s): ${error.message}",
                        )
                    }
            }
        }
        return runningConfigChanged
    }

    fun prepareSelectedCandidate(context: Context): Result<PreparedM2mArtifacts> {
        val selected = getSelectedCandidate()
            ?: return Result.failure(IllegalStateException("No available m2m candidate selected"))
        LogManager.logInfo("VPN", "Preparing VPN candidate ${selected.config.name}")
        updateRuntimeStatus(M2mRuntimeStatus.preparing, "Preparing ${selected.config.name}")

        // Step 1: Ensure config is cached (auto-download if needed)
        val cachedSource =
            M2mConfigCacheManager.getCachedSourceFile(context, selected.config.name)
                ?: run {
                    updateRuntimeStatus(M2mRuntimeStatus.preparing, "Downloading config for ${selected.config.name}")
                    LogManager.logInfo("VPN", "Config not cached, auto-downloading for ${selected.config.name}")
                    val dlResult = M2mConfigCacheManager.downloadConfig(context, selected.config)
                    dlResult.onFailure { e ->
                        LogManager.logError("VPN", "Config download failed for ${selected.config.name}: ${e.message}")
                    }
                    dlResult.getOrNull()
                        ?.let { M2mConfigCacheManager.getCachedSourceFile(context, selected.config.name) }
                }
        if (cachedSource == null) {
            LogManager.logError("VPN", "Failed to download config for ${selected.config.name}")
            updateRuntimeStatus(M2mRuntimeStatus.error, "Failed to download config for ${selected.config.name}")
            return Result.failure(IllegalStateException("Failed to download config for ${selected.config.name}"))
        }

        // Step 2: Ensure core is available (auto-download if needed)
        return M2mCoreManager.ensureCore(context, m2mCoreUrl, effectiveDownloadProxy()).map { coreFile ->
            LogManager.logInfo("VPN", "Prepared m2m core for ${selected.config.name}: ${coreFile.absolutePath}")
            val effectivePort = store?.getGlobalLocalPort() ?: LOCAL_PROXY_PORT
            val effectiveRuleMode = store?.getRuleMode(selected.config.name)
            val effectiveLogLevel = store?.getLogLevel(selected.config.name)
            val effectiveUdpRelay = store?.getUdpRelay(selected.config.name) ?: false
            val effectiveIpv6 = store?.getIpv6(selected.config.name) ?: false
            val effectiveDnsHijack = store?.getDnsHijack(selected.config.name) ?: true
            val apiPort = ServerSocket(0).use { it.localPort }
            val apiSecret = store?.getOrCreateApiSecret() ?: ""
            LogManager.logDebug("VPN", "Effective settings for ${selected.config.name}: port=$effectivePort, apiPort=$apiPort, ruleMode=$effectiveRuleMode, logLevel=$effectiveLogLevel, udpRelay=$effectiveUdpRelay, dnsHijack=$effectiveDnsHijack")
            val profileFile = M2mProfileManager.buildRuntimeProfile(
                context,
                selected.config.name,
                cachedSource.readText(),
                effectivePort,
                apiPort,
                apiSecret,
                effectiveRuleMode,
                effectiveLogLevel,
            ).getOrThrow()
            LogManager.logInfo("VPN", "Prepared VPN profile for ${selected.config.name}: ${profileFile.absolutePath}")
            PreparedM2mArtifacts(
                candidate = selected.config,
                coreFilePath = coreFile.absolutePath,
                profileFilePath = profileFile.absolutePath,
                localProxyPort = effectivePort,
                apiPort = apiPort,
                apiSecret = apiSecret,
                udpRelay = effectiveUdpRelay,
                dnsHijack = effectiveDnsHijack,
                logLevel = effectiveLogLevel,
                ipv6 = effectiveIpv6,
            )
        }.onSuccess {
            updateRuntimeStatus(M2mRuntimeStatus.prepared, "Prepared ${it.candidate.name}")
        }.onFailure { error ->
            LogManager.logError("VPN", "Failed to prepare VPN artifacts: ${error.message}")
            updateRuntimeStatus(M2mRuntimeStatus.error, error.message ?: "Failed to prepare m2m")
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
    ) = synchronized(stateLock) {
        val current = stateFlow.value
        val effectiveRuntimeStatus = runtimeStatus ?: current.runtimeStatus
        val effectiveStatusMessage = statusMessage ?: current.statusMessage
        val context = appContext ?: return
        val stateStore = store ?: return
        val enabled = stateStore.isGlobalEnabled(defaultValue = false)
        val snapshot = NetworkChecker.getCurrentSnapshot(context)
        val networkFp = M2mSwitchResolver.formatNetworkFingerprint(snapshot.networkType, snapshot.ssid, snapshot.bssid)
        val networkSummary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
        val globalCoreState = M2mCoreManager.inspectCore(context)

        val baseProfileDefs = appMatchProfiles.ifEmpty { defaultAppMatchProfiles }
        val profileDefs = effectiveAppMatchProfileDefs()
        val savedGlobalProfile = stateStore.getSelectedAppMatchProfile()
        val selectedGlobalProfileName =
            when {
                savedGlobalProfile != null && profileDefs.containsKey(savedGlobalProfile) -> savedGlobalProfile
                profileDefs.isNotEmpty() -> profileDefs.keys.first()
                else -> null
            }
        val profileStates =
            profileDefs.entries.map { (name, cfg) ->
                val isEditable = name !in builtInLockedProfiles
                val isCustomOnly = !baseProfileDefs.containsKey(name)
                val effectiveProfileMode =
                    if (isEditable) stateStore.getAppMatchProfileMode(name, cfg.mode) else cfg.mode
                val effectiveProfilePackages =
                    if (isEditable) stateStore.getAppMatchProfilePackages(name, cfg.packages) else cfg.packages
                M2mAppMatchProfileState(
                    name = name,
                    mode = effectiveProfileMode,
                    packages = effectiveProfilePackages,
                    isOverridden = isEditable && !isCustomOnly && stateStore.hasAppMatchProfileOverride(name),
                    isSelected = name == selectedGlobalProfileName,
                    isEditable = isEditable,
                    isCustomOnly = isCustomOnly,
                )
            }
        val profileStateByName = profileStates.associateBy { it.name }

        val unsortedCandidates = configs.map { config ->
            val overrideBinding = stateStore.getCandidateAppMatchProfileOverride(config.name)
            val boundProfileName =
                when {
                    overrideBinding == null -> config.appMatchProfile?.takeIf { it.isNotBlank() }
                    overrideBinding.isBlank() -> null
                    else -> overrideBinding
                }
            val targetProfileName = boundProfileName ?: selectedGlobalProfileName
            val matchedProfile =
                targetProfileName?.let { name ->
                    profileStateByName[name]
                        ?: run {
                            LogManager.logWarn(
                                "VPN",
                                "Candidate ${config.name} references unknown appMatchProfile '$name', fallback to acceptAll",
                            )
                            null
                        }
                }
            val effectiveMode = matchedProfile?.mode ?: M2mAccessControlMode.acceptAll
            val effectivePackages = matchedProfile?.packages ?: emptyList()
            val networkAvailability = if (!config.enabled) {
                NetworkChecker.EnableResult(enabled = false, reason = "已在配置中禁用")
            } else {
                NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
            }
            val configCacheState = M2mConfigCacheManager.inspect(context, config)
            M2mCandidateState(
                config = config,
                effectiveAccessControlMode = effectiveMode,
                effectivePackages = effectivePackages,
                boundAppMatchProfileName = boundProfileName,
                effectiveAppMatchProfileName = matchedProfile?.name,
                coreState = globalCoreState,
                configCacheState = configCacheState,
                isAvailable = networkAvailability.enabled && configCacheState.isCached,
                availabilityReason = when {
                    !networkAvailability.enabled -> networkAvailability.reason
                    !configCacheState.isCached -> "配置未缓存，请先下载配置"
                    else -> null
                },
                networkMatched = networkAvailability.enabled,
                matchReason = if (networkAvailability.enabled) {
                    config.whenCondition?.takeIf { it.isNotBlank() }?.let { "命中 when: $it" } ?: "无限制条件（默认命中）"
                } else {
                    networkAvailability.reason ?: "未满足当前网络条件"
                },
                effectivePriority = config.priority,
            )
        }
        val sortedCandidates = M2mSwitchResolver.sortByPriority(unsortedCandidates)
        val decision = M2mSwitchResolver.resolve(
            sortedCandidates = sortedCandidates,
            switchMode = stateStore.getSwitchMode(),
            manualCandidateName = stateStore.getManualCandidateName(),
            manualNetworkFingerprint = stateStore.getManualNetworkFingerprint(),
            currentNetworkFingerprint = networkFp,
            runningCandidateName = runningCandidateName,
        )
        if (decision.resetManualToAuto) {
            stateStore.clearManualSelection()
            clearPendingSwitch()
            stateStore.appendSwitchRecord(
                M2mSwitchRecord(
                    timestampMs = System.currentTimeMillis(),
                    fromCandidate = runningCandidateName,
                    toCandidate = decision.activeCandidateName,
                    mode = M2mSwitchMode.auto,
                    reason = decision.reason,
                    networkSummary = networkSummary,
                ),
            )
            LogManager.logInfo("VPN", "Manual mode auto-reset to auto: ${decision.reason}")
        }
        lastPrefetchCandidateName = decision.prefetchCandidateName
        lastDecisionReason = decision.reason

        val activeName = decision.activeCandidateName
        val focusName = runningCandidateName ?: activeName
        val focusCandidate = focusName?.let { name -> sortedCandidates.firstOrNull { it.config.name == name } }
        val activeRuleMode = focusName?.let { stateStore.getRuleMode(it) }
        val activeLogLevel = focusName?.let { stateStore.getLogLevel(it) }
        if (activeName == null && enabled) {
            LogManager.logWarn(
                "VPN",
                "No available candidate to resolve (candidates=${sortedCandidates.size}, reason=${decision.reason})",
            )
        }
        val switchHistory = stateStore.getSwitchHistory()
        val lastRecord = switchHistory.firstOrNull()
        val normalizedRuntimeStatus = when {
            !enabled -> M2mRuntimeStatus.disabled
            effectiveRuntimeStatus == M2mRuntimeStatus.disabled -> M2mRuntimeStatus.idle
            else -> effectiveRuntimeStatus
        }
        val normalizedMessage = when {
            !enabled -> "m2m is disabled"
            effectiveStatusMessage.isBlank() && normalizedRuntimeStatus == M2mRuntimeStatus.idle -> "m2m 已启用，等待启动核心"
            else -> effectiveStatusMessage
        }
        val outOfSync =
            enabled && runningCandidateName != null && runningCandidateName != activeName
        val effectiveRestartReason =
            when {
                !enabled || runningCandidateName == null -> null
                pendingRestartReason != null -> pendingRestartReason
                outOfSync -> "当前运行候选与最新规则不一致，建议重启切换"
                else -> null
            }
        updateState(
            M2mUiState(
                hasVpnConfig = configs.isNotEmpty(),
                isEnabled = enabled,
                runtimeStatus = normalizedRuntimeStatus,
                statusMessage = normalizedMessage,
                activeCandidateName = activeName,
                runningCandidateName = runningCandidateName,
                activeRuleMode = activeRuleMode,
                activeLogLevel = activeLogLevel,
                activeAccessControlMode = focusCandidate?.effectiveAccessControlMode,
                activeAccessControlPackageCount = focusCandidate?.effectivePackages?.size ?: 0,
                activeAppMatchProfileName = focusCandidate?.effectiveAppMatchProfileName,
                activeAppMatchProfileBound = focusCandidate?.boundAppMatchProfileName != null,
                selectedAppMatchProfileName = selectedGlobalProfileName,
                appMatchProfiles = profileStates,
                isRuntimeOutOfSync = outOfSync,
                needsRestart = effectiveRestartReason != null,
                restartReason = effectiveRestartReason,
                switchMode = decision.effectiveMode,
                manualCandidateName = decision.effectiveManualCandidateName,
                pendingSwitchCandidateName = pendingSwitchCandidateName?.takeIf { it != runningCandidateName },
                lastSwitchReason = lastRecord?.reason ?: decision.reason,
                lastSwitchAtMs = lastRecord?.timestampMs,
                currentNetworkSummary = networkSummary,
                switchHistory = switchHistory,
                coreState = globalCoreState,
                m2mCoreUrl = m2mCoreUrl ?: "",
                downloadProxy = effectiveDownloadProxy() ?: "",
                candidates = sortedCandidates.map { it.copy(isSelected = it.config.name == activeName) },
            ),
        )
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

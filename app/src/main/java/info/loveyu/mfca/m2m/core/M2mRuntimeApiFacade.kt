package info.loveyu.mfca.m2m.core

import info.loveyu.mfca.m2m.config.M2mProviderClient
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.models.M2mDnsQueryResult
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderInfo
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.models.M2mTrafficStats
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * M2M 运行态流量采集与 Mihomo REST 控制面基类，由 [M2mManager] 继承以保持对外统一入口并控制单文件体积。
 */
abstract class M2mRuntimeApiFacade {
    private val trafficCollector = M2mTrafficStatsCollector()

    val trafficStats: StateFlow<M2mTrafficStats?> get() = trafficCollector.trafficStats

    @Volatile private var apiPort: Int = 0
    @Volatile private var apiSecret: String = ""
    @Volatile private var localProxyPort: Int = 0
    @Volatile private var activeVpnInternalPort: Int = 0
    @Volatile private var activeExternalProxyPorts: List<Int> = emptyList()

    protected abstract fun currentStateStore(): M2mStateStore?

    protected abstract fun onPreferenceUpdated(
        restartReason: String?,
        targetCandidateName: String? = null,
        clearPortConflict: Boolean = false,
    )

    protected abstract fun onRuntimeLogLevelApplied(level: M2mLogLevel)

    // ── 候选与全局运行偏好覆盖 ──

    private inline fun <T> updateSetting(
        prev: T,
        next: T,
        restartReason: String,
        targetCandidateName: String? = null,
        clearPortConflict: Boolean = false,
        applyValue: (M2mStateStore) -> Unit,
    ) {
        val stateStore = currentStateStore() ?: return
        applyValue(stateStore)
        if (prev != next) {
            onPreferenceUpdated(restartReason, targetCandidateName, clearPortConflict)
        }
    }

    fun setCandidateAppMatchProfileOverride(candidateName: String, profileName: String?) =
        updateSetting(
            prev = currentStateStore()?.getCandidateAppMatchProfileOverride(candidateName),
            next = profileName,
            restartReason = "分应用匹配绑定已修改，需重启生效",
            targetCandidateName = candidateName,
        ) { it.setCandidateAppMatchProfileOverride(candidateName, profileName) }

    fun getCandidateAppMatchProfileOverride(candidateName: String): String? =
        currentStateStore()?.getCandidateAppMatchProfileOverride(candidateName)

    fun getGlobalLocalPort(): Int? = currentStateStore()?.getGlobalLocalPort()

    fun setGlobalLocalPort(port: Int?) = setGlobalLocalPorts(port?.let { listOf(it) } ?: emptyList())

    /** 读取用户配置的对外固定代理端口列表（空列表代表使用默认端口 17890）。 */
    fun getGlobalLocalPorts(): List<Int> = currentStateStore()?.getGlobalLocalPorts() ?: emptyList()

    /** 保存对外固定代理端口列表（支持多端口，空列表恢复默认 17890）。 */
    fun setGlobalLocalPorts(ports: List<Int>) {
        val normalized = ports.filter { it in 1024..65535 }.distinct()
        updateSetting(
            prev = currentStateStore()?.getGlobalLocalPorts() ?: emptyList(),
            next = normalized,
            restartReason = "全局本地端口已修改，需重启生效",
            clearPortConflict = true,
        ) {
            it.setGlobalLocalPorts(normalized)
        }
    }

    /** 将端口列表中的故障端口替换为建议端口，同时保留用户的其他已配置对外端口。 */
    fun replaceGlobalLocalPort(failedPort: Int?, suggestedPort: Int) {
        val current = getGlobalLocalPorts().ifEmpty { listOf(17890) }
        val updated =
            if (failedPort != null && failedPort in current) {
                current.map { if (it == failedPort) suggestedPort else it }.distinct()
            } else {
                listOf(suggestedPort)
            }
        setGlobalLocalPorts(updated)
    }

    fun getOverridePort(candidateName: String): Int? = currentStateStore()?.getGlobalLocalPort()

    fun setOverridePort(candidateName: String, port: Int?) = setGlobalLocalPort(port)

    fun getOverrideRuleMode(candidateName: String): M2mRuleMode? = currentStateStore()?.getRuleMode(candidateName)

    fun setOverrideRuleMode(candidateName: String, mode: M2mRuleMode?) =
        updateSetting(currentStateStore()?.getRuleMode(candidateName), mode, "规则模式已修改，需重启生效", candidateName) {
            it.setRuleMode(candidateName, mode)
        }

    fun getOverrideLogLevel(candidateName: String): M2mLogLevel? = currentStateStore()?.getLogLevel(candidateName)

    fun setOverrideLogLevel(candidateName: String, level: M2mLogLevel?) =
        updateSetting(currentStateStore()?.getLogLevel(candidateName), level, "日志级别已修改，需重启生效", candidateName) {
            it.setLogLevel(candidateName, level)
        }

    fun getUdpRelay(candidateName: String): Boolean = currentStateStore()?.getUdpRelay(candidateName) ?: false

    fun setUdpRelay(candidateName: String, enabled: Boolean?) =
        updateSetting(currentStateStore()?.getUdpRelay(candidateName), enabled, "UDP 转发设置已修改，需重启生效", candidateName) {
            it.setUdpRelay(candidateName, enabled)
        }

    fun getIpv6(candidateName: String): Boolean = currentStateStore()?.getIpv6(candidateName) ?: false

    fun setIpv6(candidateName: String, enabled: Boolean?) =
        updateSetting(currentStateStore()?.getIpv6(candidateName), enabled, "IPv6 设置已修改，需重启生效", candidateName) {
            it.setIpv6(candidateName, enabled)
        }

    fun getDnsHijack(candidateName: String): Boolean = currentStateStore()?.getDnsHijack(candidateName) ?: true

    fun setDnsHijack(candidateName: String, enabled: Boolean?) =
        updateSetting(currentStateStore()?.getDnsHijack(candidateName), enabled, "DNS 劫持设置已修改，需重启生效", candidateName) {
            it.setDnsHijack(candidateName, enabled)
        }

    fun getDownloadProxyOverride(): String? = currentStateStore()?.getDownloadProxy()

    fun setDownloadProxyOverride(proxy: String?) {
        currentStateStore()?.setDownloadProxy(proxy)
        onPreferenceUpdated(restartReason = null)
    }

    fun getGlobalExcludePackages(): List<String> = currentStateStore()?.getGlobalExcludePackages() ?: emptyList()

    fun setGlobalExcludePackages(packages: List<String>) =
        updateSetting(
            prev = (currentStateStore()?.getGlobalExcludePackages() ?: emptyList()).toSet(),
            next = packages.toSet(),
            restartReason = "全局排除应用已修改，需重启生效",
        ) { it.setGlobalExcludePackages(packages) }

    fun onTunEstablished(ifaceName: String?) {
        trafficCollector.onTunEstablished(ifaceName)
    }

    fun onApiReady(
        port: Int,
        secret: String,
        scope: CoroutineScope,
        proxyPort: Int = 0,
        externalProxyPorts: List<Int> = emptyList(),
        vpnInternalPort: Int = 0,
    ) {
        apiPort = port
        apiSecret = secret
        activeExternalProxyPorts = externalProxyPorts
        activeVpnInternalPort = vpnInternalPort
        // 优先暴露第一个实际就绪的对外固定端口，未配置/均失败时兜底返回内部随机口供应用内工具使用
        localProxyPort = externalProxyPorts.firstOrNull() ?: proxyPort
        trafficCollector.apiPort = port
        trafficCollector.apiSecret = secret
        trafficCollector.onApiReady(port, secret, scope)
    }

    /** 当前运行态可用本地代理端口（优先对外固定口，未运行时返回 0）。 */
    fun getLocalProxyPort(): Int = localProxyPort

    /** 当前运行态实际已监听成功的对外固定代理端口列表。 */
    fun getActiveExternalProxyPorts(): List<Int> = activeExternalProxyPorts

    /** 当前运行态 VPN TUN bridge 内部随机端口（未运行或纯代理模式返回 0）。 */
    fun getActiveVpnInternalPort(): Int = activeVpnInternalPort

    /** 供子类在 clear() 重置状态时一并清零运行态端口快照。 */
    protected fun clearRuntimePorts() {
        localProxyPort = 0
        activeVpnInternalPort = 0
        activeExternalProxyPorts = emptyList()
    }

    fun onTunDestroyed() {
        trafficCollector.onTunDestroyed()
        apiPort = 0
        apiSecret = ""
        clearRuntimePorts()
    }

    fun stopTrafficPolling() {
        trafficCollector.stopTrafficPolling()
    }

    fun refreshTrafficStats() {
        trafficCollector.refreshTrafficStats()
    }

    /** 按需获取最新流量快照（无前台 UI 订阅时也会触发一次轻量采样）。 */
    fun getFreshTrafficStats(): M2mTrafficStats? = trafficCollector.getFreshTrafficStats()

    fun logTrafficStats() {
        trafficCollector.logTrafficStats()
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

    /** 热更新运行中 mihomo 的 log-level，并通知子类同步刷新当前活跃候选偏好。 */
    fun applyRuntimeLogLevel(level: M2mLogLevel): Result<Unit> =
        M2mRuntimeApiClient.patchLogLevel(apiPort, apiSecret, level).onSuccess {
            onRuntimeLogLevelApplied(level)
        }
}

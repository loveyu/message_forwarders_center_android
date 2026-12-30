package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.config.M2mProfileManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import java.util.concurrent.ConcurrentHashMap

/**
 * 负责 m2m 候选的产物准备（配置与核心就绪、运行时 YAML 渲染）、单配置/核心下载及定时自动刷新。
 */
internal object M2mPreparationOps {
    private const val LOCAL_PROXY_PORT = 17890
    private const val AUTO_REFRESH_FAILURE_BACKOFF_MS = 5 * 60_000L
    private val autoRefreshRetryAfterMs = ConcurrentHashMap<String, Long>()

    fun clearAutoRefreshBackoff(candidateName: String? = null) {
        if (candidateName == null) {
            autoRefreshRetryAfterMs.clear()
        } else {
            autoRefreshRetryAfterMs.remove(candidateName)
        }
    }

    fun downloadConfig(
        context: Context,
        configs: List<M2mInputConfig>,
        candidateName: String,
        onChanged: () -> Unit,
        onRebuild: () -> Unit,
    ): Result<M2mConfigCacheState> {
        val config =
            configs.firstOrNull { it.name == candidateName }
                ?: return Result.failure(IllegalArgumentException("Unknown m2m candidate: $candidateName"))
        LogManager.logInfo("VPN", "Downloading config for $candidateName: ${SensitiveRedactor.redactUrl(config.configUrl)}")
        val result = M2mConfigCacheManager.downloadConfig(context, config)
        result
            .onSuccess { changed ->
                autoRefreshRetryAfterMs.remove(candidateName)
                LogManager.logInfo("VPN", "Config download succeeded for $candidateName (changed=$changed)")
                if (changed) onChanged()
            }
            .onFailure { LogManager.logError("VPN", "Config download failed for $candidateName: ${it.message}") }
        return result.map {
            onRebuild()
            M2mConfigCacheManager.inspect(context, config)
        }
    }

    fun deleteCorePlugin(context: Context, onRebuild: () -> Unit): Result<Unit> =
        runCatching {
            LogManager.logInfo("VPN", "Deleting m2m core plugin")
            M2mCoreManager.deleteCore(context)
            onRebuild()
        }.onFailure { LogManager.logError("VPN", "Failed to delete m2m core plugin: ${it.message}") }

    fun downloadCorePlugin(
        context: Context,
        m2mCoreUrl: String?,
        downloadProxy: String?,
        onRebuild: () -> Unit,
    ): Result<Unit> =
        runCatching {
            val url = m2mCoreUrl ?: throw IllegalStateException("未配置 plugin.m2mCore 下载地址")
            LogManager.logInfo("VPN", "Downloading m2m core plugin from ${SensitiveRedactor.redactUrl(url)}")
            M2mCoreManager.downloadCore(context, url, downloadProxy).getOrThrow()
            onRebuild()
        }.onFailure { LogManager.logError("VPN", "Failed to download m2m core plugin: ${it.message}") }

    fun deleteConfigCache(
        context: Context,
        configs: List<M2mInputConfig>,
        candidateName: String,
        onRebuild: () -> Unit,
    ): Result<M2mConfigCacheState> {
        val config =
            configs.firstOrNull { it.name == candidateName }
                ?: return Result.failure(IllegalArgumentException("Unknown m2m candidate: $candidateName"))
        return M2mConfigCacheManager.deleteCache(context, candidateName).map {
            onRebuild()
            M2mConfigCacheManager.inspect(context, config)
        }
    }

    /**
     * 检查到期候选的自动刷新与高优未缓存候选的后台预下载。
     * @return 运行中候选的配置内容是否发生变化（调用方需触发重启）。
     */
    fun runPeriodicRefresh(
        context: Context,
        configs: List<M2mInputConfig>,
        runningCandidateName: () -> String?,
        lastPrefetchCandidateName: String?,
        prefetchRetryAfterMs: ConcurrentHashMap<String, Long>,
        prefetchBackoffMs: Long,
        onRebuild: () -> Unit,
    ): Boolean {
        val now = System.currentTimeMillis()
        var runningConfigChanged = false
        configs.forEach { config ->
            if (config.refreshIntervalMs <= 0) return@forEach
            if (now < (autoRefreshRetryAfterMs[config.name] ?: 0L)) return@forEach
            val cacheState = M2mConfigCacheManager.inspect(context, config)
            val nextRefreshMs = cacheState.nextRefreshMs ?: return@forEach
            if (now < nextRefreshMs) return@forEach
            LogManager.logInfo("VPN", "Auto-refreshing config for ${config.name}")
            M2mConfigCacheManager.downloadConfig(context, config)
                .onSuccess { changed ->
                    autoRefreshRetryAfterMs.remove(config.name)
                    onRebuild()
                    if (changed && runningCandidateName() == config.name) {
                        LogManager.logInfo("VPN", "Config changed for running candidate ${config.name}, signalling restart")
                        runningConfigChanged = true
                    }
                }
                .onFailure { error ->
                    autoRefreshRetryAfterMs[config.name] = System.currentTimeMillis() + AUTO_REFRESH_FAILURE_BACKOFF_MS
                    LogManager.logWarn(
                        "VPN",
                        "Auto-refresh failed for ${config.name} (backoff ${AUTO_REFRESH_FAILURE_BACKOFF_MS / 1000}s): ${error.message}",
                    )
                }
        }
        // 高优命中但未缓存的候选在后台单飞通道中自动预下载（失败后按退避窗口冷却）
        val prefetchName = lastPrefetchCandidateName
        if (prefetchName != null && now >= (prefetchRetryAfterMs[prefetchName] ?: 0L)) {
            val prefetchConfig = configs.firstOrNull { it.name == prefetchName }
            if (prefetchConfig != null && !M2mConfigCacheManager.inspect(context, prefetchConfig).isCached) {
                LogManager.logInfo("VPN", "Prefetching matched uncached candidate: $prefetchName")
                M2mConfigCacheManager.downloadConfig(context, prefetchConfig)
                    .onSuccess {
                        prefetchRetryAfterMs.remove(prefetchName)
                        onRebuild()
                        LogManager.logInfo("VPN", "Prefetch succeeded for $prefetchName")
                    }
                    .onFailure { error ->
                        prefetchRetryAfterMs[prefetchName] = System.currentTimeMillis() + prefetchBackoffMs
                        LogManager.logWarn(
                            "VPN",
                            "Prefetch failed for $prefetchName (backoff ${prefetchBackoffMs / 1000}s): ${error.message}",
                        )
                    }
            }
        }
        return runningConfigChanged
    }

    fun prepareSelectedCandidate(
        context: Context,
        selected: M2mCandidateState?,
        store: M2mStateStore?,
        m2mCoreUrl: String?,
        downloadProxy: String?,
        effectiveDns: M2mEffectiveDnsConfig = M2mEffectiveDnsConfig.EMPTY,
        onStatusChange: (M2mRuntimeStatus, String) -> Unit,
    ): Result<PreparedM2mArtifacts> {
        val candidate =
            selected ?: return Result.failure(IllegalStateException("No available m2m candidate selected"))
        val name = candidate.config.name
        LogManager.logInfo("VPN", "Preparing VPN candidate $name")
        onStatusChange(M2mRuntimeStatus.preparing, "Preparing $name")

        val cachedSource =
            M2mConfigCacheManager.getCachedSourceFile(context, name)
                ?: run {
                    onStatusChange(M2mRuntimeStatus.preparing, "Downloading config for $name")
                    LogManager.logInfo("VPN", "Config not cached, auto-downloading for $name")
                    val dlResult = M2mConfigCacheManager.downloadConfig(context, candidate.config)
                    dlResult.onFailure { e ->
                        LogManager.logError("VPN", "Config download failed for $name: ${e.message}")
                    }
                    dlResult.getOrNull()?.let { M2mConfigCacheManager.getCachedSourceFile(context, name) }
                }
        if (cachedSource == null) {
            LogManager.logError("VPN", "Failed to download config for $name")
            onStatusChange(M2mRuntimeStatus.error, "Failed to download config for $name")
            return Result.failure(IllegalStateException("Failed to download config for $name"))
        }

        return M2mCoreManager.ensureCore(context, m2mCoreUrl, downloadProxy).map { coreFile ->
            LogManager.logInfo("VPN", "Prepared m2m core for $name: ${coreFile.absolutePath}")
            val externalPorts = store?.getGlobalLocalPorts()?.ifEmpty { listOf(LOCAL_PROXY_PORT) } ?: listOf(LOCAL_PROXY_PORT)
            val isProxyOnly = candidate.effectiveAccessControlMode == M2mAccessControlMode.proxyOnly
            // TUN 模式为 bridge 分配独立随机安全口，避免对外固定代理端口冲突拖垮整个 VPN
            val vpnInternalPort =
                if (isProxyOnly) {
                    0
                } else {
                    M2mPortDiagnostics.allocateInternalVpnPort(excludePorts = externalPorts.toSet())
                }
            val effectiveRuleMode = store?.getRuleMode(name)
            val effectiveLogLevel = store?.getLogLevel(name)
            val effectiveUdpRelay = store?.getUdpRelay(name) ?: false
            val effectiveIpv6 = store?.getIpv6(name) ?: false
            val effectiveDnsHijack = store?.getDnsHijack(name) ?: true
            val apiPort =
                M2mPortDiagnostics.allocateInternalVpnPort(
                    excludePorts = (externalPorts + vpnInternalPort).filter { it > 0 }.toSet(),
                )
            val apiSecret = store?.getOrCreateApiSecret() ?: ""
            val dnsListenPort =
                M2mPortDiagnostics.allocateDnsListenPort(
                    excludePorts = (externalPorts + vpnInternalPort + apiPort).filter { it > 0 }.toSet(),
                )
            LogManager.logDebug(
                "VPN",
                "Effective settings for $name: vpnInternalPort=$vpnInternalPort, externalPorts=$externalPorts, apiPort=$apiPort, dnsListenPort=$dnsListenPort, ruleMode=$effectiveRuleMode, logLevel=$effectiveLogLevel, udpRelay=$effectiveUdpRelay, dnsHijack=$effectiveDnsHijack, dnsHosts=${effectiveDns.hosts.size}, dnsPolicy=${effectiveDns.nameserverPolicy.size}, dnsDirect=${effectiveDns.directRules.size}",
            )
            val profileFile =
                M2mProfileManager.buildRuntimeProfile(
                    context = context,
                    candidateName = name,
                    sourceContent = cachedSource.readText(),
                    localProxyPort = vpnInternalPort,
                    apiPort = apiPort,
                    apiSecret = apiSecret,
                    ruleMode = effectiveRuleMode,
                    logLevel = effectiveLogLevel,
                    externalProxyPorts = externalPorts,
                    dnsListenPort = dnsListenPort,
                    effectiveDns = effectiveDns,
                ).getOrThrow()
            LogManager.logInfo("VPN", "Prepared VPN profile for $name: ${profileFile.absolutePath}")
            PreparedM2mArtifacts(
                candidate = candidate.config,
                coreFilePath = coreFile.absolutePath,
                profileFilePath = profileFile.absolutePath,
                localProxyPort = vpnInternalPort,
                externalProxyPorts = externalPorts,
                apiPort = apiPort,
                apiSecret = apiSecret,
                udpRelay = effectiveUdpRelay,
                dnsHijack = effectiveDnsHijack,
                logLevel = effectiveLogLevel,
                ipv6 = effectiveIpv6,
                effectiveDnsFingerprint = effectiveDns.fingerprint,
            )
        }.onSuccess {
            onStatusChange(M2mRuntimeStatus.prepared, "Prepared ${it.candidate.name}")
        }.onFailure { error ->
            LogManager.logError("VPN", "Failed to prepare VPN artifacts: ${error.message}")
            onStatusChange(M2mRuntimeStatus.error, error.message ?: "Failed to prepare m2m")
        }
    }
}

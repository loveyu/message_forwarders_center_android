package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mAppMatchProfileState
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 负责构建 [M2mUiState] 完整快照：汇总分应用方案、候选网络/缓存状态及自动切换决策结果。
 */
internal object M2mStateBuilder {
    data class BuildResult(
        val uiState: M2mUiState,
        val prefetchCandidateName: String?,
        val decisionReason: String,
        val resetManualToAuto: Boolean,
    )

    fun build(
        context: Context,
        stateStore: M2mStateStore,
        configs: List<M2mInputConfig>,
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        dnsRules: List<M2mDnsRuleConfig> = emptyList(),
        m2mCoreUrl: String?,
        downloadProxy: String?,
        current: M2mUiState,
        runtimeStatus: M2mRuntimeStatus?,
        statusMessage: String?,
        runningCandidateName: String?,
        runningDnsFingerprint: String? = null,
        pendingSwitchCandidateName: String?,
        pendingRestartReason: String?,
        activeVpnInternalPort: Int = 0,
        activeProxyPorts: List<Int> = emptyList(),
        failedProxyPort: Int? = null,
        portConflictReason: String? = null,
        suggestedLocalPort: Int? = null,
        cooldownProvider: (String) -> Set<String> = { emptySet() },
    ): BuildResult {
        val effectiveRuntimeStatus = runtimeStatus ?: current.runtimeStatus
        val effectiveStatusMessage = statusMessage ?: current.statusMessage
        val enabled = stateStore.isGlobalEnabled(defaultValue = false)
        val snapshot = NetworkChecker.getCurrentSnapshot(context)
        val networkFp = M2mSwitchResolver.formatNetworkFingerprint(snapshot.networkType, snapshot.ssid, snapshot.bssid)
        val networkSummary = M2mSwitchResolver.formatNetworkSummary(snapshot.networkType, snapshot.ssid, snapshot.ipAddress)
        val globalCoreState = M2mCoreManager.inspectCore(context)

        val baseProfileDefs = M2mAppMatchProfileOps.baseProfileDefs(appMatchProfiles)
        val profileDefs = M2mAppMatchProfileOps.effectiveProfileDefs(appMatchProfiles, stateStore)
        val savedGlobalProfile = stateStore.getSelectedAppMatchProfile()
        val selectedGlobalProfileName =
            when {
                savedGlobalProfile != null && profileDefs.containsKey(savedGlobalProfile) -> savedGlobalProfile
                profileDefs.isNotEmpty() -> profileDefs.keys.first()
                else -> null
            }
        val profileStates =
            profileDefs.entries.map { (name, cfg) ->
                val isEditable = name !in M2mAppMatchProfileOps.builtInLockedProfiles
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

        val unsortedCandidates =
            configs.map { config ->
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
                val networkAvailability =
                    if (!config.enabled) {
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
                    availabilityReason =
                        when {
                            !networkAvailability.enabled -> networkAvailability.reason
                            !configCacheState.isCached -> "配置未缓存，请先下载配置"
                            else -> null
                        },
                    networkMatched = networkAvailability.enabled,
                    matchReason =
                        if (networkAvailability.enabled) {
                            config.whenCondition?.takeIf { it.isNotBlank() }?.let { "命中 when: $it" }
                                ?: "无限制条件（默认命中）"
                        } else {
                            networkAvailability.reason ?: "未满足当前网络条件"
                        },
                    effectivePriority = config.priority,
                )
            }
        val sortedCandidates = M2mSwitchResolver.sortByPriority(unsortedCandidates)
        val cooldownCandidates = cooldownProvider(networkFp)
        val decision =
            M2mSwitchResolver.resolve(
                sortedCandidates = sortedCandidates,
                switchMode = stateStore.getSwitchMode(),
                manualCandidateName = stateStore.getManualCandidateName(),
                manualNetworkFingerprint = stateStore.getManualNetworkFingerprint(),
                currentNetworkFingerprint = networkFp,
                runningCandidateName = runningCandidateName,
                cooldownCandidates = cooldownCandidates,
            )
        if (decision.resetManualToAuto) {
            stateStore.clearManualSelection()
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

        val activeName = decision.activeCandidateName
        val effectiveDns =
            if (configs.isEmpty()) {
                M2mEffectiveDnsConfig.EMPTY
            } else {
                M2mDnsResolver.resolve(context, dnsRules)
            }
        val focusName = runningCandidateName ?: activeName
        val focusCandidate = focusName?.let { name -> sortedCandidates.firstOrNull { it.config.name == name } }
        val activeRuleMode = focusName?.let { stateStore.getRuleMode(it) }
        val configuredRuleMode = focusCandidate?.configCacheState?.configuredRuleMode
        val activeLogLevel = focusName?.let { stateStore.getLogLevel(it) }
        if (activeName == null && enabled) {
            LogManager.logDebug(
                "VPN",
                "No available candidate to resolve (candidates=${sortedCandidates.size}, reason=${decision.reason})",
            )
        }
        val switchHistory = stateStore.getSwitchHistory()
        val lastRecord = switchHistory.firstOrNull()
        val normalizedRuntimeStatus =
            when {
                !enabled -> M2mRuntimeStatus.disabled
                effectiveRuntimeStatus == M2mRuntimeStatus.disabled -> M2mRuntimeStatus.idle
                else -> effectiveRuntimeStatus
            }
        val normalizedMessage =
            when {
                !enabled -> "m2m is disabled"
                effectiveStatusMessage.isBlank() && normalizedRuntimeStatus == M2mRuntimeStatus.idle ->
                    "m2m 已启用，等待启动核心"
                else -> effectiveStatusMessage
            }
        val candidateOutOfSync = enabled && runningCandidateName != null && runningCandidateName != activeName
        val dnsOutOfSync =
            enabled &&
                runningCandidateName != null &&
                runningCandidateName == activeName &&
                snapshot.networkType != null &&
                runningDnsFingerprint != null &&
                runningDnsFingerprint != effectiveDns.fingerprint
        val outOfSync = candidateOutOfSync || dnsOutOfSync
        val effectiveRestartReason =
            when {
                !enabled || runningCandidateName == null -> null
                pendingRestartReason != null -> pendingRestartReason
                candidateOutOfSync -> "当前运行候选与最新规则不一致，建议重启切换"
                dnsOutOfSync -> "当前网络 DNS 规则已变更，需重启生效"
                else -> null
            }

        val nextState =
            M2mUiState(
                hasVpnConfig = configs.isNotEmpty(),
                isEnabled = enabled,
                runtimeStatus = normalizedRuntimeStatus,
                statusMessage = normalizedMessage,
                activeCandidateName = activeName,
                runningCandidateName = runningCandidateName,
                activeRuleMode = activeRuleMode,
                configuredRuleMode = configuredRuleMode,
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
                canRollbackActiveConfig = focusCandidate?.configCacheState?.canRollback == true,
                cooldownCandidates = cooldownCandidates,
                activeVpnInternalPort = activeVpnInternalPort,
                activeProxyPorts = activeProxyPorts,
                configuredProxyPorts = stateStore.getGlobalLocalPorts().ifEmpty { listOf(17890) },
                failedProxyPort = failedProxyPort,
                portConflictReason = portConflictReason,
                suggestedLocalPort = suggestedLocalPort,
                switchMode = decision.effectiveMode,
                manualCandidateName = decision.effectiveManualCandidateName,
                pendingSwitchCandidateName =
                    pendingSwitchCandidateName?.takeIf { it.isNotEmpty() && it != runningCandidateName },
                lastSwitchReason = lastRecord?.reason ?: decision.reason,
                lastSwitchAtMs = lastRecord?.timestampMs,
                hasActiveNetwork = snapshot.networkType != null,
                currentNetworkSummary = networkSummary,
                switchHistory = switchHistory,
                coreState = globalCoreState,
                m2mCoreUrl = m2mCoreUrl ?: "",
                downloadProxy = downloadProxy ?: "",
                effectiveDns = effectiveDns,
                runningDnsFingerprint = runningDnsFingerprint,
                isDnsOutOfSync = dnsOutOfSync,
                candidates = sortedCandidates.map { it.copy(isSelected = it.config.name == activeName) },
            )
        return BuildResult(
            uiState = nextState,
            prefetchCandidateName = decision.prefetchCandidateName,
            decisionReason = decision.reason,
            resetManualToAuto = decision.resetManualToAuto,
        )
    }
}

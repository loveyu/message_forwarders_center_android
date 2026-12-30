package info.loveyu.mfca.m2m.models

import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig

enum class M2mRuleMode {
    rule,
    global,
    direct,
}

enum class M2mLogLevel {
    debug,
    info,
    warning,
    error,
    silent,
}

enum class M2mRuntimeStatus {
    disabled,
    idle,
    preparing,
    prepared,
    starting,
    running,
    stopping,
    error,
}

enum class M2mSwitchMode {
    /** 严格按 priority + when/deny 自动选择 */
    auto,
    /** 仅当前网络有效，下次切网或条件不再命中时自动恢复 auto */
    manual,
}

data class M2mSwitchRecord(
    val timestampMs: Long,
    val fromCandidate: String?,
    val toCandidate: String?,
    val mode: M2mSwitchMode,
    val reason: String,
    val networkSummary: String,
)

data class M2mCoreState(
    val isReady: Boolean = false,
    val path: String? = null,
    val pluginVersion: String? = null,
    val hasBackup: Boolean = false,
)

data class M2mConfigCacheState(
    val isCached: Boolean = false,
    val lastUpdatedMs: Long? = null,
    val nextRefreshMs: Long? = null,
    val filePath: String? = null,
    val hasLastGoodBackup: Boolean = false,
    val canRollback: Boolean = false,
    val configuredRuleMode: M2mRuleMode? = null,
)

data class M2mAppMatchProfileState(
    val name: String,
    val mode: M2mAccessControlMode,
    val packages: List<String>,
    val isOverridden: Boolean = false,
    val isSelected: Boolean = false,
    val isEditable: Boolean = true,
    val isCustomOnly: Boolean = false,
)

/** 单条 m2mDns 规则在当前网络下的命中评估结果。 */
data class M2mDnsRuleStatus(
    val name: String,
    val enabled: Boolean,
    val whenCondition: String? = null,
    val deny: String? = null,
    val direct: Boolean = false,
    val matched: Boolean = false,
    val reason: String? = null,
    val hostsCount: Int = 0,
    val nameserverPolicyCount: Int = 0,
)

/** 当前网络下合并计算出的生效 m2m DNS 覆盖配置。 */
data class M2mEffectiveDnsConfig(
    val hosts: Map<String, List<String>> = emptyMap(),
    val nameserverPolicy: Map<String, List<String>> = emptyMap(),
    val directRules: List<String> = emptyList(),
    val ruleStatuses: List<M2mDnsRuleStatus> = emptyList(),
    val fingerprint: String = "",
) {
    val isEmpty: Boolean
        get() = hosts.isEmpty() && nameserverPolicy.isEmpty() && directRules.isEmpty()

    companion object {
        val EMPTY = M2mEffectiveDnsConfig()
    }
}

data class M2mCandidateState(
    val config: M2mInputConfig,
    val effectiveAccessControlMode: M2mAccessControlMode,
    val effectivePackages: List<String>,
    val boundAppMatchProfileName: String? = null,
    val effectiveAppMatchProfileName: String? = null,
    val coreState: M2mCoreState,
    val configCacheState: M2mConfigCacheState,
    val isAvailable: Boolean,
    val availabilityReason: String? = null,
    val isSelected: Boolean = false,
    val networkMatched: Boolean = false,
    val matchReason: String? = null,
    val effectivePriority: Int = config.priority,
)

data class PreparedM2mArtifacts(
    val candidate: M2mInputConfig,
    val coreFilePath: String,
    val profileFilePath: String,
    /** VPN TUN bridge 内部专用随机端口（纯代理模式为 0）。 */
    val localProxyPort: Int,
    /** 对外暴露的固定代理端口列表（127.0.0.1 mixed，彼此故障隔离）。 */
    val externalProxyPorts: List<Int> = emptyList(),
    val apiPort: Int,
    val apiSecret: String,
    val udpRelay: Boolean = false,
    val dnsHijack: Boolean = true,
    val logLevel: M2mLogLevel? = null,
    val ipv6: Boolean = false,
    val effectiveDnsFingerprint: String = "",
)

data class M2mTrafficStats(
    val totalRxBytes: Long = 0,
    val totalTxBytes: Long = 0,
    val rxSpeed: Long = 0,
    val txSpeed: Long = 0,
)

enum class M2mProviderType { Proxy, Rule }

enum class M2mVehicleType { HTTP, File, Compatible }

data class M2mProviderInfo(
    val name: String,
    val type: M2mProviderType,
    val vehicleType: M2mVehicleType,
    val updatedAt: String = "",
    val proxyCount: Int = 0,
    val ruleCount: Int = 0,
    val subscriptionUrl: String = "",
) {
    fun hasValidUpdatedAt(): Boolean {
        if (updatedAt.isBlank() || updatedAt == "0") return false
        if (updatedAt.startsWith("0001")) return false
        return true
    }
}

data class M2mUiState(
    val hasVpnConfig: Boolean = false,
    val isEnabled: Boolean = false,
    val runtimeStatus: M2mRuntimeStatus = M2mRuntimeStatus.disabled,
    val statusMessage: String = "",
    val activeCandidateName: String? = null,
    val runningCandidateName: String? = null,
    val activeRuleMode: M2mRuleMode? = null,
    val configuredRuleMode: M2mRuleMode? = null,
    val activeLogLevel: M2mLogLevel? = null,
    val activeAccessControlMode: M2mAccessControlMode? = null,
    val activeAccessControlPackageCount: Int = 0,
    val activeAppMatchProfileName: String? = null,
    val activeAppMatchProfileBound: Boolean = false,
    val selectedAppMatchProfileName: String? = null,
    val appMatchProfiles: List<M2mAppMatchProfileState> = emptyList(),
    val isRuntimeOutOfSync: Boolean = false,
    val needsRestart: Boolean = false,
    val restartReason: String? = null,
    val canRollbackActiveConfig: Boolean = false,
    val cooldownCandidates: Set<String> = emptySet(),
    val activeVpnInternalPort: Int = 0,
    val activeProxyPorts: List<Int> = emptyList(),
    val configuredProxyPorts: List<Int> = listOf(17890),
    val failedProxyPort: Int? = null,
    val portConflictReason: String? = null,
    val suggestedLocalPort: Int? = null,
    val switchMode: M2mSwitchMode = M2mSwitchMode.auto,
    val manualCandidateName: String? = null,
    val pendingSwitchCandidateName: String? = null,
    val lastSwitchReason: String? = null,
    val lastSwitchAtMs: Long? = null,
    val hasActiveNetwork: Boolean = true,
    val currentNetworkSummary: String = "",
    val switchHistory: List<M2mSwitchRecord> = emptyList(),
    val coreState: M2mCoreState = M2mCoreState(),
    val m2mCoreUrl: String = "",
    val downloadProxy: String = "",
    val effectiveDns: M2mEffectiveDnsConfig = M2mEffectiveDnsConfig.EMPTY,
    val runningDnsFingerprint: String? = null,
    val isDnsOutOfSync: Boolean = false,
    val candidates: List<M2mCandidateState> = emptyList(),
) {
    val isBusy: Boolean
        get() = runtimeStatus in setOf(M2mRuntimeStatus.preparing, M2mRuntimeStatus.starting, M2mRuntimeStatus.stopping)
}

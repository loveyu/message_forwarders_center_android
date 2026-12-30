package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import java.util.concurrent.ConcurrentHashMap

/**
 * M2M 分应用匹配方案管理、配置/核心下载、批量校验及回滚控制面基类，
 * 继承自 [M2mRuntimeApiFacade] 并由 [M2mManager] 继承，以保持对外统一入口并控制单文件体积。
 */
abstract class M2mManagerConfigFacade : M2mRuntimeApiFacade() {
    internal abstract val stateLock: Any
    internal abstract val switchCoordinator: M2mSwitchCoordinator
    internal abstract val prefetchRetryAfterMs: ConcurrentHashMap<String, Long>

    internal abstract fun currentUiState(): M2mUiState
    internal abstract fun currentConfigs(): List<M2mInputConfig>
    internal abstract fun currentAppMatchProfiles(): Map<String, AppMatchProfileConfig>
    internal abstract fun currentDnsRules(): List<M2mDnsRuleConfig>
    internal abstract fun currentM2mCoreUrl(): String?
    internal abstract fun currentEffectiveDownloadProxy(): String?
    internal abstract fun currentLastPrefetchCandidateName(): String?

    internal abstract fun markNeedsRestartIfRunning(reason: String, targetCandidateName: String? = null)
    internal abstract fun requestStateRebuild()
    internal abstract fun notifyRuntimeStatus(status: M2mRuntimeStatus, message: String)

    // ── 回滚操作 ──

    /** 回滚指定候选到最近一次成功运行的配置快照。 */
    fun rollbackCandidateConfig(context: Context, candidateName: String): Result<Boolean> =
        M2mConfigCacheManager.rollbackToLastGood(context, candidateName).onSuccess { restored ->
            if (restored) {
                switchCoordinator.clearCandidateCooldown(candidateName)
                markNeedsRestartIfRunning("配置已回滚至上次可用版本，需重启生效", targetCandidateName = candidateName)
                requestStateRebuild()
            }
        }

    /** 回滚 m2m 核心插件到升级前的 `.so.bak` 备份版本。 */
    fun rollbackCorePlugin(context: Context): Result<Unit> =
        M2mCoreManager.rollbackCore(context).map { Unit }.onSuccess {
            switchCoordinator.clearAllCooldowns()
            markNeedsRestartIfRunning("m2m 核心已回滚至上一版本，需重启生效")
            requestStateRebuild()
        }

    // ── 分应用匹配方案与偏好覆盖 ──

    fun createAppMatchProfile(
        profileName: String,
        mode: M2mAccessControlMode = M2mAccessControlMode.include,
        packages: List<String> = emptyList(),
    ): Result<Unit> =
        synchronized(stateLock) {
            M2mAppMatchProfileOps.create(
                profileName,
                mode,
                packages,
                currentAppMatchProfiles(),
                currentStateStore(),
                currentUiState(),
            ) {
                markNeedsRestartIfRunning(it)
            }.onSuccess { requestStateRebuild() }
        }

    fun deleteCustomAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            if (
                M2mAppMatchProfileOps.deleteCustom(
                    profileName,
                    currentAppMatchProfiles(),
                    currentStateStore(),
                    currentUiState(),
                ) { markNeedsRestartIfRunning(it) }
            ) {
                requestStateRebuild()
            }
        }

    fun selectGlobalAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            if (
                M2mAppMatchProfileOps.selectGlobal(
                    profileName,
                    currentAppMatchProfiles(),
                    currentStateStore(),
                    currentUiState(),
                ) { markNeedsRestartIfRunning(it) }
            ) {
                requestStateRebuild()
            }
        }

    fun updateAppMatchProfile(profileName: String, mode: M2mAccessControlMode, packages: List<String>) =
        synchronized(stateLock) {
            if (
                M2mAppMatchProfileOps.update(
                    profileName,
                    mode,
                    packages,
                    currentAppMatchProfiles(),
                    currentStateStore(),
                    currentUiState(),
                ) { markNeedsRestartIfRunning(it) }
            ) {
                requestStateRebuild()
            }
        }

    fun resetAppMatchProfile(profileName: String) =
        synchronized(stateLock) {
            M2mAppMatchProfileOps.reset(profileName, currentStateStore(), currentUiState()) {
                markNeedsRestartIfRunning(it)
            }
            requestStateRebuild()
        }

    fun getSelectedCandidate(): M2mCandidateState? =
        currentUiState().candidates.firstOrNull { it.isSelected && it.isAvailable }

    // ── 配置下载、核心插件与产物准备 ──

    fun downloadConfig(context: Context, candidateName: String): Result<M2mConfigCacheState> =
        M2mPreparationOps.downloadConfig(
            context = context,
            configs = currentConfigs(),
            candidateName = candidateName,
            onChanged = {
                switchCoordinator.clearCandidateCooldown(candidateName)
                markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = candidateName)
            },
            onRebuild = { requestStateRebuild() },
        )

    fun deleteCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.deleteCorePlugin(context) { requestStateRebuild() }

    fun downloadCorePlugin(context: Context): Result<Unit> =
        M2mPreparationOps.downloadCorePlugin(context, currentM2mCoreUrl(), currentEffectiveDownloadProxy()) {
            switchCoordinator.clearAllCooldowns()
            requestStateRebuild()
        }

    /** 批量下载配置（有界并发，内部复用 YAML 合法性预检与原子写入）。 */
    fun downloadAllConfigs(context: Context, onlyMatched: Boolean = false): List<M2mManager.M2mBatchResult> {
        val results =
            M2mBatchOps.downloadAllConfigs(context, currentConfigs(), onlyMatched) { configName, changed ->
                prefetchRetryAfterMs.remove(configName)
                M2mPreparationOps.clearAutoRefreshBackoff(configName)
                switchCoordinator.clearCandidateCooldown(configName)
                if (changed) {
                    markNeedsRestartIfRunning("当前配置内容已更新，需重启生效", targetCandidateName = configName)
                }
            }
        if (results.isNotEmpty()) {
            requestStateRebuild()
        }
        return results
    }

    /** 批量校验本地缓存配置是否为合法 YAML 映射，并附带当前环境命中状态。 */
    fun validateAllCachedConfigs(context: Context): List<M2mManager.M2mBatchResult> =
        M2mBatchOps.validateAllCachedConfigs(context, currentConfigs())

    /** 批量测试所有候选的远端 configUrl 连通性、耗时与 YAML 有效性（有界并发，不覆盖本地缓存）。 */
    fun testAllConfigUrls(context: Context): List<M2mManager.M2mBatchResult> =
        M2mBatchOps.testAllConfigUrls(context, currentConfigs())

    fun deleteConfigCache(context: Context, candidateName: String): Result<M2mConfigCacheState> =
        M2mPreparationOps.deleteConfigCache(context, currentConfigs(), candidateName) { requestStateRebuild() }

    /**
     * Called on every tick. Checks each candidate's auto-refresh schedule and downloads
     * if due. Returns true if a running candidate's config changed (caller should restart VPN).
     */
    fun onTick(context: Context): Boolean =
        M2mPreparationOps.runPeriodicRefresh(
            context = context,
            configs = currentConfigs(),
            runningCandidateName = { currentUiState().runningCandidateName },
            lastPrefetchCandidateName = currentLastPrefetchCandidateName(),
            prefetchRetryAfterMs = prefetchRetryAfterMs,
            prefetchBackoffMs = M2mManager.PREFETCH_RETRY_BACKOFF_MS,
            onRebuild = { requestStateRebuild() },
        )

    private data class PrepareSnapshot(
        val selected: M2mCandidateState?,
        val store: M2mStateStore?,
        val m2mCoreUrl: String?,
        val downloadProxy: String?,
        val configsEmpty: Boolean,
        val dnsRules: List<M2mDnsRuleConfig>,
    )

    fun prepareSelectedCandidate(
        context: Context,
        candidateOverride: M2mCandidateState? = null,
        effectiveDnsOverride: M2mEffectiveDnsConfig? = null,
    ): Result<PreparedM2mArtifacts> {
        val snap =
            synchronized(stateLock) {
                PrepareSnapshot(
                    selected = candidateOverride ?: getSelectedCandidate(),
                    store = currentStateStore(),
                    m2mCoreUrl = currentM2mCoreUrl(),
                    downloadProxy = currentEffectiveDownloadProxy(),
                    configsEmpty = currentConfigs().isEmpty(),
                    dnsRules = currentDnsRules(),
                )
            }
        val effectiveDns =
            when {
                snap.configsEmpty -> M2mEffectiveDnsConfig.EMPTY
                effectiveDnsOverride != null -> effectiveDnsOverride
                else -> M2mDnsResolver.resolve(context, snap.dnsRules)
            }
        return M2mPreparationOps.prepareSelectedCandidate(
            context = context,
            selected = snap.selected,
            store = snap.store,
            m2mCoreUrl = snap.m2mCoreUrl,
            downloadProxy = snap.downloadProxy,
            effectiveDns = effectiveDns,
            onStatusChange = { status, msg -> notifyRuntimeStatus(status, msg) },
        )
    }
}

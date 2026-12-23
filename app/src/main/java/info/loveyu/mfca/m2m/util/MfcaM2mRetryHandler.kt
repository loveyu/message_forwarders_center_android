package info.loveyu.mfca.m2m.util

import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.core.M2mCoreManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MfcaM2mRetryHandler(
    private val service: MfcaM2mService,
    private val retryAttemptsMax: Int = 3,
    private val retryDelayMs: Long = 5_000L,
    private val exhaustedBackoffMs: Long = 10 * 60_000L,
) {
    @Volatile
    var retryAttempts: Int = 0
    private var retryJob: Job? = null
    @Volatile private var pendingRetryCandidate: String? = null
    @Volatile private var exhaustedCandidate: String? = null
    @Volatile private var exhaustedNetworkSummary: String? = null
    @Volatile private var exhaustedUntilMs: Long = 0L

    /**
     * 判断被动定时 tick 触发的普通同步是否应当跳过，避免打断同一候选的退避重试并清零重试计数，
     * 或在全部重试耗尽后仍以 tick 周期反复空转轰炸同一故障候选。
     */
    fun shouldSkipPassiveSync(
        candidateName: String?,
        networkSummary: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (candidateName == null) return false
        if (retryJob?.isActive == true && pendingRetryCandidate == candidateName) {
            return true
        }
        return exhaustedCandidate == candidateName &&
            exhaustedNetworkSummary == networkSummary &&
            nowMs < exhaustedUntilMs
    }

    fun resetForActiveSync(reason: String) {
        cancelPendingRetry(reason)
        retryAttempts = 0
        clearExhausted()
    }

    fun clearExhausted() {
        exhaustedCandidate = null
        exhaustedNetworkSummary = null
        exhaustedUntilMs = 0L
    }

    fun nextRetryReason(candidateName: String, sessionId: Long): String? {
        if (sessionId != service.runtimeSessionId) {
            LogManager.logDebug("VPN", "Retry not allowed for $candidateName: sessionId mismatch ($sessionId != ${service.runtimeSessionId})")
            return "runtime already replaced by another m2m candidate"
        }
        val state = M2mManager.state.value
        if (!state.isEnabled) {
            LogManager.logDebug("VPN", "Retry not allowed for $candidateName: vpn is disabled")
            return "vpn is disabled"
        }
        if (state.activeCandidateName != candidateName) {
            LogManager.logDebug("VPN", "Retry not allowed for $candidateName: active candidate changed to ${state.activeCandidateName}")
            return "another m2m candidate is now preferred"
        }
        if (retryAttempts >= retryAttemptsMax) {
            LogManager.logDebug("VPN", "Retry not allowed for $candidateName: retry limit reached ($retryAttempts/$retryAttemptsMax)")
            return REASON_RETRY_LIMIT_REACHED
        }
        return null
    }

    fun scheduleRetry(candidateName: String, message: String) {
        cancelPendingRetry("scheduling next retry")
        retryAttempts += 1
        pendingRetryCandidate = candidateName
        val retryMessage = service.getString(R.string.vpn_retrying, candidateName, retryAttempts, retryAttemptsMax)
        LogManager.logWarn("VPN", "$message. $retryMessage")
        M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, retryMessage)
        MfcaM2mNotificationHelper.updateNotification(service)
        retryJob = service.serviceScope.launch {
            delay(retryDelayMs * retryAttempts)
            val state = M2mManager.state.value
            if (!state.isEnabled || state.activeCandidateName != candidateName) {
                LogManager.logInfo("VPN", "Cancel pending retry for $candidateName because runtime target changed")
                return@launch
            }
            LogManager.logInfo("VPN", "Retrying VPN startup for $candidateName")
            service.syncRuntime(forceRestart = true, isRetry = true)
        }
    }

    /**
     * 重试耗尽后的分级自愈：
     * 1. 若存在与当前不同的 Last-Known-Good 配置备份，自动回滚并重新启动（至多触发一次）；
     * 2. 若属于核心/启动故障且存在 `.so.bak` 核心备份，自动回滚核心并重新启动（消费 `.bak`，至多一次）；
     * 3. 将当前候选拉入冷却窗口；若当前网络存在其他健康备选，立即自动降级切换；
     * 4. 若全部无解，仅置 error 状态并**保留全局开关 isEnabled=true**，待网络/配置恢复后自动自愈。
     */
    fun handleExhaustedFailure(candidateName: String, retryReason: String, message: String) {
        retryAttempts = 0
        pendingRetryCandidate = null
        if (!M2mManager.state.value.isEnabled) {
            clearExhausted()
            M2mManager.clearRunningCandidate(M2mRuntimeStatus.disabled, "m2m is disabled")
            MfcaM2mNotificationHelper.updateNotification(service)
            return
        }

        if (retryReason == REASON_RETRY_LIMIT_REACHED) {
            if (M2mConfigCacheManager.hasDifferentLastGood(service, candidateName)) {
                val restored = M2mManager.rollbackCandidateConfig(service, candidateName).getOrDefault(false)
                if (restored) {
                    val notice = "候选 $candidateName 连续启动失败，已自动回滚至上次可用配置并重试"
                    LogManager.logWarn("VPN", "$notice (cause=$message)")
                    M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, notice)
                    MfcaM2mNotificationHelper.updateNotification(service)
                    scheduleImmediateRecovery("config rollback for $candidateName")
                    return
                }
            }

            if (shouldAttemptCoreRollback(message) && M2mCoreManager.hasBackupCore(service)) {
                if (info.loveyu.mfca.plugin.M2mPluginCore.everLoadedInProcess) {
                    LogManager.logWarn(
                        "VPN",
                        "候选 $candidateName 核心启动失败：当前主进程已 dlopen 新版 .so，跳过原地自动回滚（保留 .bak 备份，请在 UI 回滚并重启应用生效）",
                    )
                } else {
                    val rolledBack = M2mManager.rollbackCorePlugin(service).isSuccess
                    if (rolledBack) {
                        val notice = "候选 $candidateName 连续启动失败，已自动回滚上一版本核心并重试"
                        LogManager.logWarn("VPN", "$notice (cause=$message)")
                        M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, notice)
                        MfcaM2mNotificationHelper.updateNotification(service)
                        scheduleImmediateRecovery("core rollback for $candidateName")
                        return
                    }
                }
            }

            M2mManager.markCandidateFailedCooldown(candidateName)
            val currentState = M2mManager.state.value
            if (currentState.switchMode == M2mSwitchMode.manual && currentState.manualCandidateName == candidateName) {
                M2mManager.switchToAutoMode()
            }
            val fallbackName = M2mManager.getSelectedCandidate()?.config?.name
            if (fallbackName != null && fallbackName != candidateName) {
                val notice = "候选 $candidateName 连续启动失败，已自动降级切换至 $fallbackName"
                LogManager.logWarn("VPN", "$notice (cause=$message)")
                M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, notice)
                MfcaM2mNotificationHelper.updateNotification(service)
                scheduleImmediateRecovery("failover $candidateName -> $fallbackName")
                return
            }
            markExhausted(candidateName, M2mManager.state.value.currentNetworkSummary)
        }

        LogManager.logWarn("VPN", "Exhausted recovery for $candidateName ($retryReason), keeping enabled=true: $message")
        M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, "$message（已保留开关，可回滚或待恢复重试）")
        MfcaM2mNotificationHelper.updateNotification(service)
    }

    internal fun markExhausted(
        candidateName: String,
        networkSummary: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        exhaustedCandidate = candidateName
        exhaustedNetworkSummary = networkSummary
        exhaustedUntilMs = nowMs + exhaustedBackoffMs
    }

    private fun shouldAttemptCoreRollback(message: String): Boolean {
        val permRequired = service.getString(R.string.vpn_permission_required)
        val tunFailed = service.getString(R.string.vpn_establish_failed)
        if (message == permRequired || message == tunFailed) return false
        return isCoreRollbackCandidateError(message)
    }

    private fun scheduleImmediateRecovery(reason: String) {
        cancelPendingRetry("scheduling immediate recovery: $reason")
        clearExhausted()
        retryJob = service.serviceScope.launch {
            if (!M2mManager.state.value.isEnabled) return@launch
            LogManager.logInfo("VPN", "Launching immediate VPN recovery: $reason")
            service.syncRuntime(forceRestart = true, isRetry = false)
        }
    }

    fun cancelPendingRetry(reason: String) {
        if (retryJob?.isActive == true) {
            LogManager.logInfo("VPN", "Canceling pending VPN retry: $reason")
        }
        retryJob?.cancel()
        retryJob = null
        pendingRetryCandidate = null
    }

    companion object {
        internal const val REASON_RETRY_LIMIT_REACHED = "retry limit reached"

        /** 判断错误消息是否可能与核心 `.so` 自身不兼容/崩溃有关，排除明确的环境与端口占用故障。 */
        internal fun isCoreRollbackCandidateError(message: String): Boolean {
            val lower = message.lowercase()
            if (lower.contains("failed to download config")) return false
            if (lower.contains("address already in use")) return false
            if (lower.contains("local proxy listen failed")) return false
            if (lower.contains("本地端口")) return false
            return true
        }
    }
}

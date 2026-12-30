package info.loveyu.mfca.m2m.util

import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager

internal sealed class AutoDownloadOutcome {
    object None : AutoDownloadOutcome()
    object Succeeded : AutoDownloadOutcome()
    data class Failed(val candidateName: String, val message: String) : AutoDownloadOutcome()
}

internal fun MfcaM2mService.autoDownloadFirstMatch(): AutoDownloadOutcome {
    val candidates = M2mManager.state.value.candidates
    for (candidate in candidates) {
        if (!candidate.config.enabled || !candidate.networkMatched) continue
        if (candidate.configCacheState.isCached) continue

        LogManager.logInfo("VPN", "Auto-downloading config for ${candidate.config.name}")
        M2mManager.updateRuntimeStatus(
            M2mRuntimeStatus.preparing,
            "Downloading config for ${candidate.config.name}",
        )
        MfcaM2mNotificationHelper.updateNotification(this)

        val result = M2mConfigCacheManager.downloadConfig(this, candidate.config)
        result.onSuccess {
            M2mManager.refresh()
            return AutoDownloadOutcome.Succeeded
        }
        result.onFailure { error ->
            val errMsg = error.message ?: "未知错误"
            LogManager.logWarn("VPN", "Auto-download failed for ${candidate.config.name}: $errMsg")
            // 若下载失败后状态仍停留在 preparing，显式恢复为运行态或错误态，防止卡死
            val latestState = M2mManager.state.value
            if (latestState.runtimeStatus == M2mRuntimeStatus.preparing) {
                val runningCore = M2mProcessManager.current()
                if (runningCore != null && latestState.runningCandidateName == runningCore.candidateName) {
                    M2mManager.updateRuntimeStatus(
                        M2mRuntimeStatus.running,
                        "m2m 运行中: ${runningCore.candidateName}",
                    )
                } else {
                    M2mManager.updateRuntimeStatus(
                        M2mRuntimeStatus.error,
                        "自动下载 ${candidate.config.name} 配置失败: $errMsg",
                    )
                }
                MfcaM2mNotificationHelper.updateNotification(this)
            }
            return AutoDownloadOutcome.Failed(candidate.config.name, errMsg)
        }
        return AutoDownloadOutcome.None
    }
    return AutoDownloadOutcome.None
}

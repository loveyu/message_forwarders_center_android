package info.loveyu.mfca.m2m.util

import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager

internal fun MfcaM2mService.autoDownloadFirstMatch() {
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
        result.onSuccess { M2mManager.refresh() }
        result.onFailure { error ->
            LogManager.logWarn("VPN", "Auto-download failed for ${candidate.config.name}: ${error.message}")
        }
        return
    }
}

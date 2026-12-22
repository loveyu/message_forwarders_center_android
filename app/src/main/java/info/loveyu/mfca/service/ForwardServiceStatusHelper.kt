package info.loveyu.mfca.service

import info.loveyu.mfca.config.AppStatusConfig
import info.loveyu.mfca.util.AppStatusManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor

internal fun ForwardService.saveStatus() {
    try {
        val status = AppStatusConfig(
            configUrl = ForwardService.currentConfigUrl,
            isRunning = ForwardService.isRunning,
            isReceivingEnabled = ForwardService.isReceivingEnabled,
            isForwardingEnabled = ForwardService.isForwardingEnabled,
            isWakeLockEnabled = ForwardService.isWakeLockEnabled,
            isWifiLockEnabled = ForwardService.isWifiLockEnabled,
            autoStart = preferences.autoStart,
            appAutoStartOnBoot = preferences.autoStart,
        )
        AppStatusManager.saveStatus(this, status)
    } catch (e: Exception) {
        LogManager.logWarn("APP_STATUS", "Failed to save status: ${e.message}")
    }
}

internal fun ForwardService.loadStatus() {
    try {
        val status = AppStatusManager.loadStatus(this)
        ForwardService.currentConfigUrl = status.configUrl
        ForwardService.isReceivingEnabled = status.isReceivingEnabled
        ForwardService.isForwardingEnabled = status.isForwardingEnabled
        ForwardService.isWakeLockEnabled = status.isWakeLockEnabled
        ForwardService.isWifiLockEnabled = status.isWifiLockEnabled
        preferences.receivingEnabled = status.isReceivingEnabled
        preferences.forwardingEnabled = status.isForwardingEnabled
        preferences.autoStart = status.autoStart
        wasRunningBeforeRestart = status.isRunning
        LogManager.logDebug(
            "APP_STATUS",
            "Status loaded: running=${status.isRunning}, autoStart=${status.autoStart}, receive=${status.isReceivingEnabled}, forward=${status.isForwardingEnabled}, wakeLock=${status.isWakeLockEnabled}",
        )
    } catch (e: Exception) {
        LogManager.logWarn("APP_STATUS", "Failed to load status: ${e.message}")
    }
}

internal fun ForwardService.writeDestroyExitEvent(wasRunning: Boolean, finalDestroyReason: String) {
    LogManager.writeExitEventSync(
        ctx = this,
        event = "forward-service-onDestroy",
        reason = finalDestroyReason,
        extras =
            mapOf(
                "wasRunning" to wasRunning.toString(),
                "receivedCount" to ForwardService.receivedCount.toString(),
                "forwardedCount" to ForwardService.forwardedCount.toString(),
                "linkCount" to ForwardService.linkCount.toString(),
                "inputCount" to ForwardService.inputCount.toString(),
                "outputCount" to ForwardService.outputCount.toString(),
                "isReceivingEnabled" to ForwardService.isReceivingEnabled.toString(),
                "isForwardingEnabled" to ForwardService.isForwardingEnabled.toString(),
                "isWakeLockEnabled" to ForwardService.isWakeLockEnabled.toString(),
                "isWifiLockEnabled" to ForwardService.isWifiLockEnabled.toString(),
                "currentConfigUrl" to
                    ForwardService.currentConfigUrl.ifBlank { "<empty>" }.let { SensitiveRedactor.redactUrl(it) },
            ),
    )
}

internal fun ForwardService.setReceivingEnabled(enabled: Boolean) {
    ForwardService.isReceivingEnabled = enabled
    preferences.receivingEnabled = enabled
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", if (enabled) "已恢复接收" else "已暂停接收")
}

internal fun ForwardService.setForwardingEnabled(enabled: Boolean) {
    ForwardService.isForwardingEnabled = enabled
    preferences.forwardingEnabled = enabled
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", if (enabled) "已恢复转发" else "已暂停转发")
}

internal fun ForwardService.setWakeLockEnabled(enabled: Boolean) {
    ForwardService.isWakeLockEnabled = enabled
    if (enabled) acquireWakeLock() else releaseWakeLock()
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", if (enabled) "已启用 WakeLock" else "已关闭 WakeLock")
}

internal fun ForwardService.setWifiLockEnabled(enabled: Boolean) {
    ForwardService.isWifiLockEnabled = enabled
    if (enabled) acquireWifiLock() else releaseWifiLock()
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", if (enabled) "已启用 WifiLock" else "已关闭 WifiLock")
}

internal fun ForwardService.onWakeLockAutoReleased() {
    ForwardService.isWakeLockEnabled = false
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", "WakeLock auto-released after ${wakeLockTimeoutMs / 1000}s timeout")
}

internal fun ForwardService.onWifiLockAutoReleased() {
    ForwardService.isWifiLockEnabled = false
    saveStatus()
    invalidateNotificationStatsCache()
    updateNotification()
    ForwardService.notifyStatsChanged()
    LogManager.logInfo("SERVICE", "WifiLock auto-released after ${wifiLockTimeoutMs / 1000}s timeout")
}

internal fun ForwardService.acquireWakeLock() {
    lockController.acquireWakeLock(wakeLockTimeoutMs) { onWakeLockAutoReleased() }
}

internal fun ForwardService.acquireWifiLock() {
    lockController.acquireWifiLock(wifiLockTimeoutMs) { onWifiLockAutoReleased() }
}

internal fun ForwardService.releaseWakeLock() {
    lockController.releaseWakeLock()
}

internal fun ForwardService.releaseWifiLock() {
    lockController.releaseWifiLock()
}

internal fun ForwardService.releaseLocks() {
    lockController.releaseAll()
}

package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.input.http.HttpVirtualInput
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 输入源生命周期启停与网络条件健康检查（供 [InputManager] 复用）。
 */
internal object InputConditionChecker {

    fun checkAll(
        ctx: Context,
        snapshot: List<InputManager.InputEntry>,
        isStillValid: () -> Boolean,
    ) {
        snapshot.forEach { entry ->
            if (!isStillValid()) return
            val input = entry.input
            val config = entry.config

            if (!config.enabled) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: input disabled")
                    input.stop()
                }
                return@forEach
            }

            // SharedHttpInput server entries manage a shared NanoHTTPD lifecycle
            // Virtual inputs (HttpVirtualInput) always report running, skip health check
            if (config.isSharedServer || input is HttpVirtualInput) {
                if (config.isSharedServer) {
                    if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                        if (input.isRunning()) {
                            LogManager.logDebug("INPUT", "Stopping shared HTTP server ${config.name}: network conditions not met")
                            input.stop()
                        }
                    } else if (!input.isRunning() && !input.hasFatalError()) {
                        if (!isStillValid()) return
                        LogManager.logDebug("INPUT", "Restarting shared HTTP server: ${config.name}")
                        try {
                            input.start()
                        } catch (e: Exception) {
                            LogManager.logError("INPUT", "Restart failed for shared HTTP server ${config.name}: ${e.message}")
                        }
                    }
                }
                return@forEach
            }

            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: network conditions not met")
                    input.stop()
                }
                return@forEach
            }

            if (config.isLinkBased && config.linkId != null) {
                if (!LinkManager.isNetworkAvailable() || !LinkManager.shouldEnableLink(config.linkId)) {
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} network conditions not met")
                        input.stop()
                    }
                    return@forEach
                }
                val link = LinkManager.getLink(config.linkId)
                if (link == null || !link.isConnected()) {
                    // 链路正在建连或网络条件满足且开启自动重连时，保留已挂载监听器避免断链重连期间 0~40s 丢消息空窗
                    if (link != null && (link.isConnecting() || link.shouldAutoReconnect())) {
                        return@forEach
                    }
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} not connected")
                        input.stop()
                    }
                    return@forEach
                }
            }

            if (!input.isRunning()) {
                if (input.hasFatalError()) return@forEach
                if (!isStillValid()) return
                LogManager.logDebug("INPUT", "Restarting ${config.name} (link: ${config.linkId})...")
                try {
                    input.start()
                } catch (e: Exception) {
                    LogManager.logError("INPUT", "Restart failed for ${config.name}: ${e.message}")
                }
            }
        }
    }

    fun startAll(ctx: Context?, entries: List<InputManager.InputEntry>) {
        LogManager.logDebug("INPUT", "Starting all inputs (${entries.size} entries)")
        entries.forEach { entry ->
            try {
                if (!entry.config.enabled) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: input disabled")
                    return@forEach
                }
                if (ctx != null && !NetworkChecker.shouldEnable(ctx, entry.config.whenCondition, entry.config.deny)) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: network conditions not met")
                    return@forEach
                }
                if (ctx != null && entry.config.isLinkBased && entry.config.linkId != null) {
                    val linkConfig = LinkManager.getLinkConfig(entry.config.linkId)
                    if (linkConfig != null && !NetworkChecker.shouldEnable(ctx, linkConfig.whenCondition, linkConfig.deny)) {
                        LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: link ${entry.config.linkId} network conditions not met")
                        return@forEach
                    }
                }
                if (!entry.input.isRunning()) {
                    entry.input.start()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Failed to start ${entry.config.name}: ${e.message}")
            }
        }
    }

    fun stopEntries(targetEntries: List<InputManager.InputEntry>) {
        targetEntries.forEach { entry ->
            try {
                entry.input.stop()
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping ${entry.config.name}: ${e.message}")
            }
        }
    }
}

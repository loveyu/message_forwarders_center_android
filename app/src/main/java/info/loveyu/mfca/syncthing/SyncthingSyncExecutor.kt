package info.loveyu.mfca.syncthing

import android.content.Context
import android.os.SystemClock
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.Executor

/**
 * Syncthing 条件评估、防抖停机、动态代理变更同步与按需补下载调度执行器（供 [SyncthingPluginManager] 在持有协调锁时调用）。
 */
internal class SyncthingSyncExecutor(
    private val lock: Any,
    private val policy: SyncthingPolicyCoordinator,
    private val lifecycleExecutor: Executor,
    private val conditionStopDelayMs: Long,
    private val proxyChangeDebounceMs: Long,
    private val stopWaitMs: Long,
    private val isHostShuttingDown: () -> Boolean,
    private val getCurrentConfig: () -> SyncthingConfig,
    private val getConfiguredCoreUrl: () -> String,
    private val getConfiguredDownloadProxy: () -> String,
    private val getActiveGuiPort: () -> Int,
    private val getAppliedLaunchOptions: () -> SyncthingLaunchOptions?,
    private val isActuallyRunning: (Context) -> Boolean,
    private val startInternal: (Context) -> Unit,
    private val stopAndWaitInternal: (Context, Long) -> Boolean,
) {
    companion object {
        private const val TAG = "SYNCTHING_MGR"
    }

    fun evaluateAndSyncLocked(
        context: Context,
        immediateProxyChange: Boolean,
    ) {
        if (isHostShuttingDown()) return
        val currentConfig = getCurrentConfig()
        val mode = policy.getControlMode(context)
        val condResult =
            if (mode == SyncthingControlMode.AUTO && currentConfig.enabled) {
                policy.evaluateConditions(context, currentConfig)
            } else {
                null
            }
        val shouldRun =
            when (mode) {
                SyncthingControlMode.FORCE_START -> true
                SyncthingControlMode.FORCE_STOP -> false
                SyncthingControlMode.AUTO -> currentConfig.enabled && (condResult?.enabled == true)
            }

        if (!PluginManager.isInstalled(context, SyncthingPaths.PLUGIN_NAME)) {
            policy.stopDebouncer.reset()
            if (isActuallyRunning(context)) stopAndWaitInternal(context, stopWaitMs)
            if (shouldRun) {
                val pending =
                    policy.claimPendingAutoDownload(
                        context,
                        currentConfig,
                        getConfiguredCoreUrl(),
                        getConfiguredDownloadProxy(),
                    )
                if (pending != null) {
                    val appCtx = context.applicationContext
                    lifecycleExecutor.execute {
                        val ok =
                            runCatching {
                                SyncthingProcessController.installCore(appCtx, pending.first, pending.second)
                            }.onFailure { e ->
                                LogManager.logWarn(TAG, "切入匹配网络自动下载 syncthing 核心插件失败: ${e.message}")
                            }.isSuccess
                        policy.finishAutoDownload(ok)
                        synchronized(lock) {
                            if (!isHostShuttingDown()) evaluateAndSyncLocked(appCtx, immediateProxyChange = true)
                            policy.notifyStateChanged()
                        }
                    }
                }
            }
            return
        }

        val running = isActuallyRunning(context)
        if (shouldRun) {
            syncWhileShouldRunLocked(context, currentConfig, running, immediateProxyChange)
            return
        }

        if (!running) {
            policy.stopDebouncer.reset()
            return
        }

        // 仅在 AUTO 且已启用但网络/充电等条件暂不满足时启用延迟防抖，避免网络波动频繁杀进程重扫
        val isConditionTransientStop =
            mode == SyncthingControlMode.AUTO && currentConfig.enabled && condResult?.enabled == false
        if (isConditionTransientStop) {
            val decision = policy.stopDebouncer.onConditionUnmatched(SystemClock.elapsedRealtime())
            if (!decision.shouldStop) {
                if (decision.justEntered) {
                    val reason = condResult.reason ?: "条件不满足"
                    LogManager.logInfo(TAG, "Syncthing 条件暂不满足（$reason），将在 ${conditionStopDelayMs / 1000}s 后停止并退出进程")
                    policy.notifyStateChanged()
                }
                val remainingMs = (conditionStopDelayMs - decision.elapsedMs).coerceAtLeast(200L) + 200L
                policy.scheduleDebouncedSyncLocked(remainingMs) {
                    if (!isHostShuttingDown()) evaluateAndSyncLocked(context, immediateProxyChange = false)
                }
                return
            }
            LogManager.logInfo(TAG, "Syncthing 条件持续不满足已达 ${decision.elapsedMs / 1000}s，开始优雅停止并退出进程")
        } else {
            policy.stopDebouncer.reset()
        }

        if (stopAndWaitInternal(context, stopWaitMs)) {
            policy.stopDebouncer.reset()
        }
    }

    private fun syncWhileShouldRunLocked(
        context: Context,
        currentConfig: SyncthingConfig,
        running: Boolean,
        immediateProxyChange: Boolean,
    ) {
        if (policy.stopDebouncer.reset()) {
            LogManager.logInfo(TAG, "Syncthing 运行条件已恢复，取消延迟停机")
            policy.notifyStateChanged()
        }
        val desiredOptions = policy.resolveLaunchOptions(context, currentConfig, getActiveGuiPort())
        val snap = SyncthingRuntimeProbe.readStateJson(context)
        val runningGuiPort = snap?.optInt("guiPort", 0)?.takeIf { it > 0 }
        val runningLaunchHash =
            if (snap != null && snap.has("launchHash") && !snap.isNull("launchHash")) {
                snap.optString("launchHash", "").ifBlank { null }
            } else {
                null
            }
        val appliedLaunchOptions = getAppliedLaunchOptions()

        if (!running) {
            policy.proxyChangeDebouncer.reset()
            startInternal(context)
            return
        }
        if (!desiredOptions.requiresRestart(runningGuiPort, appliedLaunchOptions, runningLaunchHash)) {
            policy.proxyChangeDebouncer.reset()
            return
        }

        val redactedProxy = SyncthingEnvHelper.redactProxy(desiredOptions.proxy)
        val isDynamicProxyOnly =
            !immediateProxyChange &&
                policy.isProxyEnabled(context) &&
                SyncthingEnvHelper.isM2mProxyTarget(currentConfig.proxy) &&
                desiredOptions.isProxyOnlyChangeFrom(appliedLaunchOptions, runningGuiPort)
        if (isDynamicProxyOnly) {
            val decision =
                policy.proxyChangeDebouncer.evaluate(
                    currentValue = appliedLaunchOptions?.proxy.orEmpty(),
                    targetValue = desiredOptions.proxy,
                    nowMs = SystemClock.elapsedRealtime(),
                )
            if (!decision.shouldApply) {
                if (decision.justChanged) {
                    LogManager.logInfo(
                        TAG,
                        "检测到内置 m2m 代理变化（目标=${redactedProxy.ifEmpty { "直连" }}），防抖 ${proxyChangeDebounceMs / 1000}s 后复检生效",
                    )
                    policy.scheduleDebouncedSyncLocked(proxyChangeDebounceMs + 200L) {
                        if (!isHostShuttingDown()) {
                            evaluateAndSyncLocked(
                                context = context.applicationContext,
                                immediateProxyChange = false,
                            )
                        }
                    }
                }
                return
            }
        }

        LogManager.logInfo(
            TAG,
            "Syncthing 运行参数已变更（guiPort=${desiredOptions.guiPort}, localDiscovery=${desiredOptions.localDiscovery}, proxy=${redactedProxy.ifEmpty { "direct" }}, envCount=${desiredOptions.env.size}），重启进程生效",
        )
        if (stopAndWaitInternal(context, stopWaitMs)) {
            policy.proxyChangeDebouncer.reset()
            startInternal(context)
        } else {
            LogManager.logWarn(TAG, "Syncthing 参数变更重启前停机超时，延后至下一周期重试")
        }
    }
}

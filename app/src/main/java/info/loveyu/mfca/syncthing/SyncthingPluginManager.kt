package info.loveyu.mfca.syncthing

import android.content.Context
import android.os.SystemClock
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.ui.log.UnifiedLogDataSource
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * Syncthing 插件主进程统一协调层：
 * 负责主配置同步、条件启停、代理开关持久化与防抖联动、插件 `.so` 安装/热更新/回滚以及状态查询。
 */
internal object SyncthingPluginManager {
    private const val TAG = "SYNCTHING_MGR"
    private const val STOP_WAIT_MS = 12_000L
    internal const val CONDITION_STOP_DELAY_MS = 60_000L
    internal const val PROXY_CHANGE_DEBOUNCE_MS = 15_000L
    internal const val ACTION_SYNC_DEBOUNCE_MS = 1_500L

    private val lock = Any()
    private val lifecycleExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "syncthing-lifecycle").apply { isDaemon = true }
        }
    private val policy =
        SyncthingPolicyCoordinator(
            lock = lock,
            conditionStopDelayMs = CONDITION_STOP_DELAY_MS,
            proxyChangeDebounceMs = PROXY_CHANGE_DEBOUNCE_MS,
        )
    private var appliedLaunchOptions: SyncthingLaunchOptions? = null

    @Volatile private var currentConfig: SyncthingConfig = SyncthingConfig()
    @Volatile private var configuredCoreUrl: String = ""
    @Volatile private var configuredDownloadProxy: String = ""

    fun activeGuiPort(): Int = currentConfig.guiPort.takeIf { it in 1024..65535 } ?: SyncthingPaths.DEFAULT_GUI_PORT

    /** 返回当前 `:syncthing` 实际监听端口（进程存活且快照有效时优先快照，否则回退配置端口）。 */
    fun runningGuiPort(context: Context): Int = SyncthingRuntimeProbe.resolveRunningGuiPort(context, activeGuiPort())

    fun activeCoreUrl(): String = configuredCoreUrl

    fun activeDownloadProxy(): String = configuredDownloadProxy

    fun getControlMode(context: Context): SyncthingControlMode = policy.getControlMode(context)

    fun setControlMode(context: Context, mode: SyncthingControlMode) =
        synchronized(lock) { policy.setControlMode(context, mode) }

    /** 在单次协调锁内原子切换运行模式、取消在途防抖并立即同步运行态。 */
    fun setControlModeAndSync(context: Context, mode: SyncthingControlMode): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                policy.setControlMode(appCtx, mode)
                policy.proxyChangeDebouncer.reset()
                policy.cancelDebouncedSyncLocked()
                evaluateAndSyncLocked(appCtx, autoDownloadIfConfigured = false, immediateProxyChange = true)
            }
            getStatus(appCtx, includeRestSummary = true)
        }

    fun isProxyEnabled(context: Context): Boolean = policy.isProxyEnabled(context)

    /** 持久化写入代理开关状态（协调锁内原子落盘），并按 [debounced] 选择立即同步或防抖合并重启。 */
    fun setProxyEnabled(
        context: Context,
        enabled: Boolean,
        debounced: Boolean = false,
        debounceMs: Long = ACTION_SYNC_DEBOUNCE_MS,
    ): Result<SyncthingStatus> = updateProxySwitch(context, debounced, debounceMs) { enabled }

    /** 在协调锁内原子翻转代理开关状态，杜绝并发 toggle 读改写竞态。 */
    fun toggleProxyEnabled(
        context: Context,
        debounced: Boolean = false,
        debounceMs: Long = ACTION_SYNC_DEBOUNCE_MS,
    ): Result<SyncthingStatus> = updateProxySwitch(context, debounced, debounceMs) { !it }

    /** 同步主配置中的 `plugin.syncthingCore` 与 `syncthing` 段，并按需触发条件评估。 */
    fun syncFromAppConfig(context: Context, appConfig: AppConfig?) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            hostShuttingDown = false
            currentConfig = appConfig?.syncthing ?: SyncthingConfig()
            configuredCoreUrl = appConfig?.plugin?.syncthingCore?.trim().orEmpty()
            configuredDownloadProxy = appConfig?.plugin?.downloadProxy?.trim().orEmpty()
            policy.proxyChangeDebouncer.reset()
            policy.cancelDebouncedSyncLocked()
            evaluateAndSyncLocked(appCtx, autoDownloadIfConfigured = true, immediateProxyChange = true)
        }
    }

    /** 经单线程生命周期队列异步同步主配置，确保与停服收口严格保序、不拉起孤儿进程。 */
    fun syncFromAppConfigAsync(
        context: Context,
        appConfig: AppConfig?,
        shouldProceed: () -> Boolean = { true },
    ) {
        val appCtx = context.applicationContext
        lifecycleExecutor.execute {
            if (!shouldProceed()) return@execute
            runCatching { syncFromAppConfig(appCtx, appConfig) }.onFailure { e ->
                LogManager.logWarn(TAG, "同步 Syncthing 插件配置失败: ${e.message}")
            }
        }
    }

    @Volatile private var hostShuttingDown: Boolean = false

    /** ForwardService 统一 Ticker 周期调用：检测条件与动态代理变化并自动启停/对齐 `:syncthing`。 */
    fun onTick(context: Context) {
        synchronized(lock) {
            if (hostShuttingDown) return
            evaluateAndSyncLocked(context.applicationContext, autoDownloadIfConfigured = false, immediateProxyChange = false)
        }
    }

    /** 启动 `:syncthing` 并等待本地 REST API 就绪。 */
    fun start(context: Context, updateModeToManual: Boolean = false): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                hostShuttingDown = false
                policy.resetAllLocked()
                if (updateModeToManual) {
                    policy.setControlMode(appCtx, SyncthingControlMode.FORCE_START)
                }
                require(PluginManager.isInstalled(appCtx, SyncthingPaths.PLUGIN_NAME)) {
                    "尚未安装 Syncthing 核心插件（libsyncthing_plugin.so）"
                }
                startInternal(appCtx)
            }
            getStatus(appCtx, includeRestSummary = true)
        }

    /** 请求优雅停机并同步等待确认 `:syncthing` 完全停止。 */
    fun stopAndWait(
        context: Context,
        timeoutMs: Long = STOP_WAIT_MS,
        updateModeToManual: Boolean = false,
    ): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                policy.resetAllLocked()
                if (updateModeToManual) {
                    policy.setControlMode(appCtx, SyncthingControlMode.FORCE_STOP)
                }
                val stopped = stopAndWaitInternal(appCtx, timeoutMs)
                check(stopped) { "等待 Syncthing 停止超时（${timeoutMs}ms），请稍后重试" }
            }
            getStatus(appCtx, includeRestSummary = false)
        }

    /** 重启 `:syncthing` 独立进程（先优雅停机再重新拉起）。 */
    fun restart(context: Context): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                policy.resetAllLocked()
                check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "停止旧 Syncthing 实例超时" }
                startInternal(appCtx)
            }
            getStatus(appCtx, includeRestSummary = true)
        }

    /** 安装或热更新 `libsyncthing_plugin.so`：停机杀旧进程 -> 原子替换 `.so` -> 可选恢复启动。 */
    fun installOrUpdatePlugin(
        context: Context,
        source: String,
        proxyAddress: String? = configuredDownloadProxy.ifBlank { null },
        restartIfWasRunning: Boolean = true,
    ): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            val trimmed = source.trim()
            require(trimmed.isNotEmpty()) { "插件来源路径或 URL 不能为空" }

            synchronized(lock) {
                policy.resetAllLocked()
                val wasRunning = isActuallyRunning(appCtx)
                if (wasRunning) {
                    check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "更新前停止 Syncthing 失败" }
                }
                SyncthingProcessController.ensureProcessExited(appCtx, activeGuiPort())
                SyncthingProcessController.installCore(appCtx, trimmed, proxyAddress)
                if (wasRunning && restartIfWasRunning) {
                    startInternal(appCtx)
                }
            }
            getStatus(appCtx, includeRestSummary = true)
        }

    /** 回滚到上一次替换前保留的 `.so.bak`。 */
    fun rollbackPlugin(context: Context): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                policy.resetAllLocked()
                val wasRunning = isActuallyRunning(appCtx)
                if (wasRunning) {
                    check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "回滚前停止 Syncthing 失败" }
                }
                SyncthingProcessController.ensureProcessExited(appCtx, activeGuiPort())
                PluginManager.rollbackFromBackup(appCtx, SyncthingPaths.PLUGIN_NAME).getOrThrow()
                if (wasRunning) {
                    startInternal(appCtx)
                }
            }
            getStatus(appCtx, includeRestSummary = true)
        }

    /**
     * 在独占协调锁内先核验 Syncthing 已彻底停止再执行数据操作（导出/导入/索引重置），
     * 防止操作进行中后台 Ticker 或规则防抖并发拉起 `:syncthing` 导致 SQLite 损坏。
     */
    fun <T> withExclusiveStoppedDataOp(context: Context, block: () -> T): T {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            policy.cancelDebouncedSyncLocked()
            assertStoppedForDataOp(appCtx)
            block()
        }
    }

    /** ForwardService 主动停服时经串行生命周期队列联动停止 `:syncthing` 并解绑，防止孤儿进程与竞态。 */
    fun stopOnHostServiceShutdown(context: Context) {
        hostShuttingDown = true
        val appCtx = context.applicationContext
        lifecycleExecutor.execute {
            synchronized(lock) {
                policy.resetAllLocked()
                if (isActuallyRunning(appCtx)) {
                    stopAndWaitInternal(appCtx, STOP_WAIT_MS)
                } else {
                    SyncthingProcessController.unbind(appCtx)
                }
            }
        }
    }

    fun assertStoppedForDataOp(context: Context) {
        SyncthingRuntimeProbe.assertStoppedForDataOp(context, activeGuiPort())
    }

    /** 轻量只读运行态探测（供 1s/2s 日志轮询使用），返回 `running to loaded`。 */
    fun getLightweightRuntimeState(context: Context): Pair<Boolean, Boolean> =
        SyncthingRuntimeProbe.getLightweightRuntimeState(context)

    /** 获取完整状态快照（可选通过本地 REST API 补全设备连接数和同步目录状态）。 */
    fun getStatus(context: Context, includeRestSummary: Boolean = true): SyncthingStatus {
        val appCtx = context.applicationContext
        val proxyEnabled = policy.isProxyEnabled(appCtx)
        val configuredProxy = currentConfig.proxy.trim()
        val targetEffectiveProxy =
            SyncthingEnvHelper.resolveEffectiveProxy(
                proxyEnabled = proxyEnabled,
                configuredProxy = configuredProxy,
                m2mLocalProxyPort = M2mManager.getLocalProxyPort(),
            )
        return SyncthingRuntimeProbe.collectStatus(
            context = appCtx,
            fallbackGuiPort = activeGuiPort(),
            controlMode = policy.getControlMode(appCtx),
            proxyEnabled = proxyEnabled,
            configuredProxy = SyncthingEnvHelper.redactProxy(configuredProxy),
            targetEffectiveProxy = SyncthingEnvHelper.redactProxy(targetEffectiveProxy),
            condition = evaluateConditions(appCtx),
            includeRestSummary = includeRestSummary,
        )
    }

    /** 读取最近 N 行 Syncthing 日志（按尾部字节窗口读取，避免全量加载整个日志文件）。 */
    fun readRecentLogs(context: Context, maxLines: Int = 200): String {
        val file = SyncthingPaths.logFile(context.applicationContext)
        if (!file.exists() || !file.isFile) return ""
        val lines = UnifiedLogDataSource.readTailLines(file)
        val tail = if (lines.size > maxLines) lines.takeLast(maxLines) else lines
        return tail.joinToString("\n")
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────────

    private fun updateProxySwitch(
        context: Context,
        debounced: Boolean,
        debounceMs: Long,
        computeNext: (Boolean) -> Boolean,
    ): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                val next = computeNext(policy.isProxyEnabled(appCtx))
                if (next) {
                    require(currentConfig.proxy.trim().isNotEmpty()) {
                        "尚未配置 syncthing.proxy，无法开启代理"
                    }
                }
                policy.persistProxyEnabledLocked(appCtx, next)
                policy.proxyChangeDebouncer.reset()
                if (debounced) {
                    policy.scheduleDebouncedSyncLocked(debounceMs) {
                        evaluateAndSyncLocked(appCtx, autoDownloadIfConfigured = false, immediateProxyChange = true)
                    }
                } else {
                    policy.cancelDebouncedSyncLocked()
                    evaluateAndSyncLocked(appCtx, autoDownloadIfConfigured = false, immediateProxyChange = true)
                }
            }
            getStatus(appCtx, includeRestSummary = !debounced)
        }

    private fun evaluateAndSyncLocked(
        context: Context,
        autoDownloadIfConfigured: Boolean,
        immediateProxyChange: Boolean,
    ) {
        val mode = policy.getControlMode(context)
        val condResult =
            if (mode == SyncthingControlMode.AUTO && currentConfig.enabled) evaluateConditions(context) else null
        val shouldRun =
            when (mode) {
                SyncthingControlMode.FORCE_START -> true
                SyncthingControlMode.FORCE_STOP -> false
                SyncthingControlMode.AUTO -> currentConfig.enabled && (condResult?.enabled == true)
            }

        val soFile = PluginManager.getInstalledPath(context, SyncthingPaths.PLUGIN_NAME)
        if (shouldRun && (!soFile.exists() || soFile.length() == 0L) && autoDownloadIfConfigured && configuredCoreUrl.isNotEmpty()) {
            runCatching {
                SyncthingProcessController.installCore(context, configuredCoreUrl, configuredDownloadProxy.ifBlank { null })
            }.onFailure { e ->
                LogManager.logWarn(TAG, "自动下载 syncthing 核心插件失败: ${e.message}")
            }
        }

        if (!PluginManager.isInstalled(context, SyncthingPaths.PLUGIN_NAME)) {
            policy.stopDebouncer.reset()
            if (isActuallyRunning(context)) stopAndWaitInternal(context, STOP_WAIT_MS)
            return
        }

        val running = isActuallyRunning(context)
        if (shouldRun) {
            syncWhileShouldRunLocked(context, running, immediateProxyChange)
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
                    LogManager.logInfo(TAG, "Syncthing 条件暂不满足（$reason），将在 ${CONDITION_STOP_DELAY_MS / 1000}s 后停止并退出进程")
                }
                val remainingMs = (CONDITION_STOP_DELAY_MS - decision.elapsedMs).coerceAtLeast(200L) + 200L
                policy.scheduleDebouncedSyncLocked(remainingMs) {
                    evaluateAndSyncLocked(context, autoDownloadIfConfigured = false, immediateProxyChange = false)
                }
                return
            }
            LogManager.logInfo(TAG, "Syncthing 条件持续不满足已达 ${decision.elapsedMs / 1000}s，开始优雅停止并退出进程")
        } else {
            policy.stopDebouncer.reset()
        }

        if (stopAndWaitInternal(context, STOP_WAIT_MS)) {
            policy.stopDebouncer.reset()
        }
    }

    private fun syncWhileShouldRunLocked(context: Context, running: Boolean, immediateProxyChange: Boolean) {
        if (policy.stopDebouncer.reset()) {
            LogManager.logInfo(TAG, "Syncthing 运行条件已恢复，取消延迟停机")
        }
        val desiredOptions = currentLaunchOptions(context)
        val snap = SyncthingRuntimeProbe.readStateJson(context)
        val runningGuiPort = snap?.optInt("guiPort", 0)?.takeIf { it > 0 }
        val runningLaunchHash =
            if (snap != null && snap.has("launchHash") && !snap.isNull("launchHash")) {
                snap.optString("launchHash", "").ifBlank { null }
            } else {
                null
            }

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
                        "检测到内置 m2m 代理变化（目标=${redactedProxy.ifEmpty { "直连" }}），防抖 ${PROXY_CHANGE_DEBOUNCE_MS / 1000}s 后复检生效",
                    )
                    // 主动排程防抖到期复检，避免干等下一轮 40s 系统大 Tick
                    policy.scheduleDebouncedSyncLocked(PROXY_CHANGE_DEBOUNCE_MS + 200L) {
                        evaluateAndSyncLocked(
                            context = context.applicationContext,
                            autoDownloadIfConfigured = false,
                            immediateProxyChange = false,
                        )
                    }
                }
                return
            }
        }

        LogManager.logInfo(
            TAG,
            "Syncthing 运行参数已变更（guiPort=${desiredOptions.guiPort}, localDiscovery=${desiredOptions.localDiscovery}, proxy=${redactedProxy.ifEmpty { "direct" }}, envCount=${desiredOptions.env.size}），重启进程生效",
        )
        if (stopAndWaitInternal(context, STOP_WAIT_MS)) {
            policy.proxyChangeDebouncer.reset()
            startInternal(context)
        } else {
            LogManager.logWarn(TAG, "Syncthing 参数变更重启前停机超时，延后至下一周期重试")
        }
    }

    private fun currentLaunchOptions(context: Context): SyncthingLaunchOptions {
        val proxyEnabled = policy.isProxyEnabled(context)
        val effectiveProxy =
            SyncthingEnvHelper.resolveEffectiveProxy(
                proxyEnabled = proxyEnabled,
                configuredProxy = currentConfig.proxy,
                m2mLocalProxyPort = M2mManager.getLocalProxyPort(),
            )
        return SyncthingLaunchOptions(
            guiPort = activeGuiPort(),
            localDiscovery = currentConfig.localDiscovery,
            proxy = effectiveProxy,
            forceDirectProxy = !proxyEnabled,
            env = currentConfig.env,
        )
    }

    private fun startInternal(context: Context) {
        val options = currentLaunchOptions(context)
        SyncthingProcessController.start(context = context, options = options)
        appliedLaunchOptions = options
    }

    private fun stopAndWaitInternal(context: Context, timeoutMs: Long): Boolean {
        val stopped = SyncthingProcessController.stopAndWait(context, activeGuiPort(), timeoutMs)
        if (stopped) {
            appliedLaunchOptions = null
        }
        return stopped
    }

    private fun isActuallyRunning(context: Context): Boolean =
        SyncthingRuntimeProbe.isCoreRunning(context, activeGuiPort())

    private fun evaluateConditions(context: Context): NetworkChecker.EnableResult {
        val whenCond = currentConfig.whenCondition?.trim()?.takeIf { it.isNotEmpty() }
        val denyCond = currentConfig.denyCondition?.trim()?.takeIf { it.isNotEmpty() }
        if (whenCond == null && denyCond == null) {
            return NetworkChecker.EnableResult(enabled = true, reason = null)
        }
        return NetworkChecker.getEnableReason(context, whenCond, denyCond)
    }
}

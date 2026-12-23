package info.loveyu.mfca.syncthing

import android.content.Context
import android.os.SystemClock
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.ui.log.UnifiedLogDataSource
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * Syncthing 插件主进程统一协调层：
 * 负责主配置同步、条件启停、插件 `.so` 安装/热更新/回滚、强停机确认以及状态查询。
 */
internal object SyncthingPluginManager {
    private const val TAG = "SYNCTHING_MGR"
    private const val PREF_NAME = "syncthing_plugin_prefs"
    private const val KEY_CONTROL_MODE = "control_mode"
    private const val STOP_WAIT_MS = 12_000L
    internal const val CONDITION_STOP_DELAY_MS = 60_000L

    private val lock = Any()
    private val stopDebouncer = SyncthingConditionStopDebouncer(CONDITION_STOP_DELAY_MS)
    private var appliedLaunchOptions: SyncthingLaunchOptions? = null

    @Volatile private var currentConfig: SyncthingConfig = SyncthingConfig()
    @Volatile private var configuredCoreUrl: String = ""
    @Volatile private var configuredDownloadProxy: String = ""

    fun activeGuiPort(): Int = currentConfig.guiPort.takeIf { it in 1024..65535 } ?: SyncthingPaths.DEFAULT_GUI_PORT

    /** 返回当前 `:syncthing` 实际监听端口（进程存活且快照有效时优先快照，否则回退配置端口）。 */
    fun runningGuiPort(context: Context): Int = SyncthingRuntimeProbe.resolveRunningGuiPort(context, activeGuiPort())

    fun activeCoreUrl(): String = configuredCoreUrl

    fun activeDownloadProxy(): String = configuredDownloadProxy

    fun getControlMode(context: Context): SyncthingControlMode {
        val raw =
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CONTROL_MODE, SyncthingControlMode.AUTO.key)
        return SyncthingControlMode.fromKey(raw)
    }

    fun setControlMode(context: Context, mode: SyncthingControlMode) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTROL_MODE, mode.key)
            .apply()
    }

    /** 同步主配置中的 `plugin.syncthingCore` 与 `syncthing` 段，并按需触发条件评估。 */
    fun syncFromAppConfig(context: Context, appConfig: AppConfig?) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            currentConfig = appConfig?.syncthing ?: SyncthingConfig()
            configuredCoreUrl = appConfig?.plugin?.syncthingCore?.trim().orEmpty()
            configuredDownloadProxy = appConfig?.plugin?.downloadProxy?.trim().orEmpty()
            evaluateAndSyncLocked(appCtx, autoDownloadIfConfigured = true)
        }
    }

    /** ForwardService 统一 Ticker 周期调用：检测条件变化并自动启停 `:syncthing`。 */
    fun onTick(context: Context) {
        synchronized(lock) {
            evaluateAndSyncLocked(context.applicationContext, autoDownloadIfConfigured = false)
        }
    }

    private fun evaluateAndSyncLocked(context: Context, autoDownloadIfConfigured: Boolean) {
        val mode = getControlMode(context)
        val condResult =
            if (mode == SyncthingControlMode.AUTO && currentConfig.enabled) {
                evaluateConditions(context)
            } else {
                null
            }
        val shouldRun =
            when (mode) {
                SyncthingControlMode.FORCE_START -> true
                SyncthingControlMode.FORCE_STOP -> false
                SyncthingControlMode.AUTO -> currentConfig.enabled && (condResult?.enabled == true)
            }

        val soFile = PluginManager.getInstalledPath(context, SyncthingPaths.PLUGIN_NAME)
        if (shouldRun && (!soFile.exists() || soFile.length() == 0L)) {
            if (autoDownloadIfConfigured && configuredCoreUrl.isNotEmpty()) {
                runCatching {
                    SyncthingProcessController.installCore(
                        context,
                        configuredCoreUrl,
                        configuredDownloadProxy.ifBlank { null },
                    )
                }.onFailure { e ->
                    LogManager.logWarn(TAG, "自动下载 syncthing 核心插件失败: ${e.message}")
                }
            }
        }

        val installed = PluginManager.isInstalled(context, SyncthingPaths.PLUGIN_NAME)
        if (!installed) {
            stopDebouncer.reset()
            if (isActuallyRunning(context)) {
                stopAndWaitInternal(context, STOP_WAIT_MS)
            }
            return
        }

        val running = isActuallyRunning(context)
        if (shouldRun) {
            if (stopDebouncer.reset()) {
                LogManager.logInfo(TAG, "Syncthing 运行条件已恢复，取消延迟停机")
            }
            val desiredOptions = currentLaunchOptions()
            val runningGuiPort = SyncthingRuntimeProbe.readStateJson(context)?.optInt("guiPort", 0)?.takeIf { it > 0 }
            if (!running) {
                startInternal(context)
            } else if (desiredOptions.requiresRestart(runningGuiPort, appliedLaunchOptions)) {
                LogManager.logInfo(
                    TAG,
                    "Syncthing 运行参数已变更（guiPort=${desiredOptions.guiPort}, localDiscovery=${desiredOptions.localDiscovery}），重启进程生效",
                )
                if (stopAndWaitInternal(context, STOP_WAIT_MS)) {
                    startInternal(context)
                } else {
                    LogManager.logWarn(TAG, "Syncthing 参数变更重启前停机超时，延后至下一周期重试")
                }
            }
            return
        }

        if (!running) {
            stopDebouncer.reset()
            return
        }

        // 仅在 AUTO 且已启用但网络/充电等条件暂不满足时启用延迟防抖，避免网络波动频繁杀进程重扫
        val isConditionTransientStop =
            mode == SyncthingControlMode.AUTO && currentConfig.enabled && condResult?.enabled == false
        if (isConditionTransientStop) {
            val decision = stopDebouncer.onConditionUnmatched(SystemClock.elapsedRealtime())
            if (!decision.shouldStop) {
                if (decision.justEntered) {
                    val reason = condResult.reason ?: "条件不满足"
                    LogManager.logInfo(
                        TAG,
                        "Syncthing 条件暂不满足（$reason），将在 ${CONDITION_STOP_DELAY_MS / 1000}s 后停止并退出进程",
                    )
                }
                return
            }
            LogManager.logInfo(
                TAG,
                "Syncthing 条件持续不满足已达 ${decision.elapsedMs / 1000}s，开始优雅停止并退出进程",
            )
        } else {
            stopDebouncer.reset()
        }

        if (stopAndWaitInternal(context, STOP_WAIT_MS)) {
            stopDebouncer.reset()
        }
    }

    /** 启动 `:syncthing` 并等待本地 REST API 就绪。 */
    fun start(context: Context, updateModeToManual: Boolean = false): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
                stopDebouncer.reset()
                if (updateModeToManual) {
                    setControlMode(appCtx, SyncthingControlMode.FORCE_START)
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
                stopDebouncer.reset()
                if (updateModeToManual) {
                    setControlMode(appCtx, SyncthingControlMode.FORCE_STOP)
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
                stopDebouncer.reset()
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
                stopDebouncer.reset()
                val wasRunning = isActuallyRunning(appCtx)
                if (wasRunning) {
                    check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "更新前停止 Syncthing 失败" }
                }
                // 确保独立进程彻底退出后再替换 .so，避免覆写已 mmap 共享库且不反向拉起新进程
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
                stopDebouncer.reset()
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
     * 防止操作进行中后台 Ticker 或外部请求并发拉起 `:syncthing` 导致 SQLite 损坏。
     */
    fun <T> withExclusiveStoppedDataOp(context: Context, block: () -> T): T {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            assertStoppedForDataOp(appCtx)
            block()
        }
    }

    /** ForwardService 主动停服时异步联动停止 `:syncthing` 并解除绑定，防止孤儿进程和 MulticastLock 残留。 */
    fun stopOnHostServiceShutdown(context: Context) {
        val appCtx = context.applicationContext
        Thread({
            synchronized(lock) {
                stopDebouncer.reset()
                if (isActuallyRunning(appCtx)) {
                    stopAndWaitInternal(appCtx, STOP_WAIT_MS)
                } else {
                    SyncthingProcessController.unbind(appCtx)
                }
            }
        }, "syncthing-host-stop").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 导出/导入/索引重置前的硬性停机确认：
     * 通过“状态快照 + 本地 GUI 端口探活 + syncthing.lock 文件锁”多重核验，
     * 任一条件表明仍在运行即抛出异常，绝不在运行中读写 SQLite 数据库。
     */
    fun assertStoppedForDataOp(context: Context) {
        SyncthingRuntimeProbe.assertStoppedForDataOp(context, activeGuiPort())
    }

    /**
     * 轻量只读运行态探测（供 1s/2s 日志轮询使用）：
     * 仅读取 `state.json` 并校验 `:syncthing` PID 存活，避免每轮解析 `config.xml`、写盘或发本地 HTTP ping。
     * 返回 `running to loaded`。
     */
    fun getLightweightRuntimeState(context: Context): Pair<Boolean, Boolean> =
        SyncthingRuntimeProbe.getLightweightRuntimeState(context)

    /** 获取完整状态快照（可选通过本地 REST API 补全设备连接数和同步目录状态）。 */
    fun getStatus(context: Context, includeRestSummary: Boolean = true): SyncthingStatus {
        val appCtx = context.applicationContext
        return SyncthingRuntimeProbe.collectStatus(
            context = appCtx,
            fallbackGuiPort = activeGuiPort(),
            controlMode = getControlMode(appCtx),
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

    private fun currentLaunchOptions(): SyncthingLaunchOptions =
        SyncthingLaunchOptions(
            guiPort = activeGuiPort(),
            localDiscovery = currentConfig.localDiscovery,
            proxy = currentConfig.proxy.trim(),
        )

    private fun startInternal(context: Context) {
        val options = currentLaunchOptions()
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

package info.loveyu.mfca.syncthing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.ui.log.UnifiedLogDataSource
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * Syncthing 插件主进程统一协调层：
 * 负责主配置同步、条件启停、插件 `.so` 安装/热更新/回滚、强停机确认以及状态查询。
 */
internal object SyncthingPluginManager {
    private const val TAG = "SYNCTHING_MGR"
    private const val PREF_NAME = "syncthing_plugin_prefs"
    private const val KEY_CONTROL_MODE = "control_mode"
    private const val START_WAIT_MS = 12_000L
    private const val STOP_WAIT_MS = 12_000L

    private val lock = Any()
    private val bindGuard = Any()
    private var serviceBound = false
    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(bindGuard) { serviceBound = false }
            }
        }

    @Volatile private var currentConfig: SyncthingConfig = SyncthingConfig()
    @Volatile private var configuredCoreUrl: String = ""
    @Volatile private var configuredDownloadProxy: String = ""

    fun activeGuiPort(): Int = currentConfig.guiPort.takeIf { it in 1024..65535 } ?: SyncthingPaths.DEFAULT_GUI_PORT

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
        currentConfig = appConfig?.syncthing ?: SyncthingConfig()
        configuredCoreUrl = appConfig?.plugin?.syncthingCore?.trim().orEmpty()
        configuredDownloadProxy = appConfig?.plugin?.downloadProxy?.trim().orEmpty()
        evaluateAndSync(appCtx, autoDownloadIfConfigured = true)
    }

    /** ForwardService 统一 Ticker 周期调用：检测条件变化并自动启停 `:syncthing`。 */
    fun onTick(context: Context) {
        evaluateAndSync(context.applicationContext, autoDownloadIfConfigured = false)
    }

    private fun evaluateAndSync(context: Context, autoDownloadIfConfigured: Boolean) {
        synchronized(lock) {
            val mode = getControlMode(context)
            val shouldRun =
                when (mode) {
                    SyncthingControlMode.FORCE_START -> true
                    SyncthingControlMode.FORCE_STOP -> false
                    SyncthingControlMode.AUTO -> {
                        if (!currentConfig.enabled) {
                            false
                        } else {
                            evaluateConditions(context).enabled
                        }
                    }
                }

            val soFile = PluginManager.getInstalledPath(context, SyncthingPaths.PLUGIN_NAME)
            if (shouldRun && (!soFile.exists() || soFile.length() == 0L)) {
                if (autoDownloadIfConfigured && configuredCoreUrl.isNotEmpty()) {
                    runCatching {
                        installCoreInternal(context, configuredCoreUrl, configuredDownloadProxy.ifBlank { null })
                    }.onFailure { e ->
                        LogManager.logWarn(TAG, "自动下载 syncthing 核心插件失败: ${e.message}")
                    }
                }
            }

            val installed = PluginManager.isInstalled(context, SyncthingPaths.PLUGIN_NAME)
            if (!installed) {
                if (isActuallyRunning(context)) {
                    stopAndWaitInternal(context, STOP_WAIT_MS)
                }
                return
            }

            val running = isActuallyRunning(context)
            if (shouldRun && !running) {
                startInternal(context)
            } else if (!shouldRun && running) {
                stopAndWaitInternal(context, STOP_WAIT_MS)
            }
        }
    }

    /** 启动 `:syncthing` 并等待本地 REST API 就绪。 */
    fun start(context: Context, updateModeToManual: Boolean = false): Result<SyncthingStatus> =
        runCatching {
            val appCtx = context.applicationContext
            synchronized(lock) {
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
                val wasRunning = isActuallyRunning(appCtx)
                if (wasRunning) {
                    check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "更新前停止 Syncthing 失败" }
                }
                // 结束独立进程以确保重新 dlopen 加载新版 .so
                killIsolatedProcess(appCtx)
                Thread.sleep(200)

                installCoreInternal(appCtx, trimmed, proxyAddress)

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
                val wasRunning = isActuallyRunning(appCtx)
                if (wasRunning) {
                    check(stopAndWaitInternal(appCtx, STOP_WAIT_MS)) { "回滚前停止 Syncthing 失败" }
                }
                killIsolatedProcess(appCtx)
                Thread.sleep(200)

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
                if (isActuallyRunning(appCtx)) {
                    stopAndWaitInternal(appCtx, STOP_WAIT_MS)
                } else {
                    unbindIsolatedService(appCtx)
                }
            }
        }, "syncthing-host-stop").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 导出/导入/索引重置前的硬性停机确认：
     * 通过“状态快照 + 进程存活 + 本地 GUI 端口探活 + syncthing.lock 文件锁”多重核验，
     * 任一条件表明仍在运行即抛出异常，绝不在运行中读写 SQLite 数据库。
     */
    fun assertStoppedForDataOp(context: Context) {
        val appCtx = context.applicationContext
        val snapshot = SyncthingRuntimeProbe.readStateJson(appCtx)
        val pid = snapshot?.optInt("pid", 0) ?: 0
        val guiPort = snapshot?.optInt("guiPort", activeGuiPort())?.takeIf { it in 1024..65535 } ?: activeGuiPort()
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(appCtx)

        if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
            throw IllegalStateException("检测到 Syncthing 仍在监听 127.0.0.1:$guiPort，请先停止服务后再执行数据操作")
        }

        val lockFile = SyncthingPaths.lockFile(appCtx)
        if (SyncthingRuntimeProbe.isFileLockHeld(lockFile)) {
            throw IllegalStateException("Syncthing 数据目录文件锁仍被占用（pid=$pid），请确认服务已完全停止")
        }
    }

    /**
     * 轻量只读运行态探测（供 1s/2s 日志轮询使用）：
     * 仅读取 `state.json` 并校验 `:syncthing` PID 存活，避免每轮解析 `config.xml`、写盘或发本地 HTTP ping。
     * 返回 `running to loaded`。
     */
    fun getLightweightRuntimeState(context: Context): Pair<Boolean, Boolean> {
        val appCtx = context.applicationContext
        val snapshot = SyncthingRuntimeProbe.readStateJson(appCtx) ?: return false to false
        val pid = snapshot.optInt("pid", 0)
        val pidAlive = pid > 0 && SyncthingRuntimeProbe.isProcessAlive(pid, appCtx.packageName)
        val loaded = snapshot.optBoolean("loaded", false) && pidAlive
        val running = snapshot.optBoolean("running", false) && pidAlive
        return running to loaded
    }

    /** 获取完整状态快照（可选通过本地 REST API 补全设备连接数和同步目录状态）。 */
    fun getStatus(context: Context, includeRestSummary: Boolean = true): SyncthingStatus {
        val appCtx = context.applicationContext
        val soFile = PluginManager.getInstalledPath(appCtx, SyncthingPaths.PLUGIN_NAME)
        val installed = soFile.exists() && soFile.length() > 0L
        val snapshot = SyncthingRuntimeProbe.readStateJson(appCtx)
        val pid = snapshot?.optInt("pid", 0) ?: 0
        val pidAlive = pid > 0 && SyncthingRuntimeProbe.isProcessAlive(pid, appCtx.packageName)
        val guiPort = snapshot?.optInt("guiPort", activeGuiPort())?.takeIf { it in 1024..65535 } ?: activeGuiPort()
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(appCtx)

        val restAlive = SyncthingRestClient.isAlive(guiPort, apiKey)
        val running = restAlive && (pidAlive || SyncthingRuntimeProbe.isFileLockHeld(SyncthingPaths.lockFile(appCtx)))
        val runningFromSnapshot = (snapshot?.optBoolean("running", false) == true) && pidAlive

        val cond = evaluateConditions(appCtx)
        var deviceId = snapshot?.optString("deviceId")?.takeIf { it.isNotBlank() && it != "null" }
        var connected = 0
        var totalDevices = 0
        var folders = emptyList<SyncthingFolderSummary>()

        if (running && includeRestSummary) {
            if (deviceId.isNullOrBlank()) {
                deviceId = SyncthingRestClient.fetchDeviceId(guiPort, apiKey)
            }
            val counts = SyncthingRestClient.fetchConnectionCounts(guiPort, apiKey)
            connected = counts.first
            totalDevices = counts.second
            folders = SyncthingRestClient.fetchFolderSummaries(guiPort, apiKey)
        }

        val error =
            snapshot?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
                ?: if (runningFromSnapshot && !restAlive) "进程存活但本地 Web GUI 未就绪" else null

        return SyncthingStatus(
            installed = installed,
            hasBackupSo = PluginManager.hasBackup(appCtx, SyncthingPaths.PLUGIN_NAME),
            loaded = (snapshot?.optBoolean("loaded", false) == true) && pidAlive,
            running = running,
            pid = if (pidAlive) pid else 0,
            version = snapshot?.optString("version")?.takeIf { it.isNotBlank() && it != "null" },
            deviceId = deviceId,
            guiPort = guiPort,
            guiUrl = "http://127.0.0.1:$guiPort",
            soPath = soFile.absolutePath,
            soSizeBytes = if (installed) soFile.length() else 0L,
            homeDir = SyncthingPaths.homeDir(appCtx).absolutePath,
            logFile = SyncthingPaths.logFile(appCtx).absolutePath,
            controlMode = getControlMode(appCtx),
            conditionMatched = cond.enabled,
            conditionReason = cond.reason,
            connectedDevices = connected,
            totalDevices = totalDevices,
            folders = folders,
            error = error,
            updatedAtMs = snapshot?.optLong("updatedAtMs", 0L) ?: 0L,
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

    private fun startInternal(context: Context) {
        val guiPort = activeGuiPort()
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val startMs = System.currentTimeMillis()
        val intent =
            Intent(context, SyncthingPluginService::class.java).apply {
                action = SyncthingPluginService.ACTION_START
                putExtra(SyncthingPluginService.EXTRA_GUI_PORT, guiPort)
                putExtra(SyncthingPluginService.EXTRA_LOCAL_DISCOVERY, currentConfig.localDiscovery)
                putExtra(SyncthingPluginService.EXTRA_PROXY, currentConfig.proxy)
            }
        // 先绑定服务以继承宿主前台优先级并绕开 Android 8+ 后台 startService 限制
        bindIsolatedService(context, intent)
        // 已绑定时再发一次 startService 以传递最新的 guiPort/proxy 等参数；若后台受限被拒由 onBind 启动链路兜底
        runCatching { context.startService(intent) }.onFailure { e ->
            LogManager.logDebug(TAG, "startService 降级走已绑定通道: ${e.message}")
        }

        val deadline = startMs + START_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
                return
            }
            val snap = SyncthingRuntimeProbe.readStateJson(context)
            val err = snap?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
            if (err != null && snap.optBoolean("running", false).not() && snap.optLong("updatedAtMs", 0L) >= startMs) {
                throw IllegalStateException(err)
            }
            Thread.sleep(150)
        }
        val lastErr = SyncthingRuntimeProbe.readStateJson(context)?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
        throw IllegalStateException(
            if (lastErr != null) "Syncthing 启动超时: $lastErr"
            else "等待 Syncthing 本地服务就绪超时（${START_WAIT_MS}ms，端口 $guiPort）",
        )
    }

    private fun stopAndWaitInternal(context: Context, timeoutMs: Long): Boolean {
        val guiPort = activeGuiPort()
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)

        // 先通过 REST API + ACTION_STOP 双路径触发优雅停机（确保后台 startService 受限时 REST 仍能优雅关停 SQLite）
        if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
            runCatching { SyncthingRestClient.requestShutdown(guiPort, apiKey) }
        }
        runCatching {
            context.startService(
                Intent(context, SyncthingPluginService::class.java).apply {
                    action = SyncthingPluginService.ACTION_STOP
                },
            )
        }
        // 解绑并调用受全场景允许的 stopService，确保服务可正常走完生命周期
        unbindIsolatedService(context)
        runCatching { context.stopService(Intent(context, SyncthingPluginService::class.java)) }

        val deadline = System.currentTimeMillis() + timeoutMs
        var stopped = false
        while (System.currentTimeMillis() < deadline) {
            if (!SyncthingRuntimeProbe.isCoreRunning(context, guiPort)) {
                stopped = true
                break
            }
            Thread.sleep(150)
        }
        if (!stopped) {
            stopped = !SyncthingRuntimeProbe.isCoreRunning(context, guiPort)
        }
        if (stopped) {
            SyncthingRuntimeProbe.markStateStopped(context)
        }
        return stopped
    }

    private fun bindIsolatedService(context: Context, intent: Intent) {
        synchronized(bindGuard) {
            if (serviceBound) return
            runCatching {
                val ok = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
                serviceBound = ok
            }.onFailure { e ->
                LogManager.logWarn(TAG, "bindService(:syncthing) 失败: ${e.message}")
            }
        }
    }

    private fun unbindIsolatedService(context: Context) {
        synchronized(bindGuard) {
            if (!serviceBound) return
            serviceBound = false
            runCatching { context.unbindService(serviceConnection) }
        }
    }

    private fun killIsolatedProcess(context: Context) {
        unbindIsolatedService(context)
        runCatching {
            context.startService(
                Intent(context, SyncthingPluginService::class.java).apply {
                    action = SyncthingPluginService.ACTION_RESTART_KILL
                },
            )
        }
    }

    private fun installCoreInternal(context: Context, source: String, proxyAddress: String?) {
        val isHttp =
            source.startsWith("http://", ignoreCase = true) ||
                source.startsWith("https://", ignoreCase = true)
        if (isHttp) {
            PluginManager.installFromUrl(
                context,
                SyncthingPaths.PLUGIN_NAME,
                source,
                proxyAddress = proxyAddress,
                forceRedownload = true,
            )
            return
        }
        val localFile = StoragePathResolver.resolveFile(context, source, allowRawPath = true)
        require(localFile.exists() && localFile.isFile) { "本地插件文件不存在: ${localFile.absolutePath}" }
        val lower = localFile.name.lowercase()
        if (lower.endsWith(".gz") || lower.endsWith(".gzip")) {
            java.util.zip.GZIPInputStream(localFile.inputStream().buffered()).use { gis ->
                PluginManager.installFromStream(context, SyncthingPaths.PLUGIN_NAME, gis)
            }
        } else {
            PluginManager.installFromFile(context, SyncthingPaths.PLUGIN_NAME, localFile, source)
        }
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

package info.loveyu.mfca.syncthing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.StoragePathResolver
import java.util.zip.GZIPInputStream
import org.json.JSONObject

/**
 * `:syncthing` 独立进程底层控制器：
 * 负责服务绑定/启动就绪等待、优雅停机与进程退出回收、强制结束残留进程以及 `.so` 核心插件安装。
 */
internal object SyncthingProcessController {
    private const val TAG = "SYNCTHING_PROC"
    private const val START_WAIT_MS = 12_000L
    private const val START_FAIL_STOP_WAIT_MS = 6_000L
    private const val PROCESS_EXIT_WAIT_MS = 2_000L

    private val bindGuard = Any()
    private var serviceBound = false
    private var boundContext: Context? = null

    /** `:syncthing` 独立进程异常断连回调（由协调层订阅以推送运行态刷新信号）。 */
    @Volatile var onUnexpectedDisconnect: (() -> Unit)? = null

    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

            override fun onServiceDisconnected(name: ComponentName?) {
                // BIND_AUTO_CREATE 在远端崩溃后 AMS 仍会维持绑定并尝试重建，显式解绑以交还主进程条件控制
                if (unbindIfBound()) onUnexpectedDisconnect?.invoke()
            }

            override fun onBindingDied(name: ComponentName?) {
                if (unbindIfBound()) onUnexpectedDisconnect?.invoke()
            }

            override fun onNullBinding(name: ComponentName?) {
                if (unbindIfBound()) onUnexpectedDisconnect?.invoke()
            }
        }

    /** 拉起 `:syncthing` 服务并同步等待本地 REST API 就绪；失败或超时时立即解绑停服，避免残留进程阻塞后续重试。 */
    fun start(
        context: Context,
        options: SyncthingLaunchOptions,
    ) {
        val guiPort = options.guiPort
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val startWallMs = System.currentTimeMillis()
        val startMonoMs = MonotonicClock.elapsedRealtimeMs()
        val intent =
            Intent(context, SyncthingPluginService::class.java).apply {
                action = SyncthingPluginService.ACTION_START
                putExtra(SyncthingPluginService.EXTRA_GUI_PORT, guiPort)
                putExtra(SyncthingPluginService.EXTRA_API_KEY, apiKey)
                putExtra(SyncthingPluginService.EXTRA_LOCAL_DISCOVERY, options.localDiscovery)
                putExtra(SyncthingPluginService.EXTRA_PROXY, options.proxy)
                putExtra(SyncthingPluginService.EXTRA_FORCE_DIRECT_PROXY, options.forceDirectProxy)
                putExtra(SyncthingPluginService.EXTRA_ENV_JSON, JSONObject(options.env).toString())
            }
        try {
            // 若旧进程已异常退出但主线程尚未收到 onServiceDisconnected，先解绑清理残留 serviceBound 标志
            if (!SyncthingRuntimeProbe.isCoreRunning(context, guiPort)) {
                unbind(context)
            }
            // 先绑定服务以继承宿主前台优先级并绕开 Android 8+ 后台 startService 限制
            bind(context, intent)
            // 已绑定时再发一次 startService 以传递最新的 guiPort/proxy 等参数；若后台受限被拒由 onBind 启动链路兜底
            runCatching { context.startService(intent) }.onFailure { e ->
                LogManager.logDebug(TAG, "startService 降级走已绑定通道: ${e.message}")
            }

            val deadline = startMonoMs + START_WAIT_MS
            while (MonotonicClock.elapsedRealtimeMs() < deadline) {
                if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
                    return
                }
                val snap = SyncthingRuntimeProbe.readStateJson(context)
                val err = snap?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
                if (err != null && snap.optBoolean("running", false).not() && snap.optLong("updatedAtMs", 0L) >= startWallMs) {
                    throw IllegalStateException(err)
                }
                Thread.sleep(150)
            }
            val lastErr = SyncthingRuntimeProbe.readStateJson(context)?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
            throw IllegalStateException(
                if (lastErr != null) "Syncthing 启动超时: $lastErr"
                else "等待 Syncthing 本地服务就绪超时（${START_WAIT_MS}ms，端口 $guiPort）",
            )
        } catch (t: Throwable) {
            // 清理失败绑定与残留服务；若慢启动恰在超时边界已持锁/就绪则走优雅停机，避免强杀或残留进程阻塞重试
            unbind(context)
            runCatching { context.stopService(Intent(context, SyncthingPluginService::class.java)) }
            if (SyncthingRuntimeProbe.isCoreRunning(context, guiPort)) {
                stopAndWait(context, guiPort, START_FAIL_STOP_WAIT_MS)
            } else {
                ensureProcessExited(context, guiPort)
            }
            throw t
        }
    }

    /** 触发优雅停机并等待核心释放文件锁，随后等待 `:syncthing` 独立进程彻底退出以释放内存。 */
    fun stopAndWait(
        context: Context,
        fallbackGuiPort: Int,
        timeoutMs: Long,
    ): Boolean {
        val snap = SyncthingRuntimeProbe.readStateJson(context)
        val runningGuiPort = snap?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
        val oldPid = snap?.optInt("pid", 0) ?: 0
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val restAlive = SyncthingRestClient.isAlive(runningGuiPort, apiKey)
        val pidAlive = oldPid > 0 && SyncthingRuntimeProbe.isProcessAlive(oldPid, context.packageName)
        val lockHeld = SyncthingRuntimeProbe.isFileLockHeld(SyncthingPaths.lockFile(context))

        // 优先使用快照中实际监听的 guiPort 发起 REST shutdown（防止热改 guiPort 后停机端口错位）
        if (restAlive) {
            runCatching { SyncthingRestClient.requestShutdown(runningGuiPort, apiKey) }
        }
        // 仅在进程或核心确实存活时才投递 ACTION_STOP，避免已停机状态下反向拉起空进程与紧接 restart() 竞态
        if (pidAlive || restAlive || lockHeld) {
            runCatching {
                context.startService(
                    Intent(context, SyncthingPluginService::class.java).apply {
                        action = SyncthingPluginService.ACTION_STOP
                    },
                )
            }
        }
        // 解绑并调用受全场景允许的 stopService，确保服务可正常走完生命周期
        unbind(context)
        runCatching { context.stopService(Intent(context, SyncthingPluginService::class.java)) }

        val deadline = MonotonicClock.elapsedRealtimeMs() + timeoutMs
        var stopped = false
        while (MonotonicClock.elapsedRealtimeMs() < deadline) {
            if (!SyncthingRuntimeProbe.isCoreRunning(context, runningGuiPort)) {
                stopped = true
                break
            }
            Thread.sleep(150)
        }
        if (!stopped) {
            stopped = !SyncthingRuntimeProbe.isCoreRunning(context, runningGuiPort)
        }
        if (stopped) {
            waitForProcessExit(context, runningGuiPort, oldPid)
            SyncthingRuntimeProbe.markStateStopped(context)
        }
        return stopped
    }

    /** 解除与 `:syncthing` 服务的绑定。 */
    fun unbind(context: Context) {
        synchronized(bindGuard) {
            if (!serviceBound) return
            serviceBound = false
            val targetCtx = boundContext ?: context.applicationContext
            boundContext = null
            runCatching { targetCtx.unbindService(serviceConnection) }
        }
    }

    /**
     * 确保 `:syncthing` 独立进程已彻底退出（供 `.so` 热更新/回滚或启动失败清理使用）：
     * 若进程已退出则直接返回，不再反向拉起新进程；若仍驻留则解绑、停服并等待其退出。
     */
    fun ensureProcessExited(context: Context, fallbackGuiPort: Int) {
        unbind(context)
        val snap = SyncthingRuntimeProbe.readStateJson(context)
        val pid = snap?.optInt("pid", 0) ?: 0
        if (pid <= 0 || !SyncthingRuntimeProbe.isProcessAlive(pid, context.packageName)) {
            return
        }
        val runningGuiPort = snap?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
        runCatching { context.stopService(Intent(context, SyncthingPluginService::class.java)) }
        waitForProcessExit(context, runningGuiPort, pid)
    }

    /** 从远程 URL 或本地文件（支持 `.gz`）安装或更新 `libsyncthing_plugin.so`。 */
    fun installCore(
        context: Context,
        source: String,
        proxyAddress: String?,
    ) {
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
            GZIPInputStream(localFile.inputStream().buffered()).use { gis ->
                PluginManager.installFromStream(context, SyncthingPaths.PLUGIN_NAME, gis)
            }
        } else {
            PluginManager.installFromFile(context, SyncthingPaths.PLUGIN_NAME, localFile, source)
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private fun unbindIfBound(): Boolean {
        synchronized(bindGuard) {
            if (!serviceBound && boundContext == null) return false
            serviceBound = false
            val ctx = boundContext
            boundContext = null
            // 必须在 bindGuard 内完成 unbindService，防止与并发 bind() 复用单例 serviceConnection 产生 TOCTOU 误解绑
            if (ctx != null) {
                runCatching { ctx.unbindService(serviceConnection) }
            }
            return true
        }
    }

    private fun bind(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        synchronized(bindGuard) {
            if (serviceBound) return
            runCatching {
                val ok = appCtx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
                if (ok) {
                    serviceBound = true
                    boundContext = appCtx
                } else {
                    // Android 规范：bindService 返回 false 仍需 unbind 释放客户端侧记录
                    runCatching { appCtx.unbindService(serviceConnection) }
                }
            }.onFailure { e ->
                LogManager.logWarn(TAG, "bindService(:syncthing) 失败: ${e.message}")
            }
        }
    }

    /**
     * 核心停机并释放文件锁后，等待 `:syncthing` 独立进程完成自退出；
     * 若短时间内仍驻留，二次核验 PID 身份且核心已停后兜底退出，避免 Go c-shared 内存滞留与重启命中将死进程的竞态。
     */
    private fun waitForProcessExit(context: Context, guiPort: Int, pid: Int) {
        if (pid <= 0) return
        val pkg = context.packageName
        val exitDeadline = MonotonicClock.elapsedRealtimeMs() + PROCESS_EXIT_WAIT_MS
        while (MonotonicClock.elapsedRealtimeMs() < exitDeadline) {
            if (!SyncthingRuntimeProbe.isProcessAlive(pid, pkg)) return
            Thread.sleep(100)
        }
        val snapRunning = SyncthingRuntimeProbe.readStateJson(context)?.optBoolean("running", false) == true
        if (SyncthingRuntimeProbe.isProcessAlive(pid, pkg) && !snapRunning && !SyncthingRuntimeProbe.isCoreRunning(context, guiPort)) {
            LogManager.logInfo(TAG, "Syncthing 核心已停机，兜底结束残留进程 pid=$pid 以释放内存")
            runCatching { Process.killProcess(pid) }
            val killDeadline = MonotonicClock.elapsedRealtimeMs() + 1_000L
            while (MonotonicClock.elapsedRealtimeMs() < killDeadline) {
                if (!SyncthingRuntimeProbe.isProcessAlive(pid, pkg)) return
                Thread.sleep(50)
            }
        }
    }
}

/** 启动 `:syncthing` 所需的运行参数快照，用于判定热更新是否需要重启进程。 */
internal data class SyncthingLaunchOptions(
    val guiPort: Int,
    val localDiscovery: Boolean,
    val proxy: String,
    val forceDirectProxy: Boolean = false,
    val env: Map<String, String> = emptyMap(),
) {
    fun launchHash(): String =
        SyncthingEnvHelper.computeLaunchHash(
            guiPort = guiPort,
            localDiscovery = localDiscovery,
            proxy = proxy,
            forceDirectProxy = forceDirectProxy,
            customEnv = env,
        )

    fun requiresRestart(
        runningGuiPort: Int?,
        applied: SyncthingLaunchOptions?,
        runningLaunchHash: String? = null,
    ): Boolean {
        if (applied != null && applied != this) return true
        if (runningGuiPort != null && runningGuiPort in 1024..65535 && runningGuiPort != guiPort) return true
        if (!runningLaunchHash.isNullOrBlank() && runningLaunchHash != launchHash()) return true
        return false
    }

    /** 判断本次变更是否仅涉及代理地址变化（用于对动态 m2m 代理短暂波动做防抖）。 */
    fun isProxyOnlyChangeFrom(applied: SyncthingLaunchOptions?, runningGuiPort: Int?): Boolean {
        if (applied == null) return false
        if (runningGuiPort != null && runningGuiPort in 1024..65535 && runningGuiPort != guiPort) return false
        return applied.guiPort == guiPort &&
            applied.localDiscovery == localDiscovery &&
            applied.forceDirectProxy == forceDirectProxy &&
            applied.env == env &&
            applied.proxy != proxy
    }
}

/**
 * 条件不满足时的延迟停机防抖状态机：
 * 网络波动期间持续不满足达到 [delayMs] 才允许停机退出进程，期间条件恢复则立即取消。
 */
internal class SyncthingConditionStopDebouncer(
    private val delayMs: Long = SyncthingPluginManager.CONDITION_STOP_DELAY_MS,
) {
    private var unmatchedSinceMs: Long = 0L

    /** 重置观察计时，返回重置前是否正处于延迟观察期。 */
    fun reset(): Boolean {
        val wasPending = unmatchedSinceMs > 0L
        unmatchedSinceMs = 0L
        return wasPending
    }

    /** 在「服务运行中且条件不满足」时调用，判断是否已持续不满足达到 [delayMs]。 */
    fun onConditionUnmatched(nowMs: Long): Decision {
        if (unmatchedSinceMs <= 0L) {
            unmatchedSinceMs = nowMs
            return Decision(shouldStop = false, justEntered = true, elapsedMs = 0L)
        }
        val elapsed = (nowMs - unmatchedSinceMs).coerceAtLeast(0L)
        if (elapsed >= delayMs) {
            // 保留 unmatchedSinceMs，直到外部确认停机成功后再调用 reset()，避免停机超时后重新空等一整轮
            return Decision(shouldStop = true, justEntered = false, elapsedMs = elapsed)
        }
        return Decision(shouldStop = false, justEntered = false, elapsedMs = elapsed)
    }

    data class Decision(
        val shouldStop: Boolean,
        val justEntered: Boolean,
        val elapsedMs: Long,
    )
}

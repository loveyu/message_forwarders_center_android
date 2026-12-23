package info.loveyu.mfca.syncthing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import java.util.zip.GZIPInputStream

/**
 * `:syncthing` 独立进程底层控制器：
 * 负责服务绑定/启动就绪等待、优雅停机与进程退出回收、强制结束残留进程以及 `.so` 核心插件安装。
 */
internal object SyncthingProcessController {
    private const val TAG = "SYNCTHING_PROC"
    private const val START_WAIT_MS = 12_000L
    private const val PROCESS_EXIT_WAIT_MS = 2_000L

    private val bindGuard = Any()
    private var serviceBound = false
    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(bindGuard) { serviceBound = false }
            }
        }

    /** 拉起 `:syncthing` 服务并同步等待本地 REST API 就绪。 */
    fun start(
        context: Context,
        guiPort: Int,
        localDiscovery: Boolean,
        proxy: String,
    ) {
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val startMs = System.currentTimeMillis()
        val intent =
            Intent(context, SyncthingPluginService::class.java).apply {
                action = SyncthingPluginService.ACTION_START
                putExtra(SyncthingPluginService.EXTRA_GUI_PORT, guiPort)
                putExtra(SyncthingPluginService.EXTRA_LOCAL_DISCOVERY, localDiscovery)
                putExtra(SyncthingPluginService.EXTRA_PROXY, proxy)
            }
        // 先绑定服务以继承宿主前台优先级并绕开 Android 8+ 后台 startService 限制
        bind(context, intent)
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

    /** 触发优雅停机并等待核心释放文件锁，随后等待 `:syncthing` 独立进程彻底退出以释放内存。 */
    fun stopAndWait(
        context: Context,
        guiPort: Int,
        timeoutMs: Long,
    ): Boolean {
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        val oldPid = SyncthingRuntimeProbe.readStateJson(context)?.optInt("pid", 0) ?: 0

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
        unbind(context)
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
            waitForProcessExit(context, guiPort, oldPid)
            SyncthingRuntimeProbe.markStateStopped(context)
        }
        return stopped
    }

    /** 解除与 `:syncthing` 服务的绑定。 */
    fun unbind(context: Context) {
        synchronized(bindGuard) {
            if (!serviceBound) return
            serviceBound = false
            runCatching { context.unbindService(serviceConnection) }
        }
    }

    /** 触发独立进程终止（供热更新/回滚前确保旧 `.so` 彻底卸载）。 */
    fun killIsolatedProcess(context: Context) {
        unbind(context)
        runCatching {
            context.startService(
                Intent(context, SyncthingPluginService::class.java).apply {
                    action = SyncthingPluginService.ACTION_RESTART_KILL
                },
            )
        }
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

    private fun bind(context: Context, intent: Intent) {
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

    /**
     * 核心停机并释放文件锁后，等待 `:syncthing` 独立进程完成自退出；
     * 若短时间内仍驻留，二次核验 PID 身份且核心已停后兜底退出，避免 Go c-shared 内存滞留与重启命中将死进程的竞态。
     */
    private fun waitForProcessExit(context: Context, guiPort: Int, pid: Int) {
        if (pid <= 0) return
        val pkg = context.packageName
        val exitDeadline = System.currentTimeMillis() + PROCESS_EXIT_WAIT_MS
        while (System.currentTimeMillis() < exitDeadline) {
            if (!SyncthingRuntimeProbe.isProcessAlive(pid, pkg)) return
            Thread.sleep(100)
        }
        if (SyncthingRuntimeProbe.isProcessAlive(pid, pkg) && !SyncthingRuntimeProbe.isCoreRunning(context, guiPort)) {
            LogManager.logInfo(TAG, "Syncthing 核心已停机，兜底结束残留进程 pid=$pid 以释放内存")
            runCatching { Process.killProcess(pid) }
            val killDeadline = System.currentTimeMillis() + 1_000L
            while (System.currentTimeMillis() < killDeadline) {
                if (!SyncthingRuntimeProbe.isProcessAlive(pid, pkg)) return
                Thread.sleep(50)
            }
        }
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
            unmatchedSinceMs = 0L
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

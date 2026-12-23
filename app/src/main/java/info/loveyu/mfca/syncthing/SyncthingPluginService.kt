package info.loveyu.mfca.syncthing

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.plugin.SyncthingPluginCore
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * 独立进程 `:syncthing` 承载 `libsyncthing_plugin.so`（Syncthing Go c-shared 运行时）。
 *
 * 与主进程中的 `libm2m_plugin.so`（mihomo Go 运行时）以及 `:cli` 彻底进程隔离，
 * 避免同一进程内加载多个 Go runtime 引发信号处理器冲突（SIGSEGV），
 * 同时提供故障隔离与进程级插件热更新。
 */
internal class SyncthingPluginService : Service() {
    companion object {
        private const val TAG = "SYNCTHING_SVC"
        const val ACTION_START = "info.loveyu.mfca.syncthing.START"
        const val ACTION_STOP = "info.loveyu.mfca.syncthing.STOP"

        const val EXTRA_GUI_PORT = "gui_port"
        const val EXTRA_LOCAL_DISCOVERY = "local_discovery"
        const val EXTRA_PROXY = "proxy"

        private val lock = Any()
        private val core = SyncthingPluginCore()
        private val startSeq = AtomicLong(0L)
        private val worker =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "syncthing-service-worker").apply { isDaemon = true }
            }

        @Volatile private var multicastLock: WifiManager.MulticastLock? = null
        @Volatile private var activeGuiPort: Int = SyncthingPaths.DEFAULT_GUI_PORT
        @Volatile private var lastError: String? = null
    }

    private val localBinder = Binder()

    override fun onBind(intent: Intent?): IBinder {
        // 绑定即可同步触发启动，既绕过 Android 8+ 后台 startService 限制，又继承宿主前台服务保活优先级
        if (intent?.action == ACTION_START) {
            dispatchStart(intent)
        }
        return localBinder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> dispatchStart(intent)
            ACTION_STOP -> {
                val expectedSeq = startSeq.get()
                worker.execute { stopPluginAndExitProcess(expectedSeq, clearLastError = true) }
            }
            // 显式拒绝 null Intent（系统重建）或未知 action，避免绕过主进程条件与控制模式擅自拉起
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun dispatchStart(intent: Intent?) {
        val guiPort =
            intent?.getIntExtra(EXTRA_GUI_PORT, SyncthingPaths.DEFAULT_GUI_PORT)
                ?.takeIf { it in 1024..65535 }
                ?: SyncthingPaths.DEFAULT_GUI_PORT
        val localDiscovery = intent?.getBooleanExtra(EXTRA_LOCAL_DISCOVERY, true) ?: true
        val proxy = intent?.getStringExtra(EXTRA_PROXY).orEmpty().trim()
        startSeq.incrementAndGet()
        worker.execute { startPlugin(guiPort, localDiscovery, proxy) }
    }

    override fun onDestroy() {
        releaseMulticastLock()
        val expectedSeq = startSeq.get()
        // 避免在主线程阻塞等待 SQLite 关闭触发 ANR；确保在串行 worker 中优雅停机后退出独立进程释放内存
        worker.execute { stopPluginAndExitProcess(expectedSeq, clearLastError = false) }
        super.onDestroy()
    }

    private fun startPlugin(guiPort: Int, localDiscovery: Boolean, proxy: String) {
        synchronized(lock) {
            val appCtx = applicationContext
            val soFile = PluginManager.getInstalledPath(appCtx, SyncthingPaths.PLUGIN_NAME)
            if (!soFile.exists() || soFile.length() == 0L) {
                lastError = "未安装 libsyncthing_plugin.so"
                writeState(running = false, guiPort = guiPort, error = lastError)
                return
            }

            if (core.isRunning() && activeGuiPort == guiPort) {
                lastError = null
                writeState(running = true, guiPort = guiPort, error = null)
                return
            }
            if (core.isRunning() && activeGuiPort != guiPort) {
                stopPluginLocked(clearLastError = true)
            }

            // 在耗时 dlopen/启动前先落盘本进程 PID，确保主进程启动超时或清理路径能准确识别并回收本进程
            activeGuiPort = guiPort
            lastError = null
            writeState(running = false, guiPort = guiPort, error = null)

            try {
                if (!core.isLoaded()) {
                    core.load(soFile.absolutePath)
                }

                val homeDir = SyncthingPaths.homeDir(appCtx)
                val sqliteTmp = SyncthingPaths.sqliteTmpDir(appCtx)
                val logFile = SyncthingPaths.logFile(appCtx)
                val apiKey = SyncthingConfigHelper.getOrCreateApiKey(appCtx)

                // Android 11+ 本地发现需要持有 MulticastLock
                val configFile = File(homeDir, "config.xml")
                val needMulticast =
                    localDiscovery && SyncthingConfigHelper.isLocalDiscoveryEnabled(configFile, fallback = true)
                updateMulticastLock(appCtx, needMulticast)

                val env =
                    JSONObject().apply {
                        put("SQLITE_TMPDIR", sqliteTmp.absolutePath)
                        put("STVERSIONEXTRA", "FlowGate")
                        // Go 插件侧在 applyEnv() 中通过 runtime/debug 显式应用 GOGC / GOMEMLIMIT
                        put("GOGC", "50")
                        put("GOMEMLIMIT", "48MiB")
                        resolveGatewayIpv4(appCtx)?.let { put("FALLBACK_NET_GATEWAY_IPV4", it) }
                        if (proxy.isNotEmpty()) {
                            put("all_proxy", proxy)
                            if (proxy.startsWith("http://", ignoreCase = true) ||
                                proxy.startsWith("https://", ignoreCase = true)
                            ) {
                                put("http_proxy", proxy)
                                put("https_proxy", proxy)
                            }
                        } else {
                            put("all_proxy", "")
                            put("http_proxy", "")
                            put("https_proxy", "")
                        }
                    }

                val startConfig =
                    JSONObject().apply {
                        put("homeDir", homeDir.absolutePath)
                        put("userHomeDir", SyncthingPaths.userHomePath())
                        put("guiAddress", "127.0.0.1:$guiPort")
                        put("apiKey", apiKey)
                        put("logFile", logFile.absolutePath)
                        put("forceLocalHttp", true)
                        put("clearGuiCredential", true)
                        put("enforceAndroidOpts", true)
                        put("env", env)
                    }

                val rc = core.start(listOf(startConfig.toString()), logFile.absolutePath)
                if (rc != 0) {
                    val detail = core.lastError() ?: "code=$rc"
                    throw IllegalStateException("Syncthing 启动失败: $detail")
                }

                activeGuiPort = guiPort
                lastError = null
                writeState(running = true, guiPort = guiPort, error = null)
                Log.i(
                    TAG,
                    ":syncthing 已启动: pid=${Process.myPid()}, version=${core.version()}, gui=127.0.0.1:$guiPort",
                )
            } catch (t: Throwable) {
                releaseMulticastLock()
                val err = t.message ?: t::class.java.simpleName
                lastError = err
                writeState(running = false, guiPort = guiPort, error = err)
                Log.e(TAG, ":syncthing 启动失败: $err")
            }
        }
    }

    /** 优雅停机并退出 `:syncthing` 独立进程；若期间已收到新启动代次则放弃退出，防止陈旧停机误杀新启动。 */
    private fun stopPluginAndExitProcess(expectedSeq: Long, clearLastError: Boolean) {
        synchronized(lock) {
            if (startSeq.get() != expectedSeq) {
                Log.i(TAG, ":syncthing 忽略过期停机任务 (expectedSeq=$expectedSeq, currentSeq=${startSeq.get()})")
                return
            }
            stopPluginLocked(clearLastError = clearLastError)
            stopSelf()
            Log.i(TAG, ":syncthing 退出独立进程以释放内存 (pid=${Process.myPid()})")
            Process.killProcess(Process.myPid())
        }
    }

    private fun stopPluginLocked(clearLastError: Boolean) {
        val wasRunning = core.isRunning()
        try {
            if (wasRunning) {
                core.stop()
            }
        } finally {
            releaseMulticastLock()
            if (clearLastError || wasRunning) {
                lastError = null
            }
            writeState(running = false, guiPort = activeGuiPort, error = lastError)
            Log.i(TAG, ":syncthing 已优雅停止 (pid=${Process.myPid()})")
        }
    }

    private fun updateMulticastLock(context: Context, acquire: Boolean) {
        if (!acquire) {
            releaseMulticastLock()
            return
        }
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val ml = wifi.createMulticastLock("flowgate:syncthing-discovery")
            ml.setReferenceCounted(false)
            ml.acquire()
            multicastLock = ml
        }.onFailure { e ->
            Log.w(TAG, "获取 MulticastLock 失败: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            val ml = multicastLock
            multicastLock = null
            if (ml != null && ml.isHeld) {
                ml.release()
            }
        }
    }

    /** 绕过 Android 14+ 禁止读取路由表限制，提取当前默认 IPv4 网关供 UPnP/NAT-PMP 使用。 */
    private fun resolveGatewayIpv4(context: Context): String? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val active = cm.activeNetwork ?: return null
            val props = cm.getLinkProperties(active) ?: return null
            for (route in props.routes) {
                val gw = route.gateway
                if (route.isDefaultRoute && gw is Inet4Address) {
                    return gw.hostAddress
                }
            }
            null
        }.getOrNull()
    }

    private fun writeState(running: Boolean, guiPort: Int, error: String?) {
        val stateFile = SyncthingPaths.stateFile(applicationContext)
        val tmp = File(stateFile.parentFile, ".${stateFile.name}.${System.nanoTime()}.tmp")
        val json =
            JSONObject().apply {
                put("pid", Process.myPid())
                put("running", running)
                put("loaded", core.isLoaded())
                put("version", core.version() ?: JSONObject.NULL)
                put("deviceId", core.deviceId() ?: JSONObject.NULL)
                put("guiPort", guiPort)
                put("error", error?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                put("updatedAtMs", System.currentTimeMillis())
            }
        runCatching {
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(stateFile)) {
                tmp.copyTo(stateFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { runCatching { tmp.delete() } }
    }
}

package info.loveyu.mfca.syncthing

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.plugin.SyncthingPluginCore
import info.loveyu.mfca.util.network.NetworkChecker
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
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_LOCAL_DISCOVERY = "local_discovery"
        const val EXTRA_PROXY = "proxy"
        const val EXTRA_FORCE_DIRECT_PROXY = "force_direct_proxy"
        const val EXTRA_ENV_JSON = "env_json"

        private val lock = Any()
        private val core = SyncthingPluginCore()
        private val startSeq = AtomicLong(0L)
        private val appliedCustomEnvKeys = linkedSetOf<String>()
        private val worker =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "syncthing-service-worker").apply { isDaemon = true }
            }

        @Volatile private var multicastLock: WifiManager.MulticastLock? = null
        @Volatile private var activeGuiPort: Int = SyncthingPaths.DEFAULT_GUI_PORT
        @Volatile private var activeProxyDisplay: String = ""
        @Volatile private var activeLaunchHash: String = ""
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
        val apiKeyOverride = intent?.getStringExtra(EXTRA_API_KEY)?.trim()?.takeIf { it.isNotEmpty() }
        val localDiscovery = intent?.getBooleanExtra(EXTRA_LOCAL_DISCOVERY, true) ?: true
        val proxy = intent?.getStringExtra(EXTRA_PROXY).orEmpty().trim()
        val forceDirectProxy = intent?.getBooleanExtra(EXTRA_FORCE_DIRECT_PROXY, false) ?: false
        val customEnv = parseEnvJson(intent?.getStringExtra(EXTRA_ENV_JSON))
        startSeq.incrementAndGet()
        worker.execute { startPlugin(guiPort, apiKeyOverride, localDiscovery, proxy, forceDirectProxy, customEnv) }
    }

    override fun onDestroy() {
        releaseMulticastLock()
        val expectedSeq = startSeq.get()
        // 避免在主线程阻塞等待 SQLite 关闭触发 ANR；确保在串行 worker 中优雅停机后退出独立进程释放内存
        worker.execute { stopPluginAndExitProcess(expectedSeq, clearLastError = false) }
        super.onDestroy()
    }

    private fun startPlugin(
        guiPort: Int,
        apiKeyOverride: String?,
        localDiscovery: Boolean,
        proxy: String,
        forceDirectProxy: Boolean,
        customEnv: Map<String, String>,
    ) {
        synchronized(lock) {
            val appCtx = applicationContext
            val launchHash =
                SyncthingEnvHelper.computeLaunchHash(
                    guiPort = guiPort,
                    localDiscovery = localDiscovery,
                    proxy = proxy,
                    forceDirectProxy = forceDirectProxy,
                    customEnv = customEnv,
                )
            val redactedProxy = SyncthingEnvHelper.redactProxy(if (forceDirectProxy) "" else proxy)

            val soFile = PluginManager.getInstalledPath(appCtx, SyncthingPaths.PLUGIN_NAME)
            if (!soFile.exists() || soFile.length() == 0L) {
                lastError = "未安装 libsyncthing_plugin.so"
                writeState(running = false, guiPort = guiPort, proxy = redactedProxy, launchHash = launchHash, error = lastError)
                return
            }

            if (core.isRunning() && activeGuiPort == guiPort && activeLaunchHash == launchHash) {
                lastError = null
                writeState(running = true, guiPort = guiPort, proxy = activeProxyDisplay, launchHash = activeLaunchHash, error = null)
                return
            }
            if (core.isRunning()) {
                stopPluginLocked(clearLastError = true)
            }

            // 在耗时 dlopen/启动前先落盘本进程 PID，确保主进程启动超时或清理路径能准确识别并回收本进程
            activeGuiPort = guiPort
            activeProxyDisplay = redactedProxy
            activeLaunchHash = launchHash
            lastError = null
            writeState(running = false, guiPort = guiPort, proxy = redactedProxy, launchHash = launchHash, error = null)

            try {
                if (!core.isLoaded()) {
                    core.load(soFile.absolutePath)
                }

                val homeDir = SyncthingPaths.homeDir(appCtx)
                val sqliteTmp = SyncthingPaths.sqliteTmpDir(appCtx)
                val logFile = SyncthingPaths.logFile(appCtx)
                val apiKey = apiKeyOverride ?: SyncthingConfigHelper.getOrCreateApiKey(appCtx)
                if (apiKeyOverride != null) {
                    SyncthingConfigHelper.persistApiKey(appCtx, apiKeyOverride)
                }

                // Android 11+ 本地发现需要持有 MulticastLock
                val configFile = File(homeDir, "config.xml")
                val needMulticast =
                    localDiscovery && SyncthingConfigHelper.isLocalDiscoveryEnabled(configFile, fallback = true)
                updateMulticastLock(appCtx, needMulticast)

                val gatewayIpv4 = resolveGatewayIpv4(appCtx)
                val envMap =
                    SyncthingEnvHelper.buildEnvMap(
                        sqliteTmpDir = sqliteTmp.absolutePath,
                        gatewayIpv4 = gatewayIpv4,
                        proxy = proxy,
                        forceDirectProxy = forceDirectProxy,
                        customEnv = customEnv,
                    )
                val currentCustomKeys =
                    customEnv.keys
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it in envMap }
                        .toSet()
                val env =
                    JSONObject().apply {
                        envMap.forEach { (k, v) -> put(k, v) }
                        if (gatewayIpv4.isNullOrBlank()) {
                            put("FALLBACK_NET_GATEWAY_IPV4", "")
                        }
                        appliedCustomEnvKeys.forEach { oldKey ->
                            if (oldKey !in currentCustomKeys && oldKey !in envMap) {
                                put(oldKey, "")
                            }
                        }
                    }
                val effectiveProxyDisplay = SyncthingEnvHelper.redactProxy(envMap["all_proxy"].orEmpty())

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
                appliedCustomEnvKeys.clear()
                appliedCustomEnvKeys.addAll(currentCustomKeys)
                if (rc != 0) {
                    val detail = core.lastError() ?: "code=$rc"
                    throw IllegalStateException("Syncthing 启动失败: $detail")
                }

                activeGuiPort = guiPort
                activeProxyDisplay = effectiveProxyDisplay
                activeLaunchHash = launchHash
                lastError = null
                writeState(running = true, guiPort = guiPort, proxy = effectiveProxyDisplay, launchHash = launchHash, error = null)
                Log.i(
                    TAG,
                    ":syncthing 已启动: pid=${Process.myPid()}, version=${core.version()}, gui=127.0.0.1:$guiPort, proxy=${effectiveProxyDisplay.ifEmpty { "direct" }}",
                )
            } catch (t: Throwable) {
                releaseMulticastLock()
                val err = info.loveyu.mfca.util.SensitiveRedactor.redactText(t.message ?: t::class.java.simpleName)
                lastError = err
                writeState(running = false, guiPort = guiPort, proxy = activeProxyDisplay, launchHash = activeLaunchHash, error = err)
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
            // 耗时停机期间若已收到新一轮启动请求，放弃退出进程，避免误杀新排队任务
            if (startSeq.get() != expectedSeq) {
                Log.i(TAG, ":syncthing 停机后检测到新启动请求，取消退出进程 (expectedSeq=$expectedSeq, currentSeq=${startSeq.get()})")
                return
            }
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
            writeState(
                running = false,
                guiPort = activeGuiPort,
                proxy = activeProxyDisplay,
                launchHash = activeLaunchHash,
                error = lastError,
            )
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

    /** 绕过 Android 14+ 禁止读取路由表限制，跳过 TRANSPORT_VPN 提取真实物理网络 IPv4 网关供 UPnP/NAT-PMP 使用。 */
    private fun resolveGatewayIpv4(context: Context): String? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val (physicalNet, physicalCaps) = NetworkChecker.resolveEffectivePhysicalNetwork(cm)
            if (physicalNet == null || physicalCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return null
            }
            val props = cm.getLinkProperties(physicalNet) ?: return null
            for (route in props.routes) {
                val gw = route.gateway
                if (route.isDefaultRoute && gw is Inet4Address) {
                    return gw.hostAddress
                }
            }
            null
        }.getOrNull()
    }

    private fun parseEnvJson(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next().trim()
                if (key.isNotEmpty() && !obj.isNull(key)) {
                    result[key] = obj.optString(key, "")
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun writeState(running: Boolean, guiPort: Int, proxy: String, launchHash: String, error: String?) {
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
                put("proxy", proxy)
                put("launchHash", launchHash)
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

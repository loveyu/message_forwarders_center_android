package info.loveyu.mfca.test.m2m

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.R
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.plugin.M2mPluginCore
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class M2mFullTestService : VpnService() {

    sealed class Event {
        data class Log(val message: String) : Event()
        object Ready : Event()
        data class Error(val message: String) : Event()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var isRunning: Boolean = false
    @Volatile private var activeGeneration: Long = 0L
    @Volatile private var activeCoreGen: Long? = null
    @Volatile private var activeBridgeGen: Long? = null
    @Volatile private var ownedProtector: M2mPluginCore.SocketProtector? = null
    @Volatile private var startJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val pluginPath = intent.getStringExtra(EXTRA_PLUGIN_PATH)
                val configPath = intent.getStringExtra(EXTRA_CONFIG_PATH)
                if (pluginPath.isNullOrBlank() || configPath.isNullOrBlank()) {
                    emit(Event.Error("缺少插件或配置路径参数"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startTestForeground()
                val mixedPort = intent.getIntExtra(EXTRA_MIXED_PORT, 2080)
                val includeSelf = intent.getBooleanExtra(EXTRA_INCLUDE_SELF, false)
                val gen = generationSeq.incrementAndGet()
                activeGeneration = gen
                startJob?.cancel()
                startJob =
                    serviceScope.launch {
                        startVpn(gen, pluginPath, configPath, mixedPort, includeSelf)
                    }
            }
            ACTION_STOP -> {
                stopVpn()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopVpn()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startTestForeground() {
        ensureNotificationChannel()
        val notification = buildNotification("m2m 全链路测试运行中")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun startVpn(
        gen: Long,
        pluginPath: String,
        configPath: String,
        mixedPort: Int,
        includeSelf: Boolean,
    ) {
        if (prepare(this) != null) {
            emit(Event.Error("m2m 权限未授予"))
            stopSelf()
            return
        }

        val candidate = M2mInputConfig(name = "m2m-test", configUrl = "")
        val apiPort = java.net.ServerSocket(0).use { it.localPort }
        val artifacts = PreparedM2mArtifacts(
            candidate = candidate,
            coreFilePath = pluginPath,
            profileFilePath = configPath,
            localProxyPort = mixedPort,
            apiPort = apiPort,
            apiSecret = "",
        )

        // Start m2m core (serialized with stopVpn via lifecycleLock + generationSeq)
        emit(Event.Log("正在启动 m2m 核心代理…"))
        val runningCore =
            withContext(Dispatchers.IO) {
                synchronized(lifecycleLock) {
                    if (generationSeq.get() != gen) return@synchronized null
                    val protector = M2mPluginCore.SocketProtector { fd -> protect(fd) }
                    ownedProtector = protector
                    M2mPluginCore.socketProtector = protector
                    val coreGen = M2mProcessManager.reserveGeneration()
                    activeCoreGen = coreGen
                    M2mProcessManager.start(this@M2mFullTestService, artifacts, generation = coreGen) { _, tail ->
                        LogManager.logError("M2mVpnTest", "Core exited: $tail")
                    }.getOrElse { error ->
                        cleanupOwnedLocked(gen, coreGen, null, protector)
                        emit(Event.Error("核心启动失败: ${error.message}"))
                        stopSelf()
                        return@synchronized null
                    }.also {
                        isRunning = true
                    }
                }
            } ?: return
        emit(Event.Log("核心代理已启动"))

        // Wait for proxy port ready
        try {
            val ready =
                withContext(Dispatchers.IO) {
                    val deadline = System.currentTimeMillis() + 15_000
                    while (System.currentTimeMillis() < deadline && isActive && isRunning && generationSeq.get() == gen) {
                        if (!runningCore.core.isRunning()) {
                            synchronized(lifecycleLock) {
                                cleanupOwnedLocked(gen, activeCoreGen, activeBridgeGen, ownedProtector)
                            }
                            emit(Event.Error("核心代理意外退出"))
                            stopSelf()
                            return@withContext false
                        }
                        if (canConnect(mixedPort)) return@withContext true
                        delay(300)
                    }
                    if (!isActive || !isRunning || generationSeq.get() != gen) {
                        return@withContext false
                    }
                    if (!canConnect(mixedPort)) {
                        synchronized(lifecycleLock) {
                            cleanupOwnedLocked(gen, activeCoreGen, activeBridgeGen, ownedProtector)
                        }
                        emit(Event.Error("代理端口就绪超时"))
                        stopSelf()
                        return@withContext false
                    }
                    true
                }
            if (!ready) return
        } catch (_: CancellationException) {
            synchronized(lifecycleLock) {
                cleanupOwnedLocked(gen, activeCoreGen, activeBridgeGen, ownedProtector)
            }
            return
        }
        if (!currentCoroutineContext().isActive || !isRunning || generationSeq.get() != gen) return
        emit(Event.Log("代理端口 $mixedPort 已就绪"))

        // Establish TUN & start VPN bridge under lifecycleLock
        emit(Event.Log("正在建立 TUN 接口 (includeSelf=$includeSelf)…"))
        val bridgeStarted =
            withContext(Dispatchers.IO) {
                synchronized(lifecycleLock) {
                    if (generationSeq.get() != gen || !isRunning) return@synchronized false
                    val tun = establishTun(includeSelf)
                    if (tun == null) {
                        cleanupOwnedLocked(gen, activeCoreGen, activeBridgeGen, ownedProtector)
                        emit(Event.Error("TUN 接口建立失败"))
                        stopSelf()
                        return@synchronized false
                    }
                    tunInterface = tun
                    emit(Event.Log("TUN 接口已建立"))

                    emit(Event.Log("正在启动 m2m 桥接…"))
                    val bridgeGen = M2mBridgeProcessManager.reserveGeneration()
                    activeBridgeGen = bridgeGen
                    M2mBridgeProcessManager.start(
                        this@M2mFullTestService,
                        artifacts,
                        tun,
                        generation = bridgeGen,
                    ) { _, tail ->
                        LogManager.logError("M2mVpnTest", "Bridge exited: $tail")
                    }.getOrElse { error ->
                        cleanupOwnedLocked(gen, activeCoreGen, bridgeGen, ownedProtector)
                        emit(Event.Error("m2m 桥接启动失败: ${error.message}"))
                        stopSelf()
                        return@synchronized false
                    }
                    true
                }
            }
        if (!bridgeStarted) return
        emit(Event.Log("m2m 桥接已启动"))

        delay(1000)
        if (currentCoroutineContext().isActive && isRunning && generationSeq.get() == gen) {
            emit(Event.Ready)
        }
    }

    private fun cleanupOwnedLocked(
        gen: Long,
        coreGen: Long?,
        bridgeGen: Long?,
        protector: M2mPluginCore.SocketProtector?,
    ) {
        isRunning = false
        closeTun()
        if (gen > 0L && generationSeq.get() == gen) {
            if (bridgeGen != null) {
                M2mBridgeProcessManager.stop(expectedGeneration = bridgeGen)
            }
            if (coreGen != null) {
                M2mProcessManager.stop(expectedGeneration = coreGen)
            }
        }
        if (protector != null && M2mPluginCore.socketProtector === protector) {
            M2mPluginCore.socketProtector = null
        }
        if (ownedProtector === protector) {
            ownedProtector = null
        }
        if (activeCoreGen == coreGen) activeCoreGen = null
        if (activeBridgeGen == bridgeGen) activeBridgeGen = null
    }

    private fun stopVpn() {
        isRunning = false
        startJob?.cancel()
        startJob = null
        val myGen = activeGeneration
        val coreGen = activeCoreGen
        val bridgeGen = activeBridgeGen
        val tunToClose = tunInterface
        val protectorToClear = ownedProtector
        activeGeneration = 0L
        activeCoreGen = null
        activeBridgeGen = null
        tunInterface = null
        ownedProtector = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
        if (myGen == 0L && tunToClose == null && protectorToClear == null) return
        // 移出主线程串行执行 bridge/core 停机及本地连接清理，避免 ANR、NetworkOnMainThreadException 与重建竞态
        stopExecutor.execute {
            synchronized(lifecycleLock) {
                if (myGen > 0L && generationSeq.get() == myGen) {
                    if (bridgeGen != null) {
                        M2mBridgeProcessManager.stop(expectedGeneration = bridgeGen)
                    }
                    runCatching { tunToClose?.close() }
                    if (coreGen != null) {
                        M2mProcessManager.stop(expectedGeneration = coreGen)
                    }
                } else {
                    runCatching { tunToClose?.close() }
                }
                if (protectorToClear != null && M2mPluginCore.socketProtector === protectorToClear) {
                    M2mPluginCore.socketProtector = null
                }
            }
        }
    }

    private fun establishTun(includeSelf: Boolean): ParcelFileDescriptor? {
        val builder = Builder()
            .setBlocking(false)
            .setMtu(MfcaM2mService.TUN_MTU)
            .setSession("m2m Full Test")
            .addAddress(MfcaM2mService.TUN_GATEWAY, MfcaM2mService.TUN_SUBNET_PREFIX)
            .addRoute(MfcaM2mService.NET_ANY, 0)
            .addDnsServer(MfcaM2mService.TUN_DNS_PRIMARY)
            .addDnsServer(MfcaM2mService.TUN_DNS_SECONDARY)

        if (includeSelf) {
            runCatching { builder.addAllowedApplication(packageName) }
        } else {
            runCatching { builder.addDisallowedApplication(packageName) }
        }

        val configureIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setConfigureIntent(configureIntent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        return builder.establish()
    }

    private fun closeTun() {
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    private fun emit(event: Event) {
        val msg = when (event) {
            is Event.Log -> event.message
            is Event.Ready -> "m2m 就绪"
            is Event.Error -> "错误: ${event.message}"
        }
        LogManager.logInfo("M2mVpnTest", msg)
        Handler(Looper.getMainLooper()).post {
            callback?.invoke(event)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "m2m 全链路测试", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("m2m 全链路测试")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    NOTIFICATION_ID,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()
    }

    companion object {
        const val ACTION_START = "info.loveyu.mfca.action.M2M_VPN_TEST_START"
        const val ACTION_STOP = "info.loveyu.mfca.action.M2M_VPN_TEST_STOP"
        const val EXTRA_PLUGIN_PATH = "plugin_path"
        const val EXTRA_CONFIG_PATH = "config_path"
        const val EXTRA_MIXED_PORT = "mixed_port"
        const val EXTRA_INCLUDE_SELF = "include_self"
        private const val CHANNEL_ID = "m2m_vpn_test"
        private const val NOTIFICATION_ID = 20001

        private val generationSeq = AtomicLong(0L)
        private val lifecycleLock = Any()
        private val stopExecutor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "m2m-full-test-stop").apply { isDaemon = true }
            }

        @Volatile
        var callback: ((Event) -> Unit)? = null
    }
}

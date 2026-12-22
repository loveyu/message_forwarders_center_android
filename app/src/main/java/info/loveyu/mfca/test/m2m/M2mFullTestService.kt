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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startTestForeground()
                val pluginPath = intent.getStringExtra(EXTRA_PLUGIN_PATH) ?: return START_NOT_STICKY
                val configPath = intent.getStringExtra(EXTRA_CONFIG_PATH) ?: return START_NOT_STICKY
                val mixedPort = intent.getIntExtra(EXTRA_MIXED_PORT, 2080)
                val includeSelf = intent.getBooleanExtra(EXTRA_INCLUDE_SELF, false)
                serviceScope.launch {
                    startVpn(pluginPath, configPath, mixedPort, includeSelf)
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

    private suspend fun startVpn(pluginPath: String, configPath: String, mixedPort: Int, includeSelf: Boolean) {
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

        // Start m2m core
        emit(Event.Log("正在启动 m2m 核心代理…"))
        M2mPluginCore.socketProtector = M2mPluginCore.SocketProtector { fd -> protect(fd) }
        val runningCore = M2mProcessManager.start(this, artifacts) { _, tail ->
            LogManager.logError("M2mVpnTest", "Core exited: $tail")
        }.getOrElse { error ->
            emit(Event.Error("核心启动失败: ${error.message}"))
            stopSelf()
            return
        }
        isRunning = true
        emit(Event.Log("核心代理已启动"))

        // Wait for proxy port ready
        try {
            withContext(Dispatchers.IO) {
                val deadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < deadline) {
                    if (!runningCore.core.isRunning()) {
                        emit(Event.Error("核心代理意外退出"))
                        M2mProcessManager.stop()
                        stopSelf()
                        return@withContext
                    }
                    if (canConnect(mixedPort)) return@withContext
                    Thread.sleep(300)
                }
                if (!canConnect(mixedPort)) {
                    emit(Event.Error("代理端口就绪超时"))
                    M2mProcessManager.stop()
                    stopSelf()
                    return@withContext
                }
            }
        } catch (_: CancellationException) {
            M2mProcessManager.stop()
            stopSelf()
            return
        }
        if (!isRunning) return
        emit(Event.Log("代理端口 $mixedPort 已就绪"))

        // Establish TUN
        emit(Event.Log("正在建立 TUN 接口 (includeSelf=$includeSelf)…"))
        val tun = establishTun(includeSelf)
        if (tun == null) {
            emit(Event.Error("TUN 接口建立失败"))
            M2mProcessManager.stop()
            stopSelf()
            return
        }
        tunInterface = tun
        emit(Event.Log("TUN 接口已建立"))

        // Start VPN bridge
        emit(Event.Log("正在启动 m2m 桥接…"))
        M2mBridgeProcessManager.start(this, artifacts, tun) { _, tail ->
            LogManager.logError("M2mVpnTest", "Bridge exited: $tail")
        }.getOrElse { error ->
            emit(Event.Error("m2m 桥接启动失败: ${error.message}"))
            closeTun()
            M2mProcessManager.stop()
            stopSelf()
            return
        }
        emit(Event.Log("m2m 桥接已启动"))

        Thread.sleep(1000)
        emit(Event.Ready)
    }

    private fun stopVpn() {
        isRunning = false
        val tunToClose = tunInterface
        tunInterface = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
        // 移出主线程执行 bridge/core 停机及本地连接清理，避免 ANR 与 NetworkOnMainThreadException
        Thread({
            M2mBridgeProcessManager.stop()
            runCatching { tunToClose?.close() }
            M2mProcessManager.stop()
            M2mPluginCore.socketProtector = null
        }, "m2m-full-test-stop").apply {
            isDaemon = true
            start()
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

        var callback: ((Event) -> Unit)? = null
    }
}

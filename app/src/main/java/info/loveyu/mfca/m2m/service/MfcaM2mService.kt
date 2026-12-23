package info.loveyu.mfca.m2m.service

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.net.VpnService
import androidx.core.content.ContextCompat
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.core.M2mCoreManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.util.MfcaM2mLogLevelApplier
import info.loveyu.mfca.m2m.util.MfcaM2mNotificationHelper
import info.loveyu.mfca.m2m.util.MfcaM2mPhysicalNetworkTracker
import info.loveyu.mfca.m2m.util.MfcaM2mRetryHandler
import info.loveyu.mfca.m2m.util.MfcaM2mTunHelper
import info.loveyu.mfca.m2m.util.autoDownloadFirstMatch
import info.loveyu.mfca.m2m.util.startBridgeProcessLocked
import info.loveyu.mfca.m2m.util.startCoreProcessLocked
import info.loveyu.mfca.plugin.M2mPluginCore
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

class MfcaM2mService : VpnService() {
    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val destroyCleanupDispatched = AtomicBoolean(false)
    @Volatile private var ownedProtector: M2mPluginCore.SocketProtector? = null
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile internal var runtimeSessionId: Long = 0L
    @Volatile internal var activeCoreGeneration: Long? = null
    @Volatile internal var activeBridgeGeneration: Long? = null
    private val physicalNetworkTracker by lazy {
        MfcaM2mPhysicalNetworkTracker(
            context = this,
            scope = serviceScope,
            onUnderlyingNetworkChanged = { net ->
                if (tunInterface != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(net?.let { arrayOf(it) }) }
                }
            },
        )
    }
    internal val retryHandler = MfcaM2mRetryHandler(this)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "null"
        val forceRestart = intent?.getBooleanExtra(EXTRA_FORCE_RESTART, false) ?: false
        val entryMsg = "MfcaM2mService onStartCommand: action=$action, forceRestart=$forceRestart, startId=$startId"
        if (action == ACTION_REFRESH && !forceRestart) {
            LogManager.logDebug("VPN", entryMsg)
        } else {
            LogManager.logInfo("VPN", entryMsg)
        }
        when (action) {
            ACTION_ENABLE, ACTION_REFRESH -> {
                if (!MfcaM2mNotificationHelper.startVpnForeground(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    runtimeMutex.withLock {
                        if (action == ACTION_ENABLE) M2mManager.setEnabled(true)
                        if (action == ACTION_ENABLE || forceRestart) {
                            M2mManager.clearAllCandidateCooldowns()
                        }
                        syncRuntimeLocked(forceRestart = forceRestart, isRetry = false)
                    }
                }
            }

            ACTION_DISABLE -> {
                if (!MfcaM2mNotificationHelper.startVpnForeground(this)) {
                    runtimeSessionId = 0L
                    M2mConfigCacheManager.cancelDownload()
                    M2mCoreManager.cancelDownload()
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 立即失效当前会话并打断任何在途慢下载，防止弱网下载持锁阻塞停机响应
                runtimeSessionId = 0L
                M2mConfigCacheManager.cancelDownload()
                M2mCoreManager.cancelDownload()
                serviceScope.launch {
                    runtimeMutex.withLock {
                        stopRuntimeLocked(disableVpn = true, stopService = true)
                    }
                }
            }

            else -> {
                LogManager.logWarn("VPN", "Unknown action received: $action")
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        LogManager.logWarn("VPN", "VPN permission revoked by system")
        runtimeSessionId = 0L
        M2mManager.setEnabled(false)
        // 避免 onRevoke 之后系统立刻 onDestroy cancel serviceScope，直接投递独立后台清理线程
        stopResourcesAsync(clearState = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        val runningName = M2mManager.state.value.runningCandidateName
        LogManager.logInfo("VPN", "MfcaM2mService onDestroy, running candidate: $runningName")
        runtimeSessionId = 0L
        retryHandler.cancelPendingRetry("service destroyed")
        clearPendingLogLevel()
        M2mConfigCacheManager.cancelDownload()
        M2mCoreManager.cancelDownload()
        serviceScope.cancel()
        stopResourcesAsync(clearState = true)
        super.onDestroy()
    }

    private fun stopResourcesAsync(clearState: Boolean) {
        // 避免 onRevoke() 后系统紧接着回调 onDestroy() 重复派发清理线程或传入 null 误杀新实例
        if (!destroyCleanupDispatched.compareAndSet(false, true)) return
        val tunToClose = tunInterface
        tunInterface = null
        val coreGen = activeCoreGeneration
        val bridgeGen = activeBridgeGeneration
        activeCoreGeneration = null
        activeBridgeGeneration = null
        Thread({
            // 按严格逆序停止：仅停本实例预分配/持有的 generation，绝不以 null 盲杀并发新会话
            if (bridgeGen != null) {
                M2mBridgeProcessManager.stop(expectedGeneration = bridgeGen)
            }
            MfcaM2mTunHelper.close(tunToClose)
            if (coreGen != null) {
                M2mProcessManager.stop(expectedGeneration = coreGen)
            }
            physicalNetworkTracker.unregister()
            // 仅当无活跃核心、无在途启动且全局 protector 仍属本实例时清理，避免误清并发新实例导致 TUN 路由环路
            val myProtector = ownedProtector
            ownedProtector = null
            if (
                M2mProcessManager.current() == null &&
                !M2mProcessManager.isStarting() &&
                (myProtector == null || M2mPluginCore.socketProtector === myProtector)
            ) {
                if (myProtector != null && M2mPluginCore.socketProtector === myProtector) {
                    M2mPluginCore.socketProtector = null
                }
                M2mManager.onTunDestroyed()
                if (clearState) {
                    M2mManager.clearRunningCandidate(M2mRuntimeStatus.idle, "m2m 已停止")
                }
            }
        }, "m2m-destroy-cleanup").apply {
            isDaemon = true
            start()
        }
    }

    internal suspend fun syncRuntime(forceRestart: Boolean, isRetry: Boolean) {
        runtimeMutex.withLock {
            syncRuntimeLocked(forceRestart = forceRestart, isRetry = isRetry)
        }
    }

    private suspend fun syncRuntimeLocked(forceRestart: Boolean, isRetry: Boolean) {
        val currentState = M2mManager.state.value
        val activeName = M2mManager.getSelectedCandidate()?.config?.name
        val candidateName = activeName ?: "?"
        LogManager.logDebug("VPN", "syncRuntime: candidate=$candidateName, forceRestart=$forceRestart, isRetry=$isRetry")
        if (!currentState.isEnabled) {
            retryHandler.resetForActiveSync("m2m disabled")
            stopRuntimeLocked(disableVpn = false, stopService = false)
            return
        }
        // 被动定时 tick 同步不打断同一候选的退避重试，也不轰炸已在当前网络耗尽重试的候选
        if (!isRetry && !forceRestart && retryHandler.shouldSkipPassiveSync(activeName, currentState.currentNetworkSummary)) {
            LogManager.logDebug("VPN", "Skipping passive sync for $candidateName while retry/exhausted backoff is active")
            return
        }
        if (!isRetry) {
            retryHandler.resetForActiveSync("runtime sync requested")
        }
        if (M2mManager.state.value.runtimeStatus == M2mRuntimeStatus.preparing) {
            LogManager.logDebug("VPN", "Skipping sync, preparation already in progress")
            return
        }

        val current = M2mProcessManager.current()
        val currentBridge = M2mBridgeProcessManager.current()
        var selected = M2mManager.getSelectedCandidate()
        if (selected == null) {
            // 地铁隧道等短暂无网络场景下，保留当前运行态不拆 TUN、不关闭全局开关，等待网络恢复
            if (!M2mManager.state.value.hasActiveNetwork && (current != null || currentBridge != null)) {
                LogManager.logInfo("VPN", "No active network while runtime is alive (${current?.candidateName}), keeping TUN alive until network returns")
                return
            }
            LogManager.logWarn("VPN", "No available candidate selected, attempting auto-download")
            autoDownloadFirstMatch()
            selected = M2mManager.getSelectedCandidate()
        }

        if (selected == null) {
            if (!M2mManager.state.value.hasVpnConfig) {
                LogManager.logWarn("VPN", "No m2m config present, stopping and disabling VPN")
                stopRuntimeLocked(disableVpn = true, stopService = true)
                return
            }
            if (!M2mManager.state.value.hasActiveNetwork && (current != null || currentBridge != null)) {
                LogManager.logInfo("VPN", "No active network after check, keeping runtime alive")
                return
            }
            // 有网络但所有候选均不命中规则：仅暂停运行时（保留全局开关 isEnabled=true），待切回匹配网络自动恢复
            LogManager.logInfo("VPN", "No matching candidate for current network, pausing runtime (keeping enabled=true)")
            stopRuntimeLocked(disableVpn = false, stopService = false, idleMessage = "当前网络无匹配候选，等待网络恢复")
            return
        }

        val isProxyOnlySelected = selected.effectiveAccessControlMode == M2mAccessControlMode.proxyOnly
        // 仅非纯代理模式需要系统 VPN 授权；纯代理模式不建 TUN，未授权 VPN 也应允许启动
        if (!isProxyOnlySelected && prepare(this) != null) {
            LogManager.logWarn("VPN", "VPN permission required, launching prepare intent")
            runtimeSessionId = 0L
            teardownRuntimeResources()
            M2mManager.clearRunningCandidate(M2mRuntimeStatus.error, getString(R.string.vpn_permission_required))
            MfcaM2mNotificationHelper.updateNotification(this)
            return
        }
        val runtimeMatches =
            current?.candidateName == selected.config.name &&
                (if (isProxyOnlySelected) currentBridge == null && tunInterface == null else currentBridge?.candidateName == selected.config.name)
        if (!forceRestart && runtimeMatches) {
            val message =
                if (isProxyOnlySelected) {
                    "m2m 纯代理运行中: ${selected.config.name}"
                } else {
                    "m2m 运行中: ${selected.config.name}"
                }
            LogManager.logDebug("VPN", "Candidate ${selected.config.name} already running, skipping sync")
            M2mManager.markRunning(selected.config.name, message)
            MfcaM2mNotificationHelper.updateNotification(this)
            return
        }

        if (current != null || currentBridge != null || tunInterface != null) {
            LogManager.logInfo("VPN", "Stopping previous runtime (${current?.candidateName}) before starting ${selected.config.name}")
            M2mManager.updateRuntimeStatus(M2mRuntimeStatus.stopping, "Stopping ${selected.config.name}")
            MfcaM2mNotificationHelper.updateNotification(this)
            stopRuntimeLocked(disableVpn = false, stopService = false)
        }

        val sessionId = System.nanoTime().also { runtimeSessionId = it }

        val cachedFile = M2mConfigCacheManager.getCachedSourceFile(this, selected.config.name)
        if (cachedFile == null) {
            LogManager.logInfo("VPN", "Config not cached for ${selected.config.name}, downloading from ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(selected.config.configUrl)}")
            M2mManager.updateRuntimeStatus(M2mRuntimeStatus.preparing, "Downloading config for ${selected.config.name}")
            MfcaM2mNotificationHelper.updateNotification(this)
            M2mConfigCacheManager.downloadConfig(this, selected.config).onFailure { error ->
                LogManager.logError("VPN", "Config download failed for ${selected.config.name}: ${error.message}")
                handleRuntimeFailureLocked(
                    candidateName = selected.config.name,
                    sessionId = sessionId,
                    message = error.message ?: "Failed to download config",
                )
                return
            }
        } else {
            LogManager.logDebug("VPN", "Config already cached for ${selected.config.name}")
        }

        if (runtimeSessionId != sessionId || !M2mManager.state.value.isEnabled) {
            LogManager.logInfo("VPN", "Session superseded or VPN disabled before prepare, aborting")
            return
        }

        val artifacts = M2mManager.prepareSelectedCandidate(this).getOrElse { error ->
            handleRuntimeFailureLocked(
                candidateName = selected.config.name,
                sessionId = sessionId,
                message = error.message ?: "Failed to prepare m2m",
            )
            return
        }

        if (runtimeSessionId != sessionId || !M2mManager.state.value.isEnabled) {
            LogManager.logInfo("VPN", "Session superseded or VPN disabled after prepare, aborting")
            return
        }

        M2mManager.updateRuntimeStatus(M2mRuntimeStatus.starting, "Starting ${artifacts.candidate.name}")
        MfcaM2mNotificationHelper.updateNotification(this)
        LogManager.logDebug("VPN", "Artifacts: port=${artifacts.localProxyPort}, apiPort=${artifacts.apiPort}, udpRelay=${artifacts.udpRelay}, dnsHijack=${artifacts.dnsHijack}, core=${artifacts.coreFilePath}, profile=${artifacts.profileFilePath}")

        physicalNetworkTracker.register()
        val protector =
            M2mPluginCore.SocketProtector { fd -> physicalNetworkTracker.bindSocketOrFallback(fd, ::protect) }
        ownedProtector = protector
        M2mPluginCore.socketProtector = protector
        LogManager.logDebug("VPN", "Socket protector registered")

        val runningCore = startCoreProcessLocked(artifacts, sessionId) ?: return
        activeCoreGeneration = runningCore.generation
        LogManager.logDebug("VPN", "m2m core started: ${runningCore.candidateName}")

        if (runtimeSessionId != sessionId || !M2mManager.state.value.isEnabled) {
            M2mProcessManager.stop(expectedGeneration = runningCore.generation)
            activeCoreGeneration = null
            return
        }

        setPendingLogLevel(artifacts.apiPort, artifacts.apiSecret, artifacts.logLevel)

        // 纯代理模式：不建立 Android VPN TUN，也不启动 bridge，仅运行 m2m 核心提供本地代理服务
        if (selected.effectiveAccessControlMode == M2mAccessControlMode.proxyOnly) {
            M2mManager.onTunDestroyed()
            M2mManager.onApiReady(
                port = artifacts.apiPort,
                secret = artifacts.apiSecret,
                scope = serviceScope,
                proxyPort = runningCore.activeExternalProxyPorts.firstOrNull() ?: 0,
                externalProxyPorts = runningCore.activeExternalProxyPorts,
                vpnInternalPort = 0,
            )
            retryHandler.resetForActiveSync("proxy-only runtime started")
            val portsDesc = runningCore.activeExternalProxyPorts.joinToString(", ") { "127.0.0.1:$it" }
            val message = "m2m 纯代理运行中: ${runningCore.candidateName} ($portsDesc)"
            M2mManager.markRunning(runningCore.candidateName, message)
            MfcaM2mNotificationHelper.updateNotification(this)
            LogManager.logInfo("VPN", "Proxy-only m2m runtime started for ${runningCore.candidateName} on $portsDesc")
            return
        }

        val ifacesBefore = MfcaM2mTunHelper.snapshotInterfaceNames()
        val tun = MfcaM2mTunHelper.establish(this, selected, artifacts) ?: run {
            handleRuntimeFailureLocked(artifacts.candidate.name, sessionId, getString(R.string.vpn_establish_failed))
            return
        }
        tunInterface = tun
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            physicalNetworkTracker.currentNetwork?.let { net ->
                runCatching { setUnderlyingNetworks(arrayOf(net)) }
            }
        }
        val ifaceName = MfcaM2mTunHelper.findInterfaceName(ifacesBefore)
        LogManager.logInfo("VPN", "Established TUN for ${artifacts.candidate.name}, interface=$ifaceName")
        M2mManager.onTunEstablished(ifaceName)

        val runningBridge = startBridgeProcessLocked(artifacts, tun, runningCore.generation, sessionId) ?: return
        activeBridgeGeneration = runningBridge.generation

        if (runtimeSessionId != sessionId || !M2mManager.state.value.isEnabled) {
            M2mBridgeProcessManager.stop(expectedGeneration = runningBridge.generation)
            activeBridgeGeneration = null
            closeTunInterface()
            M2mProcessManager.stop(expectedGeneration = runningCore.generation)
            activeCoreGeneration = null
            M2mManager.onTunDestroyed()
            return
        }

        // bridge 启动就绪后再启动按需流量统计采集，避免未就绪前降级拉全量 /connections
        M2mManager.onApiReady(
            port = artifacts.apiPort,
            secret = artifacts.apiSecret,
            scope = serviceScope,
            proxyPort = artifacts.localProxyPort,
            externalProxyPorts = runningCore.activeExternalProxyPorts,
            vpnInternalPort = artifacts.localProxyPort,
        )
        retryHandler.resetForActiveSync("runtime started")
        M2mManager.markRunning(runningCore.candidateName, "m2m 运行中: ${runningBridge.candidateName}")
        MfcaM2mNotificationHelper.updateNotification(this)
        LogManager.logInfo("VPN", "VPN runtime started for ${runningCore.candidateName}")
    }

    private fun stopRuntimeLocked(
        disableVpn: Boolean,
        stopService: Boolean,
        idleMessage: String? = null,
    ) {
        val runningName = M2mManager.state.value.runningCandidateName
        LogManager.logInfo("VPN", "Stopping runtime: candidate=$runningName, disableVpn=$disableVpn, stopService=$stopService")
        retryHandler.cancelPendingRetry("runtime stopping")
        runtimeSessionId = 0L
        clearPendingLogLevel()
        M2mConfigCacheManager.cancelDownload()
        M2mCoreManager.cancelDownload()
        val stopped = teardownRuntimeResources()
        if (disableVpn) {
            retryHandler.retryAttempts = 0
            M2mManager.setEnabled(false)
        } else {
            M2mManager.clearRunningCandidate(
                status = M2mRuntimeStatus.idle,
                message = idleMessage ?: if (stopped == null) "m2m 已停止" else "Stopped $stopped",
            )
        }
        if (stopService) {
            LogManager.logInfo("VPN", "Stopping MfcaM2mService (foreground+self)")
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        } else {
            MfcaM2mNotificationHelper.updateNotification(this)
        }
    }

    /** 严格逆序回收底层运行资源：先 bridge → TUN → core（内部先关连接），最后释放保护钩子与状态。 */
    private fun teardownRuntimeResources(): String? {
        val bridgeStopped = M2mBridgeProcessManager.stop()
        activeBridgeGeneration = null
        closeTunInterface()
        val coreStopped = M2mProcessManager.stop()
        activeCoreGeneration = null
        physicalNetworkTracker.unregister()
        ownedProtector = null
        M2mPluginCore.socketProtector = null
        M2mManager.onTunDestroyed()
        return coreStopped ?: bridgeStopped
    }

    internal suspend fun handleUnexpectedRuntimeExit(candidateName: String, sessionId: Long, message: String) =
        runtimeMutex.withLock { handleRuntimeFailureLocked(candidateName, sessionId, message) }

    internal suspend fun handleRuntimeFailureLocked(candidateName: String, sessionId: Long, message: String) {
        if (sessionId == 0L || sessionId != runtimeSessionId) {
            LogManager.logDebug("VPN", "Ignoring stale runtime failure for $candidateName (sessionId=$sessionId, active=$runtimeSessionId)")
            return
        }
        val retryReason = retryHandler.nextRetryReason(candidateName, sessionId)
        LogManager.logError("VPN", "Runtime failure for $candidateName: $message (retryReason=$retryReason)")
        runtimeSessionId = 0L
        teardownRuntimeResources()
        if (retryReason == null) {
            LogManager.logWarn("VPN", "Scheduling retry #${retryHandler.retryAttempts + 1} for $candidateName")
            retryHandler.scheduleRetry(candidateName, message)
        } else {
            retryHandler.handleExhaustedFailure(candidateName, retryReason, message)
        }
    }

    internal fun closeTunInterface() {
        MfcaM2mTunHelper.close(tunInterface)
        tunInterface = null
    }

    companion object {
        // 进程级互斥锁：避免旧实例停止/销毁与新实例启动并发操作全局 mihomo 核心和 TUN
        private val runtimeMutex = Mutex()
        fun setPendingLogLevel(apiPort: Int, apiSecret: String?, logLevel: M2mLogLevel?) = MfcaM2mLogLevelApplier.setPending(apiPort, apiSecret, logLevel)
        fun clearPendingLogLevel() = MfcaM2mLogLevelApplier.clearPending()
        fun tryApplyPendingLogLevel() = MfcaM2mLogLevelApplier.tryApplyPending()

        const val TUN_MTU = 1500
        const val TUN_SUBNET_PREFIX = 30
        const val TUN_GATEWAY = "172.19.0.1"
        const val TUN_PORTAL = "172.19.0.2"
        const val TUN_GATEWAY_CIDR = "$TUN_GATEWAY/$TUN_SUBNET_PREFIX"
        const val TUN_DNS_PRIMARY = "1.1.1.1"
        const val TUN_DNS_SECONDARY = "8.8.8.8"
        const val NET_ANY = "0.0.0.0"
        const val M2M_DNS_PORT = 1053
        const val MAPDNS_NETWORK = "100.64.0.0"
        const val MAPDNS_NETMASK = "255.192.0.0"
        const val MAPDNS_CACHE_SIZE = 10000
        const val ACTION_ENABLE = "info.loveyu.mfca.action.ENABLE_VPN"
        const val ACTION_REFRESH = "info.loveyu.mfca.action.REFRESH_VPN"
        const val ACTION_DISABLE = "info.loveyu.mfca.action.DISABLE_VPN"
        private const val EXTRA_FORCE_RESTART = "force_restart"
        fun enableIntent(context: Context): Intent = Intent(context, MfcaM2mService::class.java).apply { action = ACTION_ENABLE }
        fun refreshIntent(context: Context, forceRestart: Boolean = false): Intent =
            Intent(context, MfcaM2mService::class.java).apply {
                action = ACTION_REFRESH
                putExtra(EXTRA_FORCE_RESTART, forceRestart)
            }

        fun disableIntent(context: Context): Intent = Intent(context, MfcaM2mService::class.java).apply {
            action = ACTION_DISABLE
        }

        fun sync(context: Context, forceRestart: Boolean = false) {
            ContextCompat.startForegroundService(context, refreshIntent(context, forceRestart))
        }
    }
}

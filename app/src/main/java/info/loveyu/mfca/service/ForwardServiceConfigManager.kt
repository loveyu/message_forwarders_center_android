package info.loveyu.mfca.service

import android.content.Intent
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.pipeline.core.RuleEngine
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.server.HttpServer
import info.loveyu.mfca.server.MessageForwarder
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import java.util.concurrent.ScheduledExecutorService

internal class ForwardServiceConfigManager(
    private val service: ForwardService,
    private val tickController: ForwardServiceTickController,
    private val lockController: ForwardServiceLockController,
    private val appScheduler: ScheduledExecutorService
) {
    private val isApplyingConfig = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingLock = Any()
    private var pendingConfig: AppConfig? = null
    private var pendingReloadStored = false
    private var httpServer: HttpServer? = null
    private var legacyMode = false
    private lateinit var preferences: Preferences

    fun init(prefs: Preferences) {
        preferences = prefs
    }

    fun applyConfig(config: AppConfig) {
        applyConfigInternalAsync(config, onComplete = null)
    }

    /**
     * 应用配置并同步等待完成，返回错误信息（null 表示成功）。
     */
    fun applyConfigAndAwait(config: AppConfig, timeoutMs: Long = 15_000L): String? {
        val latch = java.util.concurrent.CountDownLatch(1)
        var resultError: String? = null
        val accepted =
            applyConfigInternalAsync(config) { error ->
                resultError = error
                latch.countDown()
            }
        if (!accepted) {
            return "配置正在应用中，请稍后重试"
        }
        val finished = latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            return "应用配置超时 (${timeoutMs}ms)"
        }
        return resultError
    }

    private fun applyConfigInternalAsync(
        config: AppConfig,
        onComplete: ((String?) -> Unit)?,
    ): Boolean {
        if (service.isDestroyedFlag) {
            return false
        }
        if (!isApplyingConfig.compareAndSet(false, true)) {
            if (onComplete == null) {
                synchronized(pendingLock) {
                    pendingConfig = config
                    pendingReloadStored = false
                }
                LogManager.logDebug("CONFIG", "Config application in progress, queued latest config for replay")
                return true
            }
            LogManager.logDebug("CONFIG", "Config application already in progress, skipping duplicate")
            return false
        }
        ForwardService.isStarting = true
        ForwardService.notifyStatsChanged()

        try {
            appScheduler.execute {
                var error: String? = null
                try {
                    error = applyConfigInternal(config)
                } finally {
                    isApplyingConfig.set(false)
                    ForwardService.isStarting = false
                    ForwardService.notifyStatsChanged()
                    onComplete?.invoke(error)
                    replayPendingConfigIfAny()
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            isApplyingConfig.set(false)
            ForwardService.isStarting = false
            ForwardService.notifyStatsChanged()
            LogManager.logWarn("CONFIG", "Scheduler already shut down, aborting config apply")
            return false
        }
        return true
    }

    private fun isSuperseded(applyGen: Long): Boolean {
        return service.isDestroyedFlag ||
            ForwardService.serviceInstance !== service ||
            ForwardService.lifecycleGeneration.get() != applyGen
    }

    private fun applyConfigInternal(config: AppConfig): String? {
        LogManager.logInfo("CONFIG", "Applying new configuration...")

        if (service.isDestroyedFlag || ForwardService.serviceInstance !== service) {
            return "服务已停止"
        }

        val applyGen = service.stopAll(preserveM2mRuntime = true)
        if (isSuperseded(applyGen)) {
            LogManager.logWarn("CONFIG", "Service superseded before initializing components, aborting config apply")
            return "服务已停止"
        }

        ForwardService.currentConfig = config
        legacyMode = false
        info.loveyu.mfca.util.network.NetworkConditionChecker.setNetworkGroups(config.networkGroups)
        info.loveyu.mfca.script.ScriptRuntime.getInstance(service).syncConfigScripts(
            config.scripts,
            config.plugin.downloadProxy,
        )
        // 经 Syncthing 单线程串行生命周期队列异步同步，消除与停服收口并发乱序竞态
        info.loveyu.mfca.syncthing.SyncthingPluginManager.syncFromAppConfigAsync(
            context = service.applicationContext,
            appConfig = config,
            shouldProceed = { !service.isDestroyedFlag && ForwardService.serviceInstance === service },
        )
        val m2mSyncAction =
            M2mManager.initialize(
                service,
                config.inputs.m2m,
                config.plugin.m2mCore,
                config.plugin.downloadProxy,
                config.appMatchProfiles,
            )
        when (m2mSyncAction) {
            M2mManager.ConfigSyncAction.STOP -> {
                LogManager.logInfo("CONFIG", "New config removed all m2m candidates, stopping MfcaM2mService")
                M2mManager.setEnabled(false)
                runCatching { service.stopService(Intent(service, MfcaM2mService::class.java)) }
            }
            M2mManager.ConfigSyncAction.RESTART -> {
                if (M2mManager.state.value.isEnabled) {
                    LogManager.logInfo("CONFIG", "Active m2m config changed in main config reload, restarting MfcaM2mService")
                    runCatching { MfcaM2mService.sync(service, forceRestart = true) }
                }
            }
            M2mManager.ConfigSyncAction.NONE -> Unit
        }

        try {
            LogManager.logDebug("CONFIG", "Initializing links...")
            LinkManager.setContext(service)
            LinkManager.initialize(config)

            LogManager.logDebug("CONFIG", "Initializing queues...")
            QueueManager.initialize(service, config)

            LogManager.logDebug("CONFIG", "Initializing outputs...")
            OutputManager.initialize(service, config)

            val ruleEngine = RuleEngine(config, service) {
                ForwardService.incrementForwarded()
                ForwardService.notifyStatsChanged()
            }
            service.ruleEngineRef = ruleEngine
            DeadLetterHandler.initialize(service.applicationContext, config.deadLetter) { msg ->
                service.ruleEngineRef?.processDeadLetter(msg)
            }

            InputManager.setContext(service)
            InputManager.initialize(config) { message ->
                service.handleMessage(message)
            }

            // 停机/新实例已介入时立即中止；仅当没有新实例接管时才清理全局组件，避免误杀新实例
            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped during config apply, aborting start")
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return "服务已停止"
            }

            LinkManager.connectAll()
            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped during link connect, aborting start")
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return "服务已停止"
            }

            QueueManager.startAll()
            InputManager.startAll()

            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped after starting components, cleaning up")
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return "服务已停止"
            }

            tickController.updateConfigIntervals(
                normalIntervalMs = config.scheduler.effectiveTickInterval.millis,
                chargingIntervalMs = config.scheduler.effectiveChargingTickInterval.millis
            )
            service.wakeLockTimeoutMs = config.scheduler.wakeLockTimeout.millis
            service.wifiLockTimeoutMs = config.scheduler.wifiLockTimeout.millis

            ForwardService.isRunning = true
            service.resetTickCount()
            ForwardService.refreshStats()
            service.saveStatus()
            acquireLocks()
            LogManager.logInfo("CONFIG", "Configuration applied successfully. Service started.")
            service.updateNotification()
            return null
        } catch (e: Exception) {
            LogManager.logError("CONFIG", "Failed to apply config: ${e.message}")
            e.printStackTrace()
            // 清理部分初始化成功的组件，避免残留僵尸连接/线程；已被新实例接管时不误杀全局单例
            if (ForwardService.serviceInstance === service || ForwardService.serviceInstance == null) {
                runCatching { service.stopAll() }
            }
            if (ForwardService.serviceInstance === service || ForwardService.serviceInstance == null) {
                ForwardService.isRunning = false
                ForwardService.onStartFailed?.invoke("启动失败: ${e.message}")
            }
            return e.message ?: e::class.java.simpleName
        }
    }

    fun startWithStoredConfig(): Boolean {
        if (service.isDestroyedFlag) return false
        if (!isApplyingConfig.compareAndSet(false, true)) {
            synchronized(pendingLock) {
                if (pendingConfig == null) pendingReloadStored = true
            }
            LogManager.logDebug("CONFIG", "Config application in progress, queued stored config reload")
            return true
        }
        ForwardService.isStarting = true
        ForwardService.notifyStatsChanged()
        try {
            appScheduler.execute {
                try {
                    val savedConfig = preferences.loadFullConfig()
                    if (savedConfig != null && savedConfig.isNotBlank()) {
                        val config = ConfigLoader.loadConfig(savedConfig)
                        applyConfigInternal(config)
                    } else {
                        ForwardService.isRunning = false
                        LogManager.logInfo("SERVICE", "No valid config found, service not started")
                    }
                } catch (e: Exception) {
                    ForwardService.isRunning = false
                    LogManager.logWarn("CONFIG", "Failed to load saved config: ${e.message}")
                } finally {
                    isApplyingConfig.set(false)
                    ForwardService.isStarting = false
                    ForwardService.notifyStatsChanged()
                    replayPendingConfigIfAny()
                }
            }
            return true
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            isApplyingConfig.set(false)
            ForwardService.isStarting = false
            ForwardService.notifyStatsChanged()
            LogManager.logWarn("CONFIG", "Scheduler already shut down, aborting stored config load")
            return false
        }
    }

    private fun replayPendingConfigIfAny() {
        if (service.isDestroyedFlag) return
        val nextCfg: AppConfig?
        val reloadStored: Boolean
        synchronized(pendingLock) {
            nextCfg = pendingConfig
            reloadStored = pendingReloadStored
            pendingConfig = null
            pendingReloadStored = false
        }
        when {
            nextCfg != null -> applyConfigInternalAsync(nextCfg, onComplete = null)
            reloadStored -> startWithStoredConfig()
        }
    }

    fun startLegacyMode() {
        if (legacyMode) return
        startLegacyModeInternal()
    }

    private fun startLegacyModeInternal() {
        val port = preferences.port
        httpServer = HttpServer(port) { body ->
            if (!ForwardService.isReceivingEnabled) return@HttpServer

            ForwardService.receivedCount++
            ForwardService.notifyStatsChanged()

            val target = preferences.forwardTarget
            if (target.isNotEmpty() && ForwardService.isForwardingEnabled) {
                MessageForwarder.forward(target, body) { success ->
                    if (success) {
                        ForwardService.forwardedCount++
                        ForwardService.notifyStatsChanged()
                    }
                }
            }
        }
        httpServer?.startServer()
        ForwardService.isRunning = true
        service.saveStatus()
        acquireLocks()
        LogManager.logInfo("SERVICE", "Legacy mode started on port $port")
    }

    fun stopLegacyMode() {
        httpServer?.stopServer()
        httpServer = null
        ForwardService.isRunning = false
        ForwardService.receivedCount = 0
        ForwardService.forwardedCount = 0
    }

    private fun acquireLocks() {
        lockController.acquireLocks(
            wakeEnabled = ForwardService.isWakeLockEnabled,
            wifiEnabled = ForwardService.isWifiLockEnabled,
            wakeTimeoutMs = service.wakeLockTimeoutMs,
            wifiTimeoutMs = service.wifiLockTimeoutMs,
            onWakeAutoRelease = { service.onWakeLockAutoReleased() },
            onWifiAutoRelease = { service.onWifiLockAutoReleased() }
        )
    }

    fun stop() {
        stopLegacyMode()
    }
}

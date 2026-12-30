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
    private val pendingLock = Any()
    private var applying = false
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
        synchronized(pendingLock) {
            if (applying) {
                if (onComplete == null) {
                    pendingConfig = config
                    pendingReloadStored = false
                    LogManager.logDebug("CONFIG", "Config application in progress, queued latest config for replay")
                    return true
                }
                LogManager.logDebug("CONFIG", "Config application already in progress, skipping duplicate")
                return false
            }
            applying = true
            ForwardService.isStarting = true
        }
        ForwardService.notifyStatsChanged()
        return scheduleApplyTask(config = config, reloadStored = false, onComplete = onComplete)
    }

    private fun scheduleApplyTask(
        config: AppConfig?,
        reloadStored: Boolean,
        onComplete: ((String?) -> Unit)?,
    ): Boolean {
        try {
            appScheduler.execute {
                var error: String? = null
                try {
                    if (config != null) {
                        error = applyConfigInternal(config)
                    } else if (reloadStored) {
                        val savedConfig = preferences.loadFullConfig()
                        if (savedConfig != null && savedConfig.isNotBlank()) {
                            applyConfigInternal(ConfigLoader.loadConfig(savedConfig))
                        } else {
                            ForwardService.isRunning = false
                            LogManager.logInfo("SERVICE", "No valid config found, service not started")
                        }
                    }
                } catch (e: Exception) {
                    if (reloadStored) {
                        ForwardService.isRunning = false
                        LogManager.logWarn("CONFIG", "Failed to load saved config: ${e.message}")
                    } else {
                        error = e.message ?: e::class.java.simpleName
                    }
                } finally {
                    val nextTask: Pair<AppConfig?, Boolean>? =
                        synchronized(pendingLock) {
                            if (service.isDestroyedFlag) {
                                applying = false
                                pendingConfig = null
                                pendingReloadStored = false
                                ForwardService.isStarting = false
                                null
                            } else {
                                val nextCfg = pendingConfig
                                val nextReload = pendingReloadStored
                                pendingConfig = null
                                pendingReloadStored = false
                                if (nextCfg != null || nextReload) {
                                    nextCfg to nextReload
                                } else {
                                    applying = false
                                    ForwardService.isStarting = false
                                    null
                                }
                            }
                        }
                    ForwardService.notifyStatsChanged()
                    onComplete?.invoke(error)
                    if (nextTask != null) {
                        scheduleApplyTask(config = nextTask.first, reloadStored = nextTask.second, onComplete = null)
                    }
                }
            }
            return true
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            synchronized(pendingLock) {
                applying = false
                ForwardService.isStarting = false
            }
            ForwardService.notifyStatsChanged()
            LogManager.logWarn("CONFIG", "Scheduler already shut down, aborting config apply")
            return false
        }
    }

    private fun isSuperseded(applyGen: Long): Boolean {
        return service.isDestroyedFlag ||
            ForwardService.serviceInstance !== service ||
            ForwardService.lifecycleGeneration.get() != applyGen
    }

    private fun applyConfigInternal(config: AppConfig): String? = synchronized(ForwardService.configApplyLock) {
        LogManager.logInfo("CONFIG", "Applying new configuration...")

        if (service.isDestroyedFlag || ForwardService.serviceInstance !== service) {
            return@synchronized "服务已停止"
        }

        val applyGen = service.stopAll(preserveM2mRuntime = true)
        if (isSuperseded(applyGen)) {
            LogManager.logWarn("CONFIG", "Service superseded before initializing components, aborting config apply")
            return@synchronized "服务已停止"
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
            shouldProceed = { !isSuperseded(applyGen) },
        )
        val m2mSyncAction =
            M2mManager.initialize(
                service,
                config.inputs.m2m,
                config.plugin.m2mCore,
                config.plugin.downloadProxy,
                config.appMatchProfiles,
                config.m2mDns,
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

            // 停机/新实例已介入时立即中止；先无条件关闭本实例创建的 RuleEngine 防线程泄漏，仅当无新实例接管时再清全局单例
            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped during config apply, aborting start")
                if (service.ruleEngineRef === ruleEngine) {
                    service.ruleEngineRef = null
                    runCatching { ruleEngine.shutdown() }
                }
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return@synchronized "服务已停止"
            }

            LinkManager.connectAll()
            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped during link connect, aborting start")
                if (service.ruleEngineRef === ruleEngine) {
                    service.ruleEngineRef = null
                    runCatching { ruleEngine.shutdown() }
                }
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return@synchronized "服务已停止"
            }

            QueueManager.startAll()
            InputManager.startAll()

            if (isSuperseded(applyGen)) {
                LogManager.logWarn("CONFIG", "Service stopped after starting components, cleaning up")
                if (service.ruleEngineRef === ruleEngine) {
                    service.ruleEngineRef = null
                    runCatching { ruleEngine.shutdown() }
                }
                if (ForwardService.serviceInstance == null) {
                    service.stopAll(expectedGen = ForwardService.lifecycleGeneration.get())
                }
                return@synchronized "服务已停止"
            }

            tickController.updateConfigIntervals(
                normalIntervalMs = config.scheduler.effectiveTickInterval.millis,
                chargingIntervalMs = config.scheduler.effectiveChargingTickInterval.millis
            )
            service.wakeLockTimeoutMs = config.scheduler.wakeLockTimeout.millis
            service.wifiLockTimeoutMs = config.scheduler.wifiLockTimeout.millis

            ForwardService.isRunning = true
            // 补登记在 isRunning=false 窗口内已完成建连的 MQTT/WS 链路 Doze 保活闹钟
            tickController.refreshLinkWakeup()
            service.resetTickCount()
            ForwardService.refreshStats()
            service.saveStatus()
            acquireLocks()
            LogManager.logInfo("CONFIG", "Configuration applied successfully. Service started.")
            service.updateNotification()
            null
        } catch (e: Exception) {
            LogManager.logError("CONFIG", "Failed to apply config: ${e.message}")
            e.printStackTrace()
            // 清理本实例创建的 RuleEngine 与部分初始化成功的组件，避免残留僵尸连接/线程；已被新实例接管时不误杀全局单例
            service.ruleEngineRef?.let { engine ->
                service.ruleEngineRef = null
                runCatching { engine.shutdown() }
            }
            if (ForwardService.serviceInstance === service || ForwardService.serviceInstance == null) {
                runCatching { service.stopAll() }
            }
            if (ForwardService.serviceInstance === service || ForwardService.serviceInstance == null) {
                ForwardService.isRunning = false
                ForwardService.onStartFailed?.invoke("启动失败: ${e.message}")
            }
            e.message ?: e::class.java.simpleName
        }
    }

    fun startWithStoredConfig(forceReload: Boolean = true): Boolean {
        if (service.isDestroyedFlag) return false
        synchronized(pendingLock) {
            if (applying) {
                if (forceReload && pendingConfig == null) {
                    pendingReloadStored = true
                    LogManager.logDebug("CONFIG", "Config application in progress, queued stored config reload")
                } else {
                    LogManager.logDebug("CONFIG", "Config application already in progress, skipping duplicate start")
                }
                return true
            }
            applying = true
            ForwardService.isStarting = true
        }
        ForwardService.notifyStatsChanged()
        return scheduleApplyTask(config = null, reloadStored = true, onComplete = null)
    }

    fun startLegacyMode() {
        if (legacyMode) return
        startLegacyModeInternal()
    }

    private fun startLegacyModeInternal() {
        val port = preferences.port
        httpServer = HttpServer(port) { body ->
            if (!ForwardService.isReceivingEnabled) return@HttpServer

            ForwardService.incrementReceived()
            ForwardService.notifyStatsChanged()

            val target = preferences.forwardTarget
            if (target.isNotEmpty() && ForwardService.isForwardingEnabled) {
                MessageForwarder.forward(target, body) { success ->
                    if (success) {
                        ForwardService.incrementForwarded()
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

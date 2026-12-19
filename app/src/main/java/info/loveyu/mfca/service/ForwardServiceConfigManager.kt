package info.loveyu.mfca.service

import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.pipeline.core.RuleEngine
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.server.HttpServer
import info.loveyu.mfca.server.MessageForwarder
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.m2m.core.M2mManager
import java.util.concurrent.ScheduledExecutorService

internal class ForwardServiceConfigManager(
    private val service: ForwardService,
    private val tickController: ForwardServiceTickController,
    private val lockController: ForwardServiceLockController,
    private val appScheduler: ScheduledExecutorService
) {
    private val isApplyingConfig = java.util.concurrent.atomic.AtomicBoolean(false)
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
            LogManager.logDebug("CONFIG", "Config application already in progress, skipping duplicate")
            return false
        }
        ForwardService.isStarting = true
        ForwardService.onStatsChanged?.invoke()

        try {
            appScheduler.execute {
                var error: String? = null
                try {
                    error = applyConfigInternal(config)
                } finally {
                    isApplyingConfig.set(false)
                    ForwardService.isStarting = false
                    ForwardService.onStatsChanged?.invoke()
                    onComplete?.invoke(error)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            isApplyingConfig.set(false)
            ForwardService.isStarting = false
            ForwardService.onStatsChanged?.invoke()
            LogManager.logWarn("CONFIG", "Scheduler already shut down, aborting config apply")
            return false
        }
        return true
    }

    private fun applyConfigInternal(config: AppConfig): String? {
        LogManager.logInfo("CONFIG", "Applying new configuration...")

        if (service.isDestroyedFlag) {
            return "服务已停止"
        }

        service.stopAll()
        val applyGen = service.lifecycleGeneration.get()

        ForwardService.currentConfig = config
        legacyMode = false
        M2mManager.initialize(service, config.inputs.m2m, config.plugin.m2mCore, config.plugin.downloadProxy)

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
                ForwardService.onStatsChanged?.invoke()
            }
            service.ruleEngineRef = ruleEngine
            DeadLetterHandler.initialize(service.applicationContext, config.deadLetter) { msg ->
                service.ruleEngineRef?.processDeadLetter(msg)
            }

            InputManager.setContext(service)
            InputManager.initialize(config) { message ->
                service.handleMessage(message)
            }

            // 停机/新停服代次已介入时立即中止并清理，防止已停止的服务复活与锁泄漏
            if (service.isDestroyedFlag || service.lifecycleGeneration.get() != applyGen) {
                LogManager.logWarn("CONFIG", "Service stopped during config apply, cleaning up")
                service.stopAll()
                return "服务已停止"
            }

            LinkManager.connectAll()
            QueueManager.startAll()
            InputManager.startAll()

            if (service.isDestroyedFlag || service.lifecycleGeneration.get() != applyGen) {
                LogManager.logWarn("CONFIG", "Service stopped after starting components, cleaning up")
                service.stopAll()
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
            // 清理部分初始化成功的组件，避免残留僵尸连接/线程
            runCatching { service.stopAll() }
            ForwardService.isRunning = false
            ForwardService.onStartFailed?.invoke("启动失败: ${e.message}")
            return e.message ?: e::class.java.simpleName
        }
    }

    fun startWithStoredConfig(): Boolean {
        if (service.isDestroyedFlag) return false
        if (!isApplyingConfig.compareAndSet(false, true)) {
            LogManager.logDebug("CONFIG", "Config application already in progress, skipping duplicate")
            return true
        }
        ForwardService.isStarting = true
        ForwardService.onStatsChanged?.invoke()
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
                    ForwardService.onStatsChanged?.invoke()
                }
            }
            return true
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            isApplyingConfig.set(false)
            ForwardService.isStarting = false
            ForwardService.onStatsChanged?.invoke()
            LogManager.logWarn("CONFIG", "Scheduler already shut down, aborting stored config load")
            return false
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
            ForwardService.onStatsChanged?.invoke()

            val target = preferences.forwardTarget
            if (target.isNotEmpty() && ForwardService.isForwardingEnabled) {
                MessageForwarder.forward(target, body) { success ->
                    if (success) {
                        ForwardService.forwardedCount++
                        ForwardService.onStatsChanged?.invoke()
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

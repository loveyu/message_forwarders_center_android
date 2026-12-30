package info.loveyu.mfca.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.pipeline.core.RuleEngine
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.receiver.ServiceWatchdogJob
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.m2m.core.M2mManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

class ForwardService : Service() {

    companion object {
        const val CHANNEL_ID = "forward_service_status_channel_v2"
        const val LINK_ERROR_CHANNEL_ID = "link_error_channel"
        const val LINK_ERROR_GROUP_ID = "link_error_group"
        const val NOTIFICATION_ID = 1
        const val ACTION_INIT = "info.loveyu.mfca.action.INIT"
        const val ACTION_START = "info.loveyu.mfca.action.START"
        const val ACTION_STOP = "info.loveyu.mfca.action.STOP"
        const val ACTION_TOGGLE_RECEIVE = "info.loveyu.mfca.action.TOGGLE_RECEIVE"
        const val ACTION_TOGGLE_FORWARD = "info.loveyu.mfca.action.TOGGLE_FORWARD"
        const val ACTION_RELOAD_CONFIG = "info.loveyu.mfca.action.RELOAD_CONFIG"
        const val ACTION_TOGGLE_WAKELOCK = "info.loveyu.mfca.action.TOGGLE_WAKELOCK"
        const val ACTION_TOGGLE_WIFILOCK = "info.loveyu.mfca.action.TOGGLE_WIFILOCK"

        /**
         * 由外部事件触发一次提前 tick（网络变更、前后台切换等）。
         * 仅当距上次 tick 超过最小间隔时才执行，执行后重置周期定时器。
         */
        fun triggerTick() {
            serviceInstance?.doTriggerTick()
        }

        /** 异步链路建连完成后立即按最短保活延迟刷新 Doze 唤醒闹钟，避免命中 5s tick 节流丢失保活。 */
        fun refreshLinkWakeup() {
            serviceInstance?.tickController?.refreshLinkWakeup()
        }

        // 进程级配置应用串行锁，避免 onDestroy 自重启时新旧 ForwardService 实例并发篡改全局单例
        internal val configApplyLock = Any()

        @Volatile
        var isRunning = false
            internal set

        @Volatile
        var isStarting = false
            internal set

        private val receivedCounter = java.util.concurrent.atomic.AtomicInteger(0)
        private val forwardedCounter = java.util.concurrent.atomic.AtomicInteger(0)

        var receivedCount: Int
            get() = receivedCounter.get()
            internal set(value) = receivedCounter.set(value)

        var forwardedCount: Int
            get() = forwardedCounter.get()
            internal set(value) = forwardedCounter.set(value)

        internal fun incrementReceived(): Int = receivedCounter.incrementAndGet()

        internal fun incrementForwarded(): Int = forwardedCounter.incrementAndGet()

        @Volatile
        var isReceivingEnabled = true
            internal set

        @Volatile
        var isForwardingEnabled = true
            internal set

        @Volatile
        var isWakeLockEnabled = false
            internal set

        @Volatile
        var isWifiLockEnabled = false
            internal set

        // 简写首字母统计
        @Volatile
        var linkCount = 0
            internal set

        @Volatile
        var inputCount = 0
            internal set

        @Volatile
        var outputCount = 0
            internal set

        private val _statsVersion = MutableStateFlow(0L)
        val statsVersion: StateFlow<Long> = _statsVersion.asStateFlow()

        @Volatile
        var onStatsChanged: (() -> Unit)? = null
        @Volatile
        var onStartFailed: ((String) -> Unit)? = null

        internal fun notifyStatsChanged() {
            _statsVersion.update { it + 1L }
            onStatsChanged?.invoke()
        }

        @Volatile
        var serviceInstance: ForwardService? = null
            internal set

        // 进程级生命周期代次与停机锁：因为 InputManager/QueueManager/LinkManager/OutputManager/M2mManager
        // 均为全局单例，旧实例销毁线程与新实例启动线程必须共用同一代次与锁，避免旧实例清空新实例组件。
        internal val lifecycleGeneration = java.util.concurrent.atomic.AtomicLong(0L)
        internal val pendingStopCleanup = java.util.concurrent.atomic.AtomicBoolean(false)
        internal val stopLock = Any()

        private val _configFlow = MutableStateFlow<AppConfig?>(null)
        val configFlow: StateFlow<AppConfig?> = _configFlow.asStateFlow()

        // Current loaded config
        var currentConfig: AppConfig?
            get() = _configFlow.value
            internal set(value) {
                _configFlow.value = value
            }

        // Current config URL
        @Volatile
        var currentConfigUrl: String = ""

        fun isServiceAlive(): Boolean = serviceInstance != null

        fun refreshNotification() {
            serviceInstance?.updateNotification()
        }

        fun clearIconCaches() {
            serviceInstance?.ruleEngineRef?.clearEnricherCaches()
        }
    }

    internal lateinit var preferences: Preferences

    // New architecture components
    @Volatile
    var ruleEngineRef: RuleEngine? = null

    // 统一调度器：替代原来分散的 statsScheduler + configExecutor
    // 同时处理周期性 tick 和一次性 config 加载任务
    internal val appScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "fg-app-scheduler").apply { isDaemon = true }
        }
    internal val tickController by lazy { ForwardServiceTickController(this, appScheduler) }
    private val configManager by lazy { ForwardServiceConfigManager(this, tickController, lockController, appScheduler) }

    // Lock timeout from config (0 = permanent)
    @Volatile
    var wakeLockTimeoutMs: Long = 3_600_000L // default 1h
    @Volatile
    var wifiLockTimeoutMs: Long = 3_600_000L // default 1h

    @Volatile
    internal var destroyReason = "unknown"
    private val notificationDelegate by lazy { ForwardServiceNotificationDelegate(this) }
    internal val lockController by lazy { ForwardServiceLockController(this, appScheduler) }
    private val screenEventController by lazy { ForwardServiceScreenEventController(this, appScheduler) }

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        lifecycleGeneration.incrementAndGet()
        preferences = Preferences(this)
        configManager.init(preferences)
        createNotificationChannel()
        val notification = createNotification()
        try {
            notificationDelegate.startForegroundWithFallback(notification)
        } catch (e: Exception) {
            LogManager.logWarn("SERVICE", "startForeground failed, stopping self: ${e.message}")
            serviceInstance = null
            stopSelf()
            return
        }
        tickController.start()
        registerScreenEvents()
        info.loveyu.mfca.util.network.WifiEventMonitor.start(this) { event ->
            info.loveyu.mfca.script.ScriptRuntime.getInstance(this).dispatchWifiEvent(event)
        }
        info.loveyu.mfca.tools.LocalAppCheckScheduler.start(this)
        scheduleWatchdogJob()
    }

    // Ticker methods delegated to tickController
    private fun startTick() = tickController.start()
    fun doTriggerTick() = tickController.doTriggerTick()
    internal fun invalidateNotificationStatsCache() = notificationDelegate.invalidateStatsCache()

    /**
     * 动态注册系统事件广播接收器。
     * ACTION_SCREEN_ON 是受保护广播，只能动态注册。
     * 同时监听充放电事件以动态调整 tick 间隔。
     */
    private fun registerScreenEvents() {
        screenEventController.register(
            onInitialChargingDetected = { charging ->
                tickController.isCharging = charging
                tickController.tickIntervalMs = if (charging) tickController.chargingTickIntervalMs else tickController.normalTickIntervalMs
                LogManager.logDebug("SERVICE", "Initial charging state: ${tickController.isCharging}, tickInterval=${tickController.tickIntervalMs}ms")
            },
            onChargingChanged = { charging -> tickController.updateChargingState(charging) },
            onTriggerTick = { tickController.doTriggerTick() },
            onNotificationCheck = { reason -> checkNotificationPresenceNow(reason) }
        )
    }

    // Charging state update delegated to tickController

    internal fun unregisterScreenEvents() {
        screenEventController.unregister()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 前台启动失败后 stopSelf() 是异步的，框架仍可能派发排队中的 onStartCommand，直接拦截避免副作用
        if (serviceInstance !== this || isDestroyedFlag) {
            return START_NOT_STICKY
        }
        val action = intent?.action
        if (action == ACTION_STOP) {
            if (isStoppingFlag) {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            isStoppingFlag = true
            destroyReason = "user_stop"
            preferences.userStoppedBootCount = ServiceWatchdogJob.currentBootCount(this)
            // 即使 autoStart=true，用户主动停服也必须取消待触发的一次性 boot retry 任务
            ServiceWatchdogJob.cancelBootRetry(this)
            if (!preferences.autoStart) {
                cancelWatchdogJob()
            }
            val stopGen = markStoppedState()
            saveStatus()
            updateNotification()
            notifyStatsChanged()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            stopAllAsync(expectedGen = stopGen)
            return START_NOT_STICKY
        }

        // 若 ACTION_STOP 尚未走到 onDestroy 前又收到新的启动请求，必须重新进入前台并递增代次取消旧停服清理
        if (isStoppingFlag) {
            isStoppingFlag = false
            lifecycleGeneration.incrementAndGet()
            try {
                notificationDelegate.startForegroundWithFallback(createNotification())
            } catch (e: Exception) {
                LogManager.logWarn("SERVICE", "Re-entering foreground after stop failed: ${e.message}")
                isStoppingFlag = true
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }

        when (action) {
            ACTION_TOGGLE_RECEIVE -> {
                setReceivingEnabled(!isReceivingEnabled)
                return START_STICKY
            }
            ACTION_TOGGLE_FORWARD -> {
                setForwardingEnabled(!isForwardingEnabled)
                return START_STICKY
            }
            ACTION_TOGGLE_WAKELOCK -> {
                setWakeLockEnabled(!isWakeLockEnabled)
                return START_STICKY
            }
            ACTION_TOGGLE_WIFILOCK -> {
                setWifiLockEnabled(!isWifiLockEnabled)
                return START_STICKY
            }
            ACTION_RELOAD_CONFIG -> {
                configManager.startWithStoredConfig(forceReload = true)
                checkNotificationPresenceNow("reload_config")
                return START_STICKY
            }
        }

        if (action == ACTION_START) {
            preferences.userStoppedBootCount = -1
            if (isRunning || isStarting) {
                LogManager.logDebug("SERVICE", "ACTION_START ignored: service already running/starting")
                updateNotification()
                return START_STICKY
            }
            loadStatus()
            updateNotification()
            configManager.startWithStoredConfig(forceReload = false)
            return START_STICKY
        }

        // ACTION_INIT 或系统 START_STICKY 重启（intent == null）
        if (!isRunning && !isStarting) {
            loadStatus()
        }

        // startForeground 已在 onCreate 中调用，此处根据加载的状态刷新通知
        updateNotification()

        if (intent?.action == null && wasRunningBeforeRestart) {
            // Service restarted by system (START_STICKY) after being killed
            // Auto-restore previously running service
            wasRunningBeforeRestart = false
            if (!isRunning && !isStarting) {
                LogManager.logInfo("SERVICE", "Auto-restoring service after system restart")
                configManager.startWithStoredConfig(forceReload = false)
            }
        } else if (pendingStopCleanup.get() && !isRunning && !isStarting) {
            // 上一实例停机异步清理被新实例 onCreate 递增代次跳过时，由新实例补清残留全局单例
            stopAllAsync(expectedGen = lifecycleGeneration.get())
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isRunning) {
            destroyReason = "task_removed"
            LogManager.logInfo("SERVICE", "Task removed, restarting service to keep running")
            val restartIntent = Intent(this, ForwardService::class.java).apply {
                action = ACTION_START
            }
            try {
                startForegroundService(restartIntent)
            } catch (e: Exception) {
                LogManager.logWarn("SERVICE", "Task removed restart failed: ${e.message}")
                ServiceWatchdogJob.scheduleBootRetry(this)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        performOnDestroyCleanup()
        super.onDestroy()
    }

    private fun startLegacyMode() {
        configManager.startLegacyMode()
    }

    fun stopLegacyMode() {
        configManager.stopLegacyMode()
    }

    fun applyConfig(config: AppConfig) {
        configManager.applyConfig(config)
    }

    internal fun applyConfigAndAwait(config: AppConfig, timeoutMs: Long = 15_000L): String? {
        return configManager.applyConfigAndAwait(config, timeoutMs)
    }

    fun startWithStoredConfig(): Boolean {
        return configManager.startWithStoredConfig()
    }

    fun resetTickCount() {
        tickController.tickCount = 0
    }



    @Volatile
    internal var isDestroyedFlag = false

    @Volatile
    internal var isStoppingFlag = false

    @androidx.annotation.WorkerThread
    internal fun stopAll(expectedGen: Long? = null, preserveM2mRuntime: Boolean = false): Long =
        stopAllComponents(expectedGen = expectedGen, preserveM2mRuntime = preserveM2mRuntime)

    /**
     * 注册 JobScheduler 看门狗（15 分钟触发一次 [ServiceWatchdogJob]）。
     * JobService 属于 Android 12+ 明确豁免的上下文，允许启动前台服务。
     * 仅在用户主动停止服务（ACTION_STOP）时取消，崩溃后仍能自动重启。
     */
    private fun scheduleWatchdogJob() {
        ServiceWatchdogJob.schedule(this)
    }

    private fun cancelWatchdogJob() {
        ServiceWatchdogJob.cancel(this)
    }

    @Volatile
    internal var wasRunningBeforeRestart = false

    private fun createNotificationChannel() {
        notificationDelegate.createNotificationChannels()
    }

    private fun createNotification(): Notification {
        return notificationDelegate.createNotification()
    }

    fun updateNotification() {
        notificationDelegate.updateNotification()
    }

    fun checkNotificationPresenceNow(reason: String) {
        tickController.lastNotificationPresenceCheckMs = info.loveyu.mfca.util.MonotonicClock.elapsedRealtimeMs()
        LogManager.logDebug("SERVICE", "Checking foreground notification presence: $reason")
        updateNotification()
    }
}

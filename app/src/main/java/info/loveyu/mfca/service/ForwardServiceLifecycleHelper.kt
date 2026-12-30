package info.loveyu.mfca.service

import android.app.Service
import android.content.Intent
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.queue.QueueManager
import info.loveyu.mfca.receiver.ServiceWatchdogJob
import info.loveyu.mfca.util.LogManager

/**
 * [ForwardService] 停机、销毁自重启与全局组件代次清理辅助。
 */
internal fun ForwardService.markStoppedState(): Long {
    val gen = ForwardService.lifecycleGeneration.incrementAndGet()
    ForwardService.pendingStopCleanup.set(true)
    tickController.cancelEarlyTick()
    ForwardService.isRunning = false
    ForwardService.isStarting = false
    ForwardService.receivedCount = 0
    ForwardService.forwardedCount = 0
    return gen
}

/** 后台线程异步执行阻塞型停机清理（如 MQTT disconnect），避免主线程等待连接锁引发 ANR。 */
internal fun ForwardService.stopAllAsync(expectedGen: Long) {
    Thread({ stopAll(expectedGen = expectedGen) }, "forward-service-stop").apply {
        isDaemon = true
        start()
    }
}

internal fun ForwardService.stopAllComponents(
    expectedGen: Long? = null,
    preserveM2mRuntime: Boolean = false,
): Long {
    synchronized(ForwardService.stopLock) {
        if (expectedGen != null && ForwardService.lifecycleGeneration.get() != expectedGen) {
            LogManager.logDebug(
                "SERVICE",
                "Skipping stale stopAll (expectedGen=$expectedGen, currentGen=${ForwardService.lifecycleGeneration.get()})",
            )
            return ForwardService.lifecycleGeneration.get()
        }
        val newGen = ForwardService.lifecycleGeneration.incrementAndGet()
        ForwardService.pendingStopCleanup.set(false)
        InputManager.clear()
        // 先停止规则引擎并清空队列，再断开连接与清理输出表，避免在途消费者命中已清空 OutputManager 丢消息
        ruleEngineRef?.shutdown()
        ruleEngineRef = null
        QueueManager.clear()
        LinkManager.clear()
        OutputManager.clear()
        if (!preserveM2mRuntime) {
            runCatching {
                stopService(Intent(applicationContext, info.loveyu.mfca.m2m.service.MfcaM2mService::class.java))
            }
            M2mManager.clear()
            info.loveyu.mfca.syncthing.SyncthingPluginManager.stopOnHostServiceShutdown(applicationContext)
            info.loveyu.mfca.shell.CliPluginManager.stopOnHostServiceShutdown(applicationContext)
        }
        releaseLocks()
        tickController.cancelEarlyTick()
        ForwardService.isRunning = false
        ForwardService.isStarting = false
        ForwardService.receivedCount = 0
        ForwardService.forwardedCount = 0
        DeadLetterHandler.clear()
        LogManager.logInfo("SERVICE", "All components stopped")
        return newGen
    }
}

internal fun ForwardService.performOnDestroyCleanup() {
    val wasRunning = ForwardService.isRunning
    val finalDestroyReason =
        when {
            destroyReason != "unknown" -> destroyReason
            wasRunning -> "destroyed_while_running"
            else -> "destroyed_after_stop"
        }
    LogManager.logWarn(
        "SERVICE",
        "onDestroy invoked, reason=$finalDestroyReason, running=$wasRunning",
    )
    writeDestroyExitEvent(wasRunning = wasRunning, finalDestroyReason = finalDestroyReason)
    LogManager.flushAndSync()
    isDestroyedFlag = true
    val stopGen = ForwardService.lifecycleGeneration.incrementAndGet()
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    unregisterScreenEvents()
    info.loveyu.mfca.util.network.WifiEventMonitor.stop()
    info.loveyu.mfca.tools.LocalAppCheckScheduler.stop(this)
    if (ForwardService.serviceInstance === this) {
        ForwardService.serviceInstance = null
    }
    tickController.stop()
    appScheduler.shutdownNow()
    // 主线程同步释放当前实例持有的 WakeLock/WifiLock 与实例私有的 RuleEngine，防止自重启后新代次跳过 stopAllAsync 造成线程与锁泄漏
    ruleEngineRef?.shutdown()
    ruleEngineRef = null
    releaseLocks()
    markStoppedState()
    val finalStopGen = ForwardService.lifecycleGeneration.get()
    stopAllAsync(expectedGen = maxOf(stopGen, finalStopGen))
    // 自重启：仅在被系统强杀时尝试，用户主动停止时 wasRunning=false 跳过
    if (wasRunning) {
        try {
            startForegroundService(Intent(this, ForwardService::class.java))
            LogManager.logInfo("SERVICE", "Self-restart triggered in onDestroy")
            LogManager.flushAndSync()
        } catch (e: Exception) {
            LogManager.logWarn("SERVICE", "Self-restart in onDestroy failed: ${e.message}")
            ServiceWatchdogJob.scheduleBootRetry(this)
            LogManager.writeExitEventSync(
                ctx = this,
                event = "forward-service-restart-failed",
                reason = e.message ?: "unknown",
                throwable = e,
                extras = mapOf("destroyReason" to finalDestroyReason),
            )
        }
    }
}

package info.loveyu.mfca.input.appmonitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import info.loveyu.mfca.config.models.AppMonitorInputConfig
import info.loveyu.mfca.config.models.AppMonitorPopupConfig
import info.loveyu.mfca.config.models.AppMonitorTargetConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.input.notification.NotificationCaptureService
import info.loveyu.mfca.tools.AppCheckNotificationHelper
import info.loveyu.mfca.tools.AppCheckTargetResult
import info.loveyu.mfca.tools.AppRuntimeCheckTool
import info.loveyu.mfca.ui.popup.PopupManager
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * 后台程序运行状态监控输入源：
 * - 按各目标配置的巡检周期在后台调用 [AppRuntimeCheckTool] 执行探针检查；
 * - 按目标的 [AppMonitorPopupConfig] 触发后台弹窗（支持异常复弹、恢复提示、定期状态播报、打开应用、立即重检、暂缓静音）；
 * - 按 `emitEvent` 策略将结构化事件送入规则引擎，支持转发到 MQTT / HTTP / 通知等输出。
 */
internal class AppMonitorInput(
    private val context: Context,
    internal val config: AppMonitorInputConfig,
) : InputSource {

    companion object {
        private const val TAG = "APP_MONITOR"
        private const val INITIAL_DELAY_MS = 2_000L
    }

    override val inputName: String = config.name
    override val inputType: InputType = InputType.appMonitor

    @Volatile
    private var running = false
    private val lifecycleLock = Any()
    private var messageListener: ((InputMessage) -> Unit)? = null
    private var scheduler: ScheduledExecutorService? = null
    @Volatile private var popupExecutor: ExecutorService? = null
    private val states = ConcurrentHashMap<String, AppMonitorTargetState>()
    private val popupInFlight = ConcurrentHashMap<String, AtomicBoolean>()

    override fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            val sched =
                Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "app-monitor-$inputName").apply { isDaemon = true }
                }
            val popExec =
                ThreadPoolExecutor(
                    1,
                    4,
                    60L,
                    TimeUnit.SECONDS,
                    LinkedBlockingQueue(16),
                    { r -> Thread(r, "app-monitor-popup-$inputName").apply { isDaemon = true } },
                )
            scheduler = sched
            popupExecutor = popExec
            AppMonitorRegistry.register(this)

            val enabledTargets = config.targets.filter { it.enabled }
            if (enabledTargets.any { it.checkNotification && it.packageName.isNotBlank() }) {
                NotificationCaptureService.requestRebindIfNeeded(context)
            }
            enabledTargets.forEachIndexed { idx, target ->
                val intervalMs = target.effectiveCheckIntervalMs(config.checkIntervalMs)
                // 多个目标轻微错峰 300ms，避免启动瞬间集中 IO/TCP 探活
                val initialDelay = INITIAL_DELAY_MS + idx * 300L
                sched.scheduleWithFixedDelay(
                    {
                        if (!running) return@scheduleWithFixedDelay
                        runCatching { checkTargetOnce(target, triggerPopupByPolicy = true) }
                            .onFailure { e ->
                                LogManager.logWarn(TAG, "[$inputName/${target.id}] 巡检异常: ${e.message}")
                            }
                    },
                    initialDelay,
                    intervalMs,
                    TimeUnit.MILLISECONDS,
                )
            }
            LogManager.logInfo(
                TAG,
                "[$inputName] AppMonitorInput started: targets=${enabledTargets.size}/${config.targets.size}, defaultInterval=${config.checkIntervalMs / 1000}s",
            )
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            if (!running) return
            running = false
            AppMonitorRegistry.unregister(this)
            scheduler?.shutdownNow()
            scheduler = null
            popupExecutor?.shutdownNow()
            popupExecutor = null
            popupInFlight.clear()
            config.targets.forEach { target ->
                AppCheckNotificationHelper.cancel(context, monitorNotifKey(target.id))
            }
            LogManager.logDebug(TAG, "[$inputName] AppMonitorInput stopped")
        }
    }

    override fun isRunning(): Boolean = running

    override fun getError(): String? {
        val problems =
            config.targets.mapNotNull { target ->
                if (!target.enabled) return@mapNotNull null
                val res = states[target.id]?.lastResult ?: return@mapNotNull null
                if (res.status == "healthy") return@mapNotNull null
                val prefix = if (res.invalidTarget) "[失效] " else ""
                "$prefix${target.name}: ${res.summary}"
            }
        return problems.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    // ── 手动测试与外部查询 ──

    /** 立即检查指定目标并更新状态；可选是否忽略弹窗策略直接展示一次最新状态弹窗。 */
    fun triggerManualRecheck(targetId: String, forcePopup: Boolean = false): AppCheckTargetResult? {
        val target = config.targets.firstOrNull { it.id == targetId } ?: return null
        val result = checkTargetOnce(target, triggerPopupByPolicy = !forcePopup)
        if (forcePopup) {
            val popupCfg = target.popup ?: AppMonitorPopupConfig(enabled = true)
            val kind =
                if (result.status == "healthy") AppMonitorPopupKind.ONLINE else AppMonitorPopupKind.WARNING
            dispatchPopupAsync(target, popupCfg, result, kind, recordPopupState = false)
        }
        return result
    }

    /** 手动测试弹窗（支持指定 warning 或 online 文案，使用最新探测结果并实时刷新探针）。 */
    fun triggerTestPopup(targetId: String, kind: AppMonitorPopupKind): AppCheckTargetResult? {
        val target = config.targets.firstOrNull { it.id == targetId } ?: return null
        val result = probeTarget(target)
        val popupCfg = target.popup ?: AppMonitorPopupConfig(enabled = true)
        dispatchPopupAsync(target, popupCfg, result, kind, recordPopupState = false)
        return result
    }

    /** 解除指定目标的暂缓静音状态。 */
    fun clearSnooze(targetId: String): Boolean {
        val target = config.targets.firstOrNull { it.id == targetId } ?: return false
        states.compute(target.id) { _, prev ->
            (prev ?: AppMonitorTargetState()).copy(snoozedUntilMs = 0L)
        }
        AppMonitorRegistry.notifyStateChanged()
        LogManager.logInfo(TAG, "[$inputName/${target.id}] 已解除暂缓静音")
        return true
    }

    /** 导出当前输入源下所有目标的运行时状态快照（供 App 工具页、Web 控制台与 Debug API 展示）。 */
    fun buildSnapshotJson(nowMs: Long = System.currentTimeMillis()): JSONObject {
        val items = JSONArray()
        config.targets.forEach { target ->
            val st = states[target.id] ?: AppMonitorTargetState()
            val snoozeRemainingSec = ((st.snoozedUntilMs - nowMs) / 1000L).coerceAtLeast(0L)
            val popup = target.popup
            items.put(
                JSONObject().apply {
                    put("inputName", inputName)
                    put("id", target.id)
                    put("name", target.name)
                    put("packageName", target.packageName)
                    put("enabled", target.enabled)
                    put("checkIntervalSec", target.effectiveCheckIntervalMs(config.checkIntervalMs) / 1000L)
                    put("emitEvent", target.emitEvent.name.lowercase())
                    put("failureThreshold", target.failureThreshold)
                    put("notifyOnError", target.notifyOnError)
                    put("popupEnabled", popup?.enabled == true)
                    put("popupMode", popup?.mode?.name?.lowercase() ?: "disabled")
                    put("repeatIntervalSec", (popup?.repeatIntervalMs ?: 0L) / 1000L)
                    put("notifyOnRecover", popup?.notifyOnRecover ?: false)
                    put("snoozeDurationSec", (popup?.snoozeDurationMs ?: 0L) / 1000L)
                    put("lastStatus", st.lastStatus ?: JSONObject.NULL)
                    put("lastCheckAtMs", st.lastCheckAtMs)
                    put("lastPopupAtMs", st.lastPopupAtMs)
                    put("lastPopupKind", st.lastPopupKind?.wireValue ?: JSONObject.NULL)
                    put("snoozedUntilMs", st.snoozedUntilMs)
                    put("snoozeRemainingSec", snoozeRemainingSec)
                    put("consecutiveAbnormalCount", st.consecutiveAbnormalCount)
                    put("lastResult", st.lastResult?.toJson() ?: JSONObject.NULL)
                },
            )
        }
        return JSONObject().apply {
            put("inputName", inputName)
            put("running", running)
            put("defaultCheckIntervalSec", config.checkIntervalMs / 1000L)
            put("targetCount", config.targets.size)
            put("targets", items)
        }
    }

    // ── 核心巡检与弹窗闭环 ──

    private fun checkTargetOnce(
        target: AppMonitorTargetConfig,
        triggerPopupByPolicy: Boolean,
    ): AppCheckTargetResult {
        val result = probeTarget(target)
        // 停服/热重载期间在途探针返回时立即丢弃，防止复活已清理的状态与状态栏通知
        if (!running) return result
        val nowMs = result.checkedAtMs
        var prevStatus: String? = null
        var decidedPopup: AppMonitorPopupKind? = null
        var shouldPostStatusNotif = false
        var shouldRecoverStatusNotif = false

        states.compute(target.id) { _, existing ->
            val prev = existing ?: AppMonitorTargetState()
            prevStatus = prev.lastStatus
            val reachedThreshold =
                AppMonitorPolicy.hasReachedFailureThreshold(prev, result, target.failureThreshold)
            decidedPopup =
                if (triggerPopupByPolicy) {
                    AppMonitorPolicy.evaluatePopupDecision(
                        popup = target.popup,
                        state = prev,
                        result = result,
                        nowMs = nowMs,
                        failureThreshold = target.failureThreshold,
                    )
                } else {
                    null
                }

            var nextAlertSig = prev.notifiedAlertSignature
            if (target.notifyOnError) {
                if (result.status == "healthy") {
                    if (prev.notifiedAlertSignature != null) {
                        shouldRecoverStatusNotif = true
                    }
                    nextAlertSig = null
                } else if (reachedThreshold && AppCheckNotificationHelper.shouldNotifyAlert(prev.notifiedAlertSignature, result)) {
                    shouldPostStatusNotif = true
                    nextAlertSig = AppCheckNotificationHelper.buildAlertSignature(result)
                }
            }
            AppMonitorPolicy.nextState(prev, result, decidedPopup, nowMs, nextAlertSig)
        }

        // 通知发送/撤回与 running 校验统一纳入 lifecycleLock，杜绝与 stop() 竞态残留幽灵告警
        val shouldContinue =
            synchronized(lifecycleLock) {
                if (!running) return@synchronized false
                val notifKey = monitorNotifKey(target.id)
                if (shouldPostStatusNotif) {
                    AppCheckNotificationHelper.showAlert(
                        context = context,
                        notifKey = notifKey,
                        result = result,
                        isLocalTarget = false,
                        monitorInputName = inputName,
                    )
                } else if (shouldRecoverStatusNotif) {
                    AppCheckNotificationHelper.showRecoveredOrCancel(
                        context = context,
                        notifKey = notifKey,
                        targetName = target.name,
                        summary = result.summary,
                        notifyOnRecover = target.popup?.notifyOnRecover == true,
                    )
                }
                true
            }
        if (!shouldContinue) return result
        AppMonitorRegistry.notifyStateChanged()

        val kind = decidedPopup
        if (kind != null && target.popup != null) {
            dispatchPopupAsync(target, target.popup, result, kind, recordPopupState = true)
        }

        if (AppMonitorPolicy.shouldEmitEvent(target.emitEvent, prevStatus, result.status)) {
            emitRuleEvent(target, result, prevStatus, kind, nowMs)
        }

        return result
    }

    private fun monitorNotifKey(targetId: String): String = "monitor:$inputName:$targetId"

    private fun probeTarget(target: AppMonitorTargetConfig): AppCheckTargetResult {
        val run = AppRuntimeCheckTool.runChecks(context, customTargets = listOf(target.toAppCheckTarget()))
        return run.results.first()
    }

    private fun dispatchPopupAsync(
        target: AppMonitorTargetConfig,
        popup: AppMonitorPopupConfig,
        result: AppCheckTargetResult,
        kind: AppMonitorPopupKind,
        recordPopupState: Boolean,
    ) {
        val exec = popupExecutor ?: return
        // 手动测试弹窗（recordPopupState=false）不与定时弹窗的 inFlight 锁互斥，避免锁屏/挂起态阻塞手动测试
        val guard = if (recordPopupState) popupInFlight.computeIfAbsent(target.id) { AtomicBoolean(false) } else null
        if (guard != null && !guard.compareAndSet(false, true)) {
            LogManager.logDebug(TAG, "[$inputName/${target.id}] 已有弹窗等待交互中，跳过重复弹出")
            return
        }
        val req = AppMonitorPolicy.buildPopupRequest(inputName, target, popup, result, kind)
        // 已启用统一状态栏告警（notifyOnError）且处于定时告警时关闭 PopupManager 重复兜底通知，防 MIUI 双通知
        val allowPopupFallback = !recordPopupState || !target.notifyOnError
        try {
            exec.execute {
                try {
                    LogManager.logInfo(
                        TAG,
                        "[$inputName/${target.id}] 触发弹窗 kind=${kind.wireValue} status=${result.status} summary=${result.summary}",
                    )
                    val popupResult = PopupManager.show(context, req, allowFallbackNotification = allowPopupFallback)
                    handlePopupAction(target, popup, popupResult.actionId, recordPopupState)
                } catch (e: Exception) {
                    LogManager.logWarn(TAG, "[$inputName/${target.id}] 弹窗执行失败: ${e.message}")
                } finally {
                    guard?.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            guard?.set(false)
        }
    }

    private fun handlePopupAction(
        target: AppMonitorTargetConfig,
        popup: AppMonitorPopupConfig,
        actionId: String?,
        recordPopupState: Boolean,
    ) {
        if (!running) return
        when (actionId) {
            AppMonitorPolicy.ACTION_OPEN_APP -> openTargetApp(target)
            AppMonitorPolicy.ACTION_SNOOZE -> {
                if (!recordPopupState) return
                val until = System.currentTimeMillis() + popup.snoozeDurationMs
                states.compute(target.id) { _, prev ->
                    (prev ?: AppMonitorTargetState()).copy(snoozedUntilMs = until)
                }
                val mins = ((popup.snoozeDurationMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                LogManager.logInfo(TAG, "[$inputName/${target.id}] 用户点击暂缓提醒，静音 ${mins} 分钟")
            }
            AppMonitorPolicy.ACTION_RECHECK -> {
                if (!running) return
                val latest = checkTargetOnce(target, triggerPopupByPolicy = false)
                val kind =
                    if (latest.status == "healthy") AppMonitorPopupKind.ONLINE else AppMonitorPopupKind.WARNING
                val req = AppMonitorPolicy.buildPopupRequest(inputName, target, popup, latest, kind)
                // 立即展示最新检查结果（再给一次交互机会）
                val nextResult = PopupManager.show(context, req)
                if (nextResult.actionId == AppMonitorPolicy.ACTION_OPEN_APP) {
                    openTargetApp(target)
                } else if (nextResult.actionId == AppMonitorPolicy.ACTION_SNOOZE && recordPopupState) {
                    val until = System.currentTimeMillis() + popup.snoozeDurationMs
                    states.compute(target.id) { _, prev ->
                        (prev ?: AppMonitorTargetState()).copy(snoozedUntilMs = until)
                    }
                }
            }
        }
    }

    private fun openTargetApp(target: AppMonitorTargetConfig) {
        val pkg = target.packageName.trim()
        if (pkg.isEmpty()) return
        val appCtx = context.applicationContext
        val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(pkg)
        val intent =
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$pkg")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        runCatching { appCtx.startActivity(intent) }
            .onFailure { e ->
                LogManager.logWarn(TAG, "[$inputName/${target.id}] 启动应用 $pkg 失败: ${e.message}")
            }
    }

    private fun emitRuleEvent(
        target: AppMonitorTargetConfig,
        result: AppCheckTargetResult,
        prevStatus: String?,
        popupKind: AppMonitorPopupKind?,
        nowMs: Long,
    ) {
        if (!running) return
        val listener = messageListener ?: return
        val deviceName = config.deviceName?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "android")
        val payload =
            AppMonitorPolicy.buildEventPayload(
                inputName = inputName,
                deviceName = deviceName,
                target = target,
                result = result,
                prevStatus = prevStatus,
                popupKind = popupKind,
                nowMs = nowMs,
            )
        listener.invoke(
            InputMessage(
                source = inputName,
                data = payload.toString().toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json"),
                metadata =
                    mapOf(
                        "eventType" to "app_monitor",
                        "targetId" to target.id,
                        "status" to result.status,
                    ),
            ),
        )
    }
}

/** 当前运行中的 `AppMonitorInput` 全局轻量注册表，供工具页与 Debug API 查询与触发手动测试。 */
internal object AppMonitorRegistry {
    private val active = CopyOnWriteArrayList<AppMonitorInput>()
    private val _stateVersion = MutableStateFlow(0L)

    /** 监控目标状态变更版本号，供首页告警条与组件页实时刷新。 */
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    fun notifyStateChanged() {
        _stateVersion.update { it + 1L }
    }

    fun register(input: AppMonitorInput) {
        active.removeAll { it.inputName == input.inputName }
        active.add(input)
        notifyStateChanged()
    }

    fun unregister(input: AppMonitorInput) {
        active.remove(input)
        notifyStateChanged()
    }

    fun listInputs(): List<AppMonitorInput> = active.toList()

    fun findInput(inputName: String): AppMonitorInput? = active.firstOrNull { it.inputName == inputName }

    /** 汇总所有托管监控项的运行态快照。 */
    fun buildAllSnapshotsJson(): JSONObject {
        val nowMs = System.currentTimeMillis()
        val monitors = JSONArray()
        val allTargets = JSONArray()
        active.forEach { input ->
            val snap = input.buildSnapshotJson(nowMs)
            monitors.put(snap)
            val tArr = snap.optJSONArray("targets")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    allTargets.put(tArr.getJSONObject(i))
                }
            }
        }
        return JSONObject().apply {
            put("checkedAtMs", nowMs)
            put("monitorCount", monitors.length())
            put("targetCount", allTargets.length())
            put("monitors", monitors)
            put("targets", allTargets)
        }
    }
}

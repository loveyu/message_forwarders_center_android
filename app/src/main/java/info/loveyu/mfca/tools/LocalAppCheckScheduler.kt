package info.loveyu.mfca.tools

import android.content.Context
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 单条本地检查项的后台告警状态。 */
internal data class LocalTargetAlertState(
    val consecutiveAbnormalCount: Int = 0,
    val notifiedSignature: String? = null,
    val lastResult: AppCheckTargetResult? = null,
)

/**
 * 本地程序检查清单（`app_check_targets.json`）后台自动巡检调度器：
 * - 随 ForwardService 启动/停止，默认每 5 分钟巡检一次所有已启用检查项；
 * - 发现目标失效（未安装/已禁用）或连续运行异常时自动发送状态栏通知，恢复/禁用/删除后自动撤回；
 * - 通过单调代次守卫防止停服后在途探针复活通知，并通过 [stateVersion] 通知首页与组件页实时刷新。
 */
internal object LocalAppCheckScheduler {
    private const val TAG = "LOCAL_APP_CHECK"
    private const val INITIAL_DELAY_MS = 3_000L
    internal const val CHECK_INTERVAL_MS = 5 * 60_000L
    internal const val RUNTIME_FAILURE_THRESHOLD = 2

    private val lifecycleLock = Any()
    private val generation = AtomicLong(0L)
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var running = false

    @Volatile
    private var lastCheckedAtMs = 0L

    private val states = ConcurrentHashMap<String, LocalTargetAlertState>()
    private val _stateVersion = MutableStateFlow(0L)

    /** 巡检状态与清单变更版本号，供首页告警条与全部组件页实时刷新。 */
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    fun isRunning(): Boolean = running

    fun lastCheckedAtMs(): Long = lastCheckedAtMs

    fun start(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            val startGen = generation.incrementAndGet()
            val exec =
                Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "local-app-check").apply { isDaemon = true }
                }
            scheduler = exec
            exec.scheduleWithFixedDelay(
                {
                    if (!running || generation.get() != startGen) return@scheduleWithFixedDelay
                    runCatching { runScheduledOnce(appCtx, startGen) }
                        .onFailure { e -> LogManager.logWarn(TAG, "后台巡检本地检查清单异常: ${e.message}") }
                },
                INITIAL_DELAY_MS,
                CHECK_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
            bumpStateVersion()
            LogManager.logInfo(TAG, "本地程序状态后台巡检已启动 (interval=${CHECK_INTERVAL_MS / 1000}s)")
        }
    }

    fun stop(context: Context? = null) {
        val staleKeys: List<String>
        synchronized(lifecycleLock) {
            if (!running) return
            running = false
            generation.incrementAndGet()
            scheduler?.shutdownNow()
            scheduler = null
            staleKeys = states.keys.toList()
            states.clear()
            lastCheckedAtMs = 0L
        }
        if (context != null) {
            staleKeys.forEach { id -> AppCheckNotificationHelper.cancel(context, localNotifKey(id)) }
        }
        bumpStateVersion()
        LogManager.logDebug(TAG, "本地程序状态后台巡检已停止")
    }

    /** 供本地清单增删改/禁用时立即同步：移除已删/已禁用项的缓存与状态栏通知。 */
    fun onTargetsChanged(context: Context, targets: List<AppCheckTarget>) {
        val enabledIds = targets.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        val staleIds = states.keys.filter { it !in enabledIds }
        staleIds.forEach { id ->
            states.remove(id)
            AppCheckNotificationHelper.cancel(context, localNotifKey(id))
        }
        bumpStateVersion()
    }

    /** 手动或通过 Debug API 执行检查后同步刷新状态缓存与通知（仅在服务调度运行态下推送状态栏通知）。 */
    fun onExternalCheckCompleted(context: Context, runResult: AppCheckRunResult) {
        val currentGen = generation.get()
        if (!running) {
            bumpStateVersion()
            return
        }
        processResults(context, runResult, immediateAlert = true, expectedGen = currentGen)
    }

    /** 返回当前已启用检查项的最近一次异常结果（零阻塞，供首页和组件状态使用）。 */
    fun getCurrentProblemResults(): List<AppCheckTargetResult> =
        states.values.mapNotNull { it.lastResult }.filter { it.status != "healthy" }

    /** 返回当前已缓存的最近一次全部检查结果。 */
    fun getCachedResults(): List<AppCheckTargetResult> = states.values.mapNotNull { it.lastResult }

    /** 纯决策函数：计算单条检查项下一状态及应执行的通知动作。 */
    internal fun evaluateTransition(
        prev: LocalTargetAlertState,
        result: AppCheckTargetResult,
        immediateAlert: Boolean,
        failureThreshold: Int = RUNTIME_FAILURE_THRESHOLD,
    ): Pair<LocalTargetAlertState, LocalNotificationDirective> {
        if (result.status == "healthy") {
            val hadAlert = prev.notifiedSignature != null
            val next = LocalTargetAlertState(consecutiveAbnormalCount = 0, notifiedSignature = null, lastResult = result)
            return next to if (hadAlert) LocalNotificationDirective.RECOVER else LocalNotificationDirective.NONE
        }

        val nextCount = prev.consecutiveAbnormalCount + 1
        // 明确失效（未安装/已禁用）、系统强停、或手动即时检查直接通知；一般探针异常达阈值后通知防抖
        val reachedThreshold =
            immediateAlert ||
                result.invalidTarget ||
                result.forceStopped ||
                nextCount >= failureThreshold.coerceAtLeast(1)

        if (!reachedThreshold) {
            return prev.copy(consecutiveAbnormalCount = nextCount, lastResult = result) to LocalNotificationDirective.NONE
        }

        val shouldPost = AppCheckNotificationHelper.shouldNotifyAlert(prev.notifiedSignature, result)
        val nextSig = AppCheckNotificationHelper.buildAlertSignature(result)
        return LocalTargetAlertState(
            consecutiveAbnormalCount = nextCount,
            notifiedSignature = nextSig,
            lastResult = result,
        ) to if (shouldPost) LocalNotificationDirective.ALERT else LocalNotificationDirective.NONE
    }

    /** 仅用于单元测试的代次守卫判定。 */
    internal fun isGenerationActive(isRunningFlag: Boolean, currentGen: Long, expectedGen: Long): Boolean =
        isRunningFlag && currentGen == expectedGen

    // ── 内部实现 ──

    private fun runScheduledOnce(context: Context, expectedGen: Long) {
        if (!isGenerationActive(running, generation.get(), expectedGen)) return
        val targets = AppRuntimeCheckTool.listTargets(context).filter { it.enabled }
        if (!isGenerationActive(running, generation.get(), expectedGen)) return
        onTargetsChanged(context, targets)
        if (targets.isEmpty()) return
        // 通过 customTargets 执行，避免触发 onExternalCheckCompleted 造成二次处理
        val runResult = AppRuntimeCheckTool.runChecks(context, customTargets = targets)
        processResults(context, runResult, immediateAlert = false, expectedGen = expectedGen)
    }

    private fun processResults(
        context: Context,
        runResult: AppCheckRunResult,
        immediateAlert: Boolean,
        expectedGen: Long,
    ) {
        val actions = mutableListOf<Pair<AppCheckTargetResult, LocalNotificationDirective>>()
        val staleIdsToCancel = mutableListOf<String>()

        synchronized(lifecycleLock) {
            // 在生命周期锁内二次核验运行态与代次，杜绝停服后在途探针复活通知与脏状态
            if (!isGenerationActive(running, generation.get(), expectedGen)) return
            lastCheckedAtMs = runResult.checkedAtMs
            val enabledResults = runResult.results.filter { it.target.enabled }
            val activeIds = enabledResults.mapTo(hashSetOf()) { it.target.id }

            states.keys.filter { it !in activeIds }.forEach { staleId ->
                states.remove(staleId)
                staleIdsToCancel += staleId
            }

            enabledResults.forEach { result ->
                val id = result.target.id
                var directive = LocalNotificationDirective.NONE
                states.compute(id) { _, existing ->
                    val (nextState, nextDirective) =
                        evaluateTransition(
                            prev = existing ?: LocalTargetAlertState(),
                            result = result,
                            immediateAlert = immediateAlert,
                        )
                    directive = nextDirective
                    nextState
                }
                if (directive != LocalNotificationDirective.NONE) {
                    actions += result to directive
                }
            }
        }

        staleIdsToCancel.forEach { staleId ->
            AppCheckNotificationHelper.cancel(context, localNotifKey(staleId))
        }
        actions.forEach { (result, directive) ->
            if (!isGenerationActive(running, generation.get(), expectedGen)) return
            val key = localNotifKey(result.target.id)
            when (directive) {
                LocalNotificationDirective.ALERT ->
                    AppCheckNotificationHelper.showAlert(
                        context = context,
                        notifKey = key,
                        result = result,
                        isLocalTarget = true,
                    )
                LocalNotificationDirective.RECOVER ->
                    AppCheckNotificationHelper.showRecoveredOrCancel(
                        context = context,
                        notifKey = key,
                        targetName = result.target.name,
                        summary = result.summary,
                        notifyOnRecover = true,
                    )
                LocalNotificationDirective.NONE -> Unit
            }
        }
        bumpStateVersion()
    }

    private fun bumpStateVersion() {
        _stateVersion.update { it + 1L }
    }

    private fun localNotifKey(targetId: String): String = "local:$targetId"
}

internal enum class LocalNotificationDirective {
    NONE,
    ALERT,
    RECOVER,
}

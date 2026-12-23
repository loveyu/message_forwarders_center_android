package info.loveyu.mfca.syncthing

import android.content.Context
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Syncthing 持久化策略（运行模式 / 代理总开关）与联动重启防抖调度器：
 * - `proxy_enabled` 默认 `false`，仅通过工具页手动切换或规则动作触发并通过 `commit()` 同步落盘；
 * - 防抖调度器与 [SyncthingPluginManager] 共用协调锁，保证高频触发在窗口期内合并为一次重启且绝不并发竞态。
 */
internal class SyncthingPolicyCoordinator(
    private val lock: Any,
    conditionStopDelayMs: Long,
    proxyChangeDebounceMs: Long,
) {
    companion object {
        private const val TAG = "SYNCTHING_MGR"
        private const val PREF_NAME = "syncthing_plugin_prefs"
        private const val KEY_CONTROL_MODE = "control_mode"
        private const val KEY_PROXY_ENABLED = "proxy_enabled"
    }

    val stopDebouncer = SyncthingConditionStopDebouncer(conditionStopDelayMs)
    val proxyChangeDebouncer = SyncthingValueChangeDebouncer<String>(proxyChangeDebounceMs)

    private val syncDebounceSeq = AtomicLong(0L)
    private var pendingSyncTask: ScheduledFuture<*>? = null
    private val syncScheduler =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "syncthing-sync-debouncer").apply { isDaemon = true }
        }

    fun getControlMode(context: Context): SyncthingControlMode {
        val raw =
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CONTROL_MODE, SyncthingControlMode.AUTO.key)
        return SyncthingControlMode.fromKey(raw)
    }

    fun setControlMode(context: Context, mode: SyncthingControlMode) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTROL_MODE, mode.key)
            .commit()
    }

    fun isProxyEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PROXY_ENABLED, false)

    /** 必须在 [lock] 内调用，确保开关读写与持久化严格串行。 */
    fun persistProxyEnabledLocked(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PROXY_ENABLED, enabled)
            .commit()
    }

    /** 必须在 [lock] 内调用：重置所有防抖计时器并取消未执行的延迟同步任务。 */
    fun resetAllLocked() {
        stopDebouncer.reset()
        proxyChangeDebouncer.reset()
        cancelDebouncedSyncLocked()
    }

    /** 必须在 [lock] 内调用：取消尚未触发的延迟同步任务。 */
    fun cancelDebouncedSyncLocked() {
        syncDebounceSeq.incrementAndGet()
        pendingSyncTask?.cancel(false)
        pendingSyncTask = null
    }

    /** 必须在 [lock] 内调用：在 [delayMs] 窗口期内合并多次触发，到期后在 [lock] 内执行一次 [action]。 */
    fun scheduleDebouncedSyncLocked(delayMs: Long, action: () -> Unit) {
        val token = syncDebounceSeq.incrementAndGet()
        pendingSyncTask?.cancel(false)
        val safeDelay = delayMs.coerceAtLeast(0L)
        pendingSyncTask =
            syncScheduler.schedule(
                {
                    synchronized(lock) {
                        if (syncDebounceSeq.get() != token) return@synchronized
                        pendingSyncTask = null
                        runCatching { action() }.onFailure { e ->
                            LogManager.logWarn(TAG, "Syncthing 防抖同步执行失败: ${e.message}")
                        }
                    }
                },
                safeDelay,
                TimeUnit.MILLISECONDS,
            )
    }
}

package info.loveyu.mfca.syncthing

import android.content.Context
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
        private const val AUTO_DOWNLOAD_BACKOFF_MS = 5 * 60 * 1000L
    }

    val stopDebouncer = SyncthingConditionStopDebouncer(conditionStopDelayMs)
    val proxyChangeDebouncer = SyncthingValueChangeDebouncer<String>(proxyChangeDebounceMs)
    private val autoDownloadInFlight = AtomicBoolean(false)
    @Volatile private var autoDownloadBackoffUntilMs: Long = 0L

    private val _stateVersion = MutableStateFlow(0L)
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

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

    fun notifyStateChanged() {
        _stateVersion.update { it + 1L }
    }

    fun evaluateConditions(context: Context, config: SyncthingConfig): NetworkChecker.EnableResult {
        val whenCond = config.whenCondition?.trim()?.takeIf { it.isNotEmpty() }
        val denyCond = config.denyCondition?.trim()?.takeIf { it.isNotEmpty() }
        if (whenCond == null && denyCond == null) {
            return NetworkChecker.EnableResult(enabled = true, reason = null)
        }
        return NetworkChecker.getEnableReason(context, whenCond, denyCond)
    }

    fun shouldRunNow(context: Context, config: SyncthingConfig): Boolean =
        when (getControlMode(context)) {
            SyncthingControlMode.FORCE_START -> true
            SyncthingControlMode.FORCE_STOP -> false
            SyncthingControlMode.AUTO -> config.enabled && evaluateConditions(context, config).enabled
        }

    fun resolvePendingAutoDownload(
        context: Context,
        config: SyncthingConfig,
        coreUrl: String,
        downloadProxy: String,
    ): Pair<String, String?>? {
        if (coreUrl.isEmpty() || !shouldRunNow(context, config)) return null
        val soFile = info.loveyu.mfca.plugin.PluginManager.getInstalledPath(context, SyncthingPaths.PLUGIN_NAME)
        return if (!soFile.exists() || soFile.length() == 0L) coreUrl to downloadProxy.ifBlank { null } else null
    }

    /** 允许在网络切换至满足 when 条件后按需触发单飞自动补下载（失败 5 分钟退避）。 */
    fun claimPendingAutoDownload(
        context: Context,
        config: SyncthingConfig,
        coreUrl: String,
        downloadProxy: String,
        ignoreBackoff: Boolean = false,
    ): Pair<String, String?>? {
        val pending = resolvePendingAutoDownload(context, config, coreUrl, downloadProxy) ?: return null
        if (!ignoreBackoff && MonotonicClock.elapsedRealtimeMs() < autoDownloadBackoffUntilMs) {
            return null
        }
        return if (autoDownloadInFlight.compareAndSet(false, true)) pending else null
    }

    fun finishAutoDownload(success: Boolean) {
        autoDownloadBackoffUntilMs =
            if (success) 0L else MonotonicClock.elapsedRealtimeMs() + AUTO_DOWNLOAD_BACKOFF_MS
        autoDownloadInFlight.set(false)
    }

    fun resetAutoDownloadBackoff() {
        autoDownloadBackoffUntilMs = 0L
    }

    fun resolveLaunchOptions(context: Context, config: SyncthingConfig, guiPort: Int): SyncthingLaunchOptions {
        val proxyEnabled = isProxyEnabled(context)
        val effectiveProxy =
            SyncthingEnvHelper.resolveEffectiveProxy(
                proxyEnabled = proxyEnabled,
                configuredProxy = config.proxy,
                m2mLocalProxyPort = M2mManager.getLocalProxyPort(),
            )
        return SyncthingLaunchOptions(
            guiPort = guiPort,
            localDiscovery = config.localDiscovery,
            proxy = effectiveProxy,
            forceDirectProxy = !proxyEnabled,
            env = config.env,
        )
    }

    fun setControlMode(context: Context, mode: SyncthingControlMode) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTROL_MODE, mode.key)
            .commit()
        notifyStateChanged()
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
        notifyStateChanged()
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

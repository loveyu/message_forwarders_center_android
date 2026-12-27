package info.loveyu.mfca.debug

import android.content.Context
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.network.NetworkChecker
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// ── 状态模型 ──

/** 远程调试 API 运行时状态，供设置页与状态接口共享。 */
data class DebugApiState(
    val isRunning: Boolean = false,
    val port: Int = 0,
    val token: String = "",
    val expiresAtMs: Long = 0L,
    val lanAddresses: List<String> = emptyList(),
    val lastError: String? = null,
) {
    /** 距离自动关闭的剩余毫秒数（未运行或已过期时返回 0）。 */
    fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long {
        if (!isRunning || expiresAtMs <= 0L) return 0L
        return (expiresAtMs - nowMs).coerceAtLeast(0L)
    }
}

// ── 端口绑定与 Token 生成（纯 JVM 可测） ──

internal object DebugPortBinder {
    private const val RANDOM_PORT_MIN = 20_000
    private const val RANDOM_PORT_MAX = 59_999
    private const val RANDOM_PROBE_ATTEMPTS = 16
    private val secureRandom = SecureRandom()

    fun generateRandomToken(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * 优先尝试绑定 [preferredPort]；若无效或被占用则自动随机轮换可用端口。
     *
     * @param preferredPort 上次持久化的端口（<=0 表示首次启动，直接随机）
     * @param bindAttempt 实际执行绑定的回调，端口不可用时应抛出 [IOException]
     * @return 成功绑定的端口号
     */
    @Throws(IOException::class)
    fun bindWithPortReuseOrRotate(
        preferredPort: Int,
        bindAttempt: (Int) -> Unit,
    ): Int {
        var lastException: IOException? = null

        if (preferredPort in 1024..65535) {
            try {
                bindAttempt(preferredPort)
                return preferredPort
            } catch (e: IOException) {
                lastException = e
            }
        }

        val tried = HashSet<Int>(RANDOM_PROBE_ATTEMPTS + 1)
        if (preferredPort > 0) tried.add(preferredPort)

        repeat(RANDOM_PROBE_ATTEMPTS) {
            val candidate =
                RANDOM_PORT_MIN + secureRandom.nextInt(RANDOM_PORT_MAX - RANDOM_PORT_MIN + 1)
            if (!tried.add(candidate)) return@repeat
            try {
                bindAttempt(candidate)
                return candidate
            } catch (e: IOException) {
                lastException = e
            }
        }

        // 兜底：让内核分配一个可用临时端口
        val fallbackPort =
            ServerSocket(0, 50, InetAddress.getByName("0.0.0.0")).use { it.localPort }
        try {
            bindAttempt(fallbackPort)
            return fallbackPort
        } catch (e: IOException) {
            throw lastException ?: e
        }
    }
}

// ── 调试 API 生命周期管理器 ──

/**
 * 远程调试 API 单例管理器。
 *
 * 负责端口复用与冲突自动轮换、随机 Token 持久化、1 小时自动关闭定时任务以及 UI 状态同步。
 * 独立于 ForwardService 存活，便于在服务未启动或配置异常时仍可通过 API 排查与修复。
 */
object DebugApiManager {
    private const val TAG = "DEBUG_API"
    const val DEFAULT_DURATION_MS = 60 * 60 * 1000L // 默认 1 小时后自动关闭

    private val lock = Any()
    private val scheduler =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "debug-api-timer").apply { isDaemon = true }
        }

    private var appContext: Context? = null
    private var server: DebugApiServer? = null
    private var autoStopFuture: ScheduledFuture<*>? = null
    private var pendingDisableFuture: ScheduledFuture<*>? = null
    private var pendingDisableEpoch: Long = 0L
    private var sessionEpoch: Long = 0L

    @Volatile private var expiresAtElapsedMs: Long = 0L

    private val _state = MutableStateFlow(DebugApiState())
    val state: StateFlow<DebugApiState> = _state.asStateFlow()

    /**
     * 在 Application.onCreate 初始化：加载已持久化端口/Token；
     * 若上次开启的 1 小时有效期尚未到期（例如调试中热更新重装后重启），自动恢复监听至到期时间；
     * 若已过期或默认未开启，则保持关闭。
     */
    fun init(context: Context) {
        val ctx = context.applicationContext
        // 移出 Application.onCreate 主线程，避免 ServerSocket 绑定与网卡枚举触发 StrictMode / 启动卡顿
        scheduler.execute {
            RuleTraceRecorder.init(ctx)
            synchronized(lock) {
                appContext = ctx
                val prefs = Preferences(ctx)
                val savedPort = prefs.debugApiPort
                val savedToken = prefs.debugApiToken
                val savedExpiresAt = prefs.debugApiExpiresAtMs
                val now = System.currentTimeMillis()

                if (savedExpiresAt > now) {
                    val remainingMs = savedExpiresAt - now
                    LogManager.logInfo(
                        TAG,
                        "检测到未过期的调试 API 会话，剩余 ${remainingMs / 1000}s，自动恢复监听",
                    )
                    startInternal(ctx, remainingMs)
                } else {
                    if (savedExpiresAt > 0L) {
                        prefs.debugApiExpiresAtMs = 0L
                    }
                    _state.value =
                        DebugApiState(
                            isRunning = false,
                            port = savedPort,
                            token = savedToken,
                            expiresAtMs = 0L,
                            lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                        )
                }
            }
        }
    }

    /** 开启调试 API，默认 1 小时后自动关闭。 */
    fun enable(context: Context, durationMs: Long = DEFAULT_DURATION_MS): Result<DebugApiState> {
        val ctx = context.applicationContext
        RuleTraceRecorder.init(ctx)
        synchronized(lock) {
            appContext = ctx
            return startInternal(ctx, durationMs)
        }
    }

    /** 手动或超时关闭调试 API（保留端口与 Token 供下次复用）。 */
    fun disable(reason: String = "manual") {
        disableIfEpochMatches(expectedEpoch = null, reason = reason)
    }

    private fun disableIfEpochMatches(expectedEpoch: Long?, reason: String) {
        synchronized(lock) {
            if (expectedEpoch != null && sessionEpoch != expectedEpoch) return
            stopServerLocked()
            val ctx = appContext
            val prefs = ctx?.let { Preferences(it) }
            prefs?.debugApiExpiresAtMs = 0L
            _state.value =
                DebugApiState(
                    isRunning = false,
                    port = prefs?.debugApiPort ?: _state.value.port,
                    token = prefs?.debugApiToken ?: _state.value.token,
                    expiresAtMs = 0L,
                    lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                    lastError = null,
                )
            LogManager.logInfo(TAG, "远程调试 API 已关闭 (reason=$reason)")
        }
    }

    /** 延迟一小段时间后异步关闭（用于 HTTP API 响应写回客户端后再断开监听）。 */
    fun disableAsync(delayMs: Long = 150L, reason: String = "api_request") {
        synchronized(lock) {
            val expectedEpoch = sessionEpoch
            scheduleDisableLocked(expectedEpoch, delayMs.coerceAtLeast(10L), reason, replaceExisting = true)
        }
    }

    private fun scheduleDisableLocked(
        expectedEpoch: Long,
        delayMs: Long,
        reason: String,
        replaceExisting: Boolean,
    ) {
        val existing = pendingDisableFuture
        if (!replaceExisting && pendingDisableEpoch == expectedEpoch && existing != null && !existing.isDone) {
            return
        }
        existing?.cancel(false)
        pendingDisableEpoch = expectedEpoch
        pendingDisableFuture =
            if (delayMs <= 0L) {
                scheduler.schedule(
                    { disableIfEpochMatches(expectedEpoch = expectedEpoch, reason = reason) },
                    0L,
                    TimeUnit.MILLISECONDS,
                )
            } else {
                scheduler.schedule(
                    { disableIfEpochMatches(expectedEpoch = expectedEpoch, reason = reason) },
                    delayMs,
                    TimeUnit.MILLISECONDS,
                )
            }
    }

    /** 将自动关闭时间重置为当前时间起 [durationMs]（默认 1 小时）。 */
    fun extend(durationMs: Long = DEFAULT_DURATION_MS): DebugApiState {
        synchronized(lock) {
            val ctx = appContext ?: return _state.value
            // 已到期进入异步停服窗口的会话不再复活，防止后台继续监听与 UI 状态脱节
            if (server == null || !_state.value.isRunning) return _state.value
            val expiresAt = System.currentTimeMillis() + durationMs
            Preferences(ctx).debugApiExpiresAtMs = expiresAt
            scheduleAutoStopLocked(durationMs)
            val updated =
                _state.value.copy(
                    expiresAtMs = expiresAt,
                    lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                )
            _state.value = updated
            LogManager.logInfo(TAG, "远程调试 API 已延长 ${durationMs / 60_000} 分钟")
            return updated
        }
    }

    /** 重新生成随机 Token 并立即生效。 */
    fun regenerateToken(context: Context): String {
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            val newToken = DebugPortBinder.generateRandomToken()
            Preferences(ctx).debugApiToken = newToken
            server?.updateToken(newToken)
            _state.value =
                _state.value.copy(
                    token = newToken,
                    lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                )
            LogManager.logInfo(TAG, "远程调试 API Token 已重置")
            return newToken
        }
    }

    /** 异步刷新当前局域网 IP 列表（避免在 Activity.onResume 主线程遍历网卡接口）。 */
    fun refreshNetworkAddresses() {
        scheduler.execute {
            val addrs = NetworkChecker.getAllLocalIpv4Addresses()
            synchronized(lock) {
                _state.value = _state.value.copy(lanAddresses = addrs)
            }
        }
    }

    private fun startInternal(context: Context, durationMs: Long): Result<DebugApiState> {
        val prefs = Preferences(context)
        val token =
            prefs.debugApiToken.ifBlank {
                DebugPortBinder.generateRandomToken().also { prefs.debugApiToken = it }
            }

        // 若已在运行，仅刷新过期时间与网络地址
        if (server != null) {
            val expiresAt = System.currentTimeMillis() + durationMs
            prefs.debugApiExpiresAtMs = expiresAt
            scheduleAutoStopLocked(durationMs)
            val updated =
                _state.value.copy(
                    isRunning = true,
                    token = token,
                    expiresAtMs = expiresAt,
                    lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                    lastError = null,
                )
            _state.value = updated
            return Result.success(updated)
        }

        val preferredPort = prefs.debugApiPort
        var startedServer: DebugApiServer? = null
        return try {
            val boundPort =
                DebugPortBinder.bindWithPortReuseOrRotate(preferredPort) { candidatePort ->
                    val candidate = DebugApiServer(context, candidatePort, token)
                    candidate.startServer()
                    startedServer = candidate
                }
            if (boundPort != preferredPort) {
                prefs.debugApiPort = boundPort
                if (preferredPort > 0) {
                    LogManager.logWarn(
                        TAG,
                        "原调试端口 $preferredPort 不可用，已自动轮换至新端口 $boundPort",
                    )
                }
            }
            val expiresAt = System.currentTimeMillis() + durationMs
            prefs.debugApiExpiresAtMs = expiresAt
            server = startedServer
            scheduleAutoStopLocked(durationMs)

            val addresses = NetworkChecker.getAllLocalIpv4Addresses()
            val newState =
                DebugApiState(
                    isRunning = true,
                    port = boundPort,
                    token = token,
                    expiresAtMs = expiresAt,
                    lanAddresses = addresses,
                    lastError = null,
                )
            _state.value = newState
            LogManager.logInfo(
                TAG,
                "远程调试 API 已启动: 0.0.0.0:$boundPort, lan=${addresses.joinToString(",")}, autoCloseIn=${durationMs / 1000}s",
            )
            Result.success(newState)
        } catch (e: Exception) {
            startedServer?.stopServer()
            val errorMsg = e.message ?: e::class.java.simpleName
            LogManager.logError(TAG, "启动远程调试 API 失败: $errorMsg")
            _state.value =
                _state.value.copy(
                    isRunning = false,
                    port = preferredPort,
                    token = token,
                    expiresAtMs = 0L,
                    lanAddresses = NetworkChecker.getAllLocalIpv4Addresses(),
                    lastError = "启动失败: $errorMsg",
                )
            Result.failure(e)
        }
    }

    /**
     * 基于单调时钟核查调试 API 是否已过期（弥补 Doze 期 ScheduledExecutorService 暂停计数）。
     *
     * 检测到过期时立即将内存运行态切为关闭，并把实际停服（含 NanoHTTPD socket 关闭与线程 join）
     * 派发到后台定时器线程执行：
     * - HTTP 请求入口传 `stopDelayMs > 0`（如 150ms），保证当前请求的 503 JSON 完整写回客户端后再停服；
     * - 主线程 `onActivityResumed` 与 tick 线程传 `stopDelayMs = 0L`，立即异步关服且不阻塞主线程/触发 StrictMode。
     *
     * @return true 表示会话已到期并已安排关闭；false 表示仍在有效期内或未开启。
     */
    fun expireIfNeeded(
        nowElapsedMs: Long = MonotonicClock.elapsedRealtimeMs(),
        stopDelayMs: Long = 0L,
    ): Boolean {
        val deadline = expiresAtElapsedMs
        if (deadline <= 0L || nowElapsedMs < deadline) return false
        synchronized(lock) {
            val currentDeadline = expiresAtElapsedMs
            if (server == null || currentDeadline <= 0L || nowElapsedMs < currentDeadline) {
                return false
            }
            val expectedEpoch = sessionEpoch
            // 保留 expiresAtElapsedMs 直至 stopServerLocked，确保异步停服窗口内的并发请求继续命中过期拒绝
            if (_state.value.isRunning) {
                _state.value = _state.value.copy(isRunning = false, expiresAtMs = 0L)
            }
            // 同代次已排程异步停服时不重复推迟，防止高频过期请求把停服时间无限后延
            scheduleDisableLocked(
                expectedEpoch = expectedEpoch,
                delayMs = stopDelayMs.coerceAtLeast(0L),
                reason = "timeout",
                replaceExisting = false,
            )
            return true
        }
    }

    private fun scheduleAutoStopLocked(delayMs: Long) {
        val safeDelayMs = delayMs.coerceAtLeast(1_000L)
        val expectedEpoch = ++sessionEpoch
        expiresAtElapsedMs = MonotonicClock.elapsedRealtimeMs() + safeDelayMs
        pendingDisableFuture?.cancel(false)
        pendingDisableFuture = null
        pendingDisableEpoch = 0L
        autoStopFuture?.cancel(false)
        autoStopFuture =
            scheduler.schedule(
                { disableIfEpochMatches(expectedEpoch = expectedEpoch, reason = "timeout") },
                safeDelayMs,
                TimeUnit.MILLISECONDS,
            )
    }

    private fun stopServerLocked() {
        sessionEpoch++
        expiresAtElapsedMs = 0L
        pendingDisableFuture?.cancel(false)
        pendingDisableFuture = null
        pendingDisableEpoch = 0L
        autoStopFuture?.cancel(false)
        autoStopFuture = null
        try {
            server?.stopServer()
        } catch (e: Exception) {
            LogManager.logWarn(TAG, "停止远程调试 API 异常: ${e.message}")
        } finally {
            server = null
        }
    }
}

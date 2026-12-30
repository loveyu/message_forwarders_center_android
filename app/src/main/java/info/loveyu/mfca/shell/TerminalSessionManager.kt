package info.loveyu.mfca.shell

import android.content.Context
import info.loveyu.mfca.util.LogManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/** 交互式 PTY 会话元数据快照（供 Android UI 与 Web 控制台共用）。 */
internal data class TerminalSessionInfo(
    val id: String,
    val title: String,
    val runtime: String,
    val cwd: String,
    val pid: Int,
    val rows: Int,
    val cols: Int,
    val alive: Boolean,
    val exitCode: Int?,
    val createdAtMs: Long,
    val lastActiveAtMs: Long,
    val nextOffset: Long,
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("title", title)
            put("runtime", runtime)
            put("cwd", cwd)
            put("pid", pid)
            put("rows", rows)
            put("cols", cols)
            put("alive", alive)
            if (exitCode != null) put("exitCode", exitCode) else put("exitCode", JSONObject.NULL)
            put("createdAtMs", createdAtMs)
            put("lastActiveAtMs", lastActiveAtMs)
            put("nextOffset", nextOffset)
        }
    }
}

/** PTY 增量输出读取结果（支持断线重连和长轮询事件唤醒）。 */
internal data class TerminalOutputChunk(
    val data: ByteArray,
    val startOffset: Long,
    val nextOffset: Long,
    val truncated: Boolean,
    val alive: Boolean,
    val exitCode: Int?,
)

/** 单个活跃 PTY 会话的实时推送监听（供 Android TerminalActivity 零延迟直连）。 */
internal interface TerminalSessionListener {
    fun onOutput(sessionId: String, data: ByteArray, nextOffset: Long)

    fun onStateChanged(session: TerminalSessionInfo)
}

/**
 * 全局交互式 PTY 会话管理器。
 *
 * - 同时为手机原生 `TerminalActivity` 与 PC `web/` 控制台提供同一套 PTY 会话池；
 * - 内部维护 512 KB 环形输出缓冲与单调递增 offset，支持多端同时附着、切换页面后恢复历史内容，
 *   以及 Web 端基于 `Object.wait` 的零拷贝事件唤醒长轮询。
 */
internal object TerminalSessionManager {
    private const val TAG = "TERMINAL"
    private const val MAX_SESSIONS = 8
    private const val MAX_WAIT_MS = 15_000L
    private const val SIGKILL = 9

    private val sessions = ConcurrentHashMap<String, ManagedPtySession>()
    private val sessionCreateLock = Any()
    private val titleCounter = AtomicInteger(1)

    fun listSessions(): List<TerminalSessionInfo> {
        return sessions.values
            .map { it.snapshot() }
            .sortedBy { it.createdAtMs }
    }

    fun getSession(sessionId: String): TerminalSessionInfo? {
        return sessions[sessionId]?.snapshot()
    }

    /** 创建一个新的本地 PTY 交互式会话（默认优先内置 zsh，不可用时回退 /system/bin/sh）。 */
    fun createSession(
        context: Context,
        title: String? = null,
        cwd: String? = null,
        rows: Int = 24,
        cols: Int = 80,
        preferredShell: String? = null,
    ): Result<TerminalSessionInfo> {
        if (!PtyNative.isAvailable()) {
            return Result.failure(
                IllegalStateException("PTY 原生库未加载: ${PtyNative.getLoadError() ?: "unknown"}"),
            )
        }
        // 自动清理已退出且超出上限的旧会话（加锁防并发突破 MAX_SESSIONS）
        synchronized(sessionCreateLock) {
            if (sessions.size >= MAX_SESSIONS) {
                val deadOldest =
                    sessions.values
                        .filter { !it.isAlive() }
                        .minByOrNull { it.createdAtMs }
                if (deadOldest != null) {
                    closeSession(deadOldest.id)
                }
            }
            if (sessions.size >= MAX_SESSIONS) {
                return Result.failure(IllegalStateException("活跃终端会话已达上限 ($MAX_SESSIONS)，请先关闭无用会话"))
            }
            val (shellPath, shellLabel) =
                ShellEnvironmentInspector.resolveInteractiveShell(context, preferredShell)
            val homeDir = ShellEnvironmentInspector.ensureLocalHomeDir(context)
            val effectiveCwd =
                cwd?.takeIf { it.isNotBlank() && java.io.File(it).isDirectory }
                    ?: homeDir.absolutePath
            val safeRows = rows.coerceIn(5, 200)
            val safeCols = cols.coerceIn(20, 400)

            val envMap = ShellEnvironmentInspector.buildLocalEnv(context, includeDebugToken = true)
            val envArray = envMap.entries.map { (k, v) -> "$k=$v" }.toTypedArray()
            val argv = if (shellLabel == "zsh") arrayOf("zsh", "-i") else arrayOf(shellPath, "-i")
            val pidOut = IntArray(1)

            val masterFd =
                PtyNative.nativeCreateSubprocess(
                    cmd = shellPath,
                    args = argv,
                    envp = envArray,
                    cwd = effectiveCwd,
                    rows = safeRows,
                    cols = safeCols,
                    pidOut = pidOut,
                )
            if (masterFd < 0 || pidOut[0] <= 0) {
                return Result.failure(
                    IllegalStateException("创建 PTY 会话失败 (errno=${-masterFd})"),
                )
            }

            val wakeFds = IntArray(2) { -1 }
            val pipeRc = PtyNative.nativeCreateWakePipe(wakeFds)
            if (pipeRc != 0) {
                PtyNative.nativeKillProcessGroup(pidOut[0], SIGKILL)
                PtyNative.nativeClose(masterFd)
                PtyNative.nativeWaitFor(pidOut[0])
                return Result.failure(
                    IllegalStateException("创建 PTY 唤醒管道失败 (errno=${-pipeRc})"),
                )
            }

            val id = UUID.randomUUID().toString().substring(0, 8)
            val resolvedTitle =
                title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "$shellLabel #${titleCounter.getAndIncrement()}"
            val session =
                ManagedPtySession(
                    id = id,
                    title = resolvedTitle,
                    runtime = ShellRuntimeType.local.name,
                    cwd = effectiveCwd,
                    masterFd = masterFd,
                    wakeReadFd = wakeFds[0],
                    wakeWriteFd = wakeFds[1],
                    pid = pidOut[0],
                    initialRows = safeRows,
                    initialCols = safeCols,
                )
            sessions[id] = session
            session.startLoops()
            LogManager.logInfo(TAG, "创建终端会话 [$id] pid=${pidOut[0]} cwd=$effectiveCwd")
            return Result.success(session.snapshot())
        }
    }

    fun write(sessionId: String, data: ByteArray): Result<Int> {
        val session =
            sessions[sessionId]
                ?: return Result.failure(IllegalArgumentException("终端会话不存在: $sessionId"))
        return session.write(data)
    }

    fun resize(sessionId: String, rows: Int, cols: Int): Result<TerminalSessionInfo> {
        val session =
            sessions[sessionId]
                ?: return Result.failure(IllegalArgumentException("终端会话不存在: $sessionId"))
        return session.resize(rows, cols)
    }

    fun readOutput(
        sessionId: String,
        cursor: Long,
        waitMs: Long = 0L,
    ): Result<TerminalOutputChunk> {
        val session =
            sessions[sessionId]
                ?: return Result.failure(IllegalArgumentException("终端会话不存在: $sessionId"))
        return Result.success(session.readOutput(cursor, waitMs.coerceIn(0L, MAX_WAIT_MS)))
    }

    fun addListener(sessionId: String, listener: TerminalSessionListener): Boolean {
        val session = sessions[sessionId] ?: return false
        session.addListener(listener)
        return true
    }

    fun removeListener(sessionId: String, listener: TerminalSessionListener) {
        sessions[sessionId]?.removeListener(listener)
    }

    fun closeSession(sessionId: String): Boolean {
        val session = sessions.remove(sessionId) ?: return false
        session.close()
        LogManager.logInfo(TAG, "关闭终端会话 [$sessionId]")
        return true
    }

    fun closeAll() {
        val ids = sessions.keys.toList()
        ids.forEach { closeSession(it) }
    }
}

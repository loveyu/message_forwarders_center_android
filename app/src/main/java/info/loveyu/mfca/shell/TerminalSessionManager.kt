package info.loveyu.mfca.shell

import android.content.Context
import info.loveyu.mfca.util.LogManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
    private const val RING_BUFFER_CAPACITY = 512 * 1024
    private const val MAX_WAIT_MS = 15_000L
    private const val CLOSE_GRACE_MS = 300L
    private const val SIGHUP = 1
    private const val SIGTERM = 15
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

            val envMap = ShellEnvironmentInspector.buildLocalEnv(context)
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

    // ── 内部会话实现 ──

    private class ManagedPtySession(
        val id: String,
        val title: String,
        val runtime: String,
        val cwd: String,
        private val masterFd: Int,
        private val wakeReadFd: Int,
        private val wakeWriteFd: Int,
        val pid: Int,
        initialRows: Int,
        initialCols: Int,
    ) {
        val createdAtMs: Long = System.currentTimeMillis()

        private val lock = Object()
        private val fdClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val wakeWriteLock = Any()
        @Volatile private var wakeWriteClosed: Boolean = false
        private val listeners = CopyOnWriteArrayList<TerminalSessionListener>()

        // 环形输出缓冲区（受 lock 保护）
        private val ring = ByteArray(RING_BUFFER_CAPACITY)
        private val fdLock = java.util.concurrent.locks.ReentrantReadWriteLock()
        private var headOffset: Long = 0L // 缓冲区中最早可读字节的全局偏移
        private var nextOffset: Long = 0L // 下一个写入字节的全局偏移

        @Volatile private var rows: Int = initialRows
        @Volatile private var cols: Int = initialCols
        @Volatile private var alive: Boolean = true
        @Volatile private var exitCode: Int? = null
        @Volatile private var lastActiveAtMs: Long = createdAtMs
        @Volatile private var closed: Boolean = false
        private val pidLock = Object()
        @Volatile private var reaped: Boolean = false

        fun isAlive(): Boolean = alive && !closed

        fun snapshot(): TerminalSessionInfo {
            val offset = synchronized(lock) { nextOffset }
            return TerminalSessionInfo(
                id = id,
                title = title,
                runtime = runtime,
                cwd = cwd,
                pid = pid,
                rows = rows,
                cols = cols,
                alive = alive && !closed,
                exitCode = exitCode,
                createdAtMs = createdAtMs,
                lastActiveAtMs = lastActiveAtMs,
                nextOffset = offset,
            )
        }

        fun startLoops() {
            // PTY 输出读取线程：独占关闭 masterFd/wakeReadFd，支持通过 wakeWriteFd 立即唤醒退出
            Thread(
                {
                    try {
                        val buf = ByteArray(4096)
                        while (!closed && !fdClosed.get()) {
                            val n = PtyNative.nativeReadWithWake(masterFd, wakeReadFd, buf, buf.size)
                            if (n > 0) {
                                val chunk = buf.copyOf(n)
                                val newOffset = appendOutput(chunk)
                                lastActiveAtMs = System.currentTimeMillis()
                                for (listener in listeners) {
                                    runCatching { listener.onOutput(id, chunk, newOffset) }
                                }
                            } else {
                                // EOF、被唤醒或 fd 关闭
                                break
                            }
                        }
                    } finally {
                        closeFdOnce()
                        synchronized(lock) { lock.notifyAll() }
                    }
                },
                "fg-pty-read-$id",
            ).apply {
                isDaemon = true
                start()
            }

            // 子进程退出回收线程：只标记 reaped 并通知状态，不提前关闭 masterFd（slave 关闭会自然向读线程投递 EOF）
            Thread(
                {
                    val code = PtyNative.nativeWaitFor(pid)
                    synchronized(pidLock) {
                        reaped = true
                        exitCode = code
                        alive = false
                        pidLock.notifyAll()
                    }
                    lastActiveAtMs = System.currentTimeMillis()
                    synchronized(lock) { lock.notifyAll() }
                    val snap = snapshot()
                    for (listener in listeners) {
                        runCatching { listener.onStateChanged(snap) }
                    }
                },
                "fg-pty-wait-$id",
            ).apply {
                isDaemon = true
                start()
            }
        }

        fun write(data: ByteArray): Result<Int> {
            val readLock = fdLock.readLock()
            readLock.lock()
            try {
                if (closed || !alive || fdClosed.get()) {
                    return Result.failure(IllegalStateException("会话已结束"))
                }
                if (data.isEmpty()) return Result.success(0)
                val written = PtyNative.nativeWrite(masterFd, data, 0, data.size)
                if (written < 0) {
                    return Result.failure(IllegalStateException("写入终端失败 (errno=${-written})"))
                }
                lastActiveAtMs = System.currentTimeMillis()
                return Result.success(written)
            } finally {
                readLock.unlock()
            }
        }

        fun resize(newRows: Int, newCols: Int): Result<TerminalSessionInfo> {
            val readLock = fdLock.readLock()
            readLock.lock()
            try {
                if (closed || !alive || fdClosed.get()) {
                    return Result.failure(IllegalStateException("会话已结束"))
                }
                val r = newRows.coerceIn(5, 200)
                val c = newCols.coerceIn(20, 400)
                val rc = PtyNative.nativeSetPtyWindowSize(masterFd, r, c)
                if (rc != 0) {
                    return Result.failure(IllegalStateException("调整终端尺寸失败 (errno=${-rc})"))
                }
                rows = r
                cols = c
                lastActiveAtMs = System.currentTimeMillis()
                return Result.success(snapshot())
            } finally {
                readLock.unlock()
            }
        }

        fun readOutput(cursor: Long, waitMs: Long): TerminalOutputChunk {
            val deadline = if (waitMs > 0) System.currentTimeMillis() + waitMs else 0L
            synchronized(lock) {
                while (cursor >= nextOffset && alive && !closed && waitMs > 0) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                val truncated = cursor < headOffset
                val effectiveStart = maxOf(cursor, headOffset)
                val available = (nextOffset - effectiveStart).toInt().coerceAtLeast(0)
                val out = ByteArray(available)
                if (available > 0) {
                    val firstPos = (effectiveStart % RING_BUFFER_CAPACITY).toInt()
                    val firstLen = minOf(available, RING_BUFFER_CAPACITY - firstPos)
                    System.arraycopy(ring, firstPos, out, 0, firstLen)
                    if (firstLen < available) {
                        System.arraycopy(ring, 0, out, firstLen, available - firstLen)
                    }
                }
                return TerminalOutputChunk(
                    data = out,
                    startOffset = effectiveStart,
                    nextOffset = nextOffset,
                    truncated = truncated,
                    alive = alive && !closed,
                    exitCode = exitCode,
                )
            }
        }

        fun addListener(listener: TerminalSessionListener) {
            listeners.addIfAbsent(listener)
        }

        fun removeListener(listener: TerminalSessionListener) {
            listeners.remove(listener)
        }

        fun close() {
            if (closed) return
            closed = true
            alive = false
            // 先向尚未回收的进程组发送 SIGHUP/SIGTERM 优雅退出，再写唤醒管道立刻释放读线程与缓冲
            val needGraceKill =
                synchronized(pidLock) {
                    if (!reaped) {
                        PtyNative.nativeKillProcessGroup(pid, SIGHUP)
                        PtyNative.nativeKillProcessGroup(pid, SIGTERM)
                        true
                    } else {
                        false
                    }
                }
            wakeReadThread()
            synchronized(lock) { lock.notifyAll() }
            listeners.clear()
            if (needGraceKill) {
                Thread(
                    {
                        val deadline = System.currentTimeMillis() + CLOSE_GRACE_MS
                        synchronized(pidLock) {
                            while (!reaped) {
                                val remaining = deadline - System.currentTimeMillis()
                                if (remaining <= 0L) break
                                try {
                                    pidLock.wait(remaining)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                            if (!reaped) {
                                PtyNative.nativeKillProcessGroup(pid, SIGKILL)
                            }
                        }
                    },
                    "fg-pty-kill-$id",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        }

        private fun wakeReadThread() {
            synchronized(wakeWriteLock) {
                if (!wakeWriteClosed) {
                    PtyNative.nativeWakePipe(wakeWriteFd)
                }
            }
        }

        private fun appendOutput(chunk: ByteArray): Long {
            synchronized(lock) {
                var srcPos = 0
                var remaining = chunk.size
                while (remaining > 0) {
                    val writePos = (nextOffset % RING_BUFFER_CAPACITY).toInt()
                    val step = minOf(remaining, RING_BUFFER_CAPACITY - writePos)
                    System.arraycopy(chunk, srcPos, ring, writePos, step)
                    srcPos += step
                    remaining -= step
                    nextOffset += step
                }
                if (nextOffset - headOffset > RING_BUFFER_CAPACITY) {
                    headOffset = nextOffset - RING_BUFFER_CAPACITY
                }
                val current = nextOffset
                lock.notifyAll()
                return current
            }
        }

        private fun closeFdOnce() {
            val writeLock = fdLock.writeLock()
            writeLock.lock()
            try {
                if (fdClosed.compareAndSet(false, true)) {
                    PtyNative.nativeClose(masterFd)
                    PtyNative.nativeClose(wakeReadFd)
                    synchronized(wakeWriteLock) {
                        if (!wakeWriteClosed) {
                            wakeWriteClosed = true
                            PtyNative.nativeClose(wakeWriteFd)
                        }
                    }
                }
            } finally {
                writeLock.unlock()
            }
        }
    }
}

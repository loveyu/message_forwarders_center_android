package info.loveyu.mfca.shell

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

/** 单个活跃交互式 PTY 会话（持有 masterFd、唤醒管道与 512KB 环形输出缓冲）。 */
internal class ManagedPtySession(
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
    companion object {
        private const val RING_BUFFER_CAPACITY = 512 * 1024
        private const val CLOSE_GRACE_MS = 300L
        private const val SIGHUP = 1
        private const val SIGTERM = 15
        private const val SIGKILL = 9
    }

    val createdAtMs: Long = System.currentTimeMillis()

    private val lock = Object()
    private val fdClosed = AtomicBoolean(false)
    private val wakeWriteLock = Any()
    @Volatile private var wakeWriteClosed: Boolean = false
    private val listeners = CopyOnWriteArrayList<TerminalSessionListener>()

    // 环形输出缓冲区（受 lock 保护）
    private val ring = ByteArray(RING_BUFFER_CAPACITY)
    private val fdLock = ReentrantReadWriteLock()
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

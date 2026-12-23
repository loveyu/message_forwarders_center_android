package info.loveyu.mfca.util.http

import fi.iki.elonen.NanoHTTPD
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 有界线程池 NanoHTTPD AsyncRunner。
 *
 * 替代 NanoHTTPD 默认每连接新建无上限线程的 DefaultAsyncRunner，
 * 避免突发并发或 Keep-Alive 慢连接打爆进程线程数引发 pthread_create failed。
 */
internal class BoundedNanoHttpdRunner(
    private val namePrefix: String,
    maxThreads: Int = 32,
) : NanoHTTPD.AsyncRunner {

    private val running = Collections.synchronizedList(ArrayList<NanoHTTPD.ClientHandler>())
    private val threadCounter = AtomicInteger(0)
    private val executor =
        ThreadPoolExecutor(
            // JDK ThreadPoolExecutor 需塞满队列才扩容，corePoolSize=maxThreads 配合 allowCoreThreadTimeOut 才能按需并发并在空闲后回收
            maxThreads.coerceAtLeast(4),
            maxThreads.coerceAtLeast(4),
            60L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(maxThreads.coerceAtLeast(4) * 2),
            { runnable ->
                Thread(runnable, "$namePrefix-${threadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
        ).apply { allowCoreThreadTimeOut(true) }

    override fun closeAll() {
        val snapshot = synchronized(running) { ArrayList(running) }
        snapshot.forEach { handler ->
            runCatching { handler.close() }
        }
        runCatching { executor.shutdownNow() }
    }

    override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
        running.remove(clientHandler)
    }

    override fun exec(code: NanoHTTPD.ClientHandler) {
        running.add(code)
        try {
            executor.execute(code)
        } catch (_: RejectedExecutionException) {
            running.remove(code)
            runCatching { code.close() }
        }
    }
}

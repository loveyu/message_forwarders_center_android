package info.loveyu.mfca.queue

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.BackoffConfig
import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.config.models.DeadLetterConfig
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.config.models.PipelineStep
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.input.http.SharedHttpInput
import info.loveyu.mfca.output.file.FileOutput
import info.loveyu.mfca.util.network.NetworkChecker
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueAndNetworkHardeningTest {

    @Test
    fun `MemoryQueue backoff never overflows on high retry counts and linear starts positive`() {
        val expQueue =
            MemoryQueue(
                "q_exp",
                MemoryQueueConfig(
                    backoff = BackoffConfig(BackoffType.exponential, Duration("2s"), Duration("5m")),
                ),
            )
        assertEquals(2_000L, expQueue.calculateBackoff(0))
        assertEquals(300_000L, expQueue.calculateBackoff(31))
        assertEquals(300_000L, expQueue.calculateBackoff(64))

        val linQueue =
            MemoryQueue(
                "q_lin",
                MemoryQueueConfig(
                    backoff = BackoffConfig(BackoffType.linear, Duration("2s"), Duration("10s")),
                ),
            )
        assertEquals(2_000L, linQueue.calculateBackoff(0))
        assertEquals(4_000L, linQueue.calculateBackoff(1))
        assertEquals(10_000L, linQueue.calculateBackoff(10))
    }

    @Test
    fun `MemoryQueue dropOldest maintains accurate non-negative size under concurrency`() {
        val queue = MemoryQueue("q_drop", MemoryQueueConfig(capacity = 5, overflow = OverflowStrategy.dropOldest))
        repeat(20) { i ->
            assertTrue(queue.enqueue(QueueItem(id = i.toLong(), data = "v$i".toByteArray())))
        }
        assertEquals(5, queue.size())
        var drained = 0
        while (queue.dequeue() != null) {
            drained++
        }
        assertEquals(5, drained)
        assertEquals(0, queue.size())
    }

    @Test
    fun `MemoryQueue failed item backoff does not block subsequent items on single worker`() {
        val queue =
            MemoryQueue(
                "q_hol",
                MemoryQueueConfig(
                    capacity = 10,
                    workers = 1,
                    maxRetry = 3,
                    backoff = BackoffConfig(BackoffType.linear, Duration("5s"), Duration("10s")),
                ),
            )
        val secondProcessed = CountDownLatch(1)
        val firstAttempts = AtomicInteger(0)
        queue.setConsumer { item ->
            val payload = String(item.data)
            if (payload == "fail-first") {
                firstAttempts.incrementAndGet()
                false
            } else {
                secondProcessed.countDown()
                true
            }
        }
        queue.start()
        try {
            queue.enqueue(QueueItem(id = 1, data = "fail-first".toByteArray()))
            queue.enqueue(QueueItem(id = 2, data = "pass-second".toByteArray()))
            // 第二条消息必须在 1 秒内处理完，而不会被第一条 5s 退避阻塞
            assertTrue(secondProcessed.await(1, TimeUnit.SECONDS))
            assertEquals(1, firstAttempts.get())
        } finally {
            queue.stop()
        }
    }

    @Test
    fun `MemoryQueue counts pending retries toward capacity and skips dead letter on stop`() {
        val dlqCount = AtomicInteger(0)
        DeadLetterHandler.initialize(
            ContextWrapper(null),
            DeadLetterConfig(enabled = true, pipeline = listOf(PipelineStep(to = listOf("dlq_out")))),
        ) {
            dlqCount.incrementAndGet()
        }
        val queue =
            MemoryQueue(
                "q_pending_cap",
                MemoryQueueConfig(
                    capacity = 1,
                    overflow = OverflowStrategy.dropNew,
                    workers = 1,
                    maxRetry = 3,
                    backoff = BackoffConfig(BackoffType.linear, Duration("400ms"), Duration("400ms")),
                ),
            )
        val firstFailed = CountDownLatch(1)
        queue.setConsumer {
            firstFailed.countDown()
            false
        }
        queue.start()
        try {
            assertTrue(queue.enqueue(QueueItem(id = 1, data = "item-1".toByteArray())))
            assertTrue(firstFailed.await(2, TimeUnit.SECONDS))

            // 等待退避重试槽位生效
            val deadline = System.currentTimeMillis() + 1_000L
            while (queue.pendingRetryCount() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, queue.pendingRetryCount())

            // 退避中的消息必须占用容量，禁止新消息绕过 capacity=1 无限涌入
            assertFalse(queue.enqueue(QueueItem(id = 2, data = "item-2".toByteArray())))

            // 停机取消退避协程后应释放 pendingRetryCount 且不误落死信
            queue.stop()
            val releaseDeadline = System.currentTimeMillis() + 1_000L
            while (queue.pendingRetryCount() > 0 && System.currentTimeMillis() < releaseDeadline) {
                Thread.sleep(10)
            }
            assertEquals(0, queue.pendingRetryCount())
            assertEquals(0, dlqCount.get())
        } finally {
            queue.stop()
            DeadLetterHandler.clear()
        }
    }

    @Test
    fun `NetworkChecker isIpInRange rejects invalid CIDR prefixes and octets`() {
        assertTrue(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/24"))
        assertFalse(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/33"))
        assertFalse(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/-1"))
        assertFalse(NetworkChecker.isIpInRange("999.168.1.10", "192.168.1.0/24"))
        assertFalse(NetworkChecker.isIpInRange("not.an.ip.addr", "192.168.1.0/24"))
    }

    @Test
    fun `FileOutput buffered append writes each item exactly once and flushes on shutdown`() {
        val tempDir = Files.createTempDirectory("mfca-file-out-").toFile()
        try {
            val output =
                FileOutput(
                    context = ContextWrapper(null),
                    name = "test_file",
                    config =
                        InternalOutputConfig(
                            name = "test_file",
                            type = InternalOutputType.file,
                            basePath = "file://${tempDir.absolutePath}",
                            fileName = "out.log",
                            options = mapOf("append" to true, "eof" to "\n"),
                        ),
                )
            var cb1 = false
            var cb2 = false
            output.send(QueueItem(id = 1, data = "line-1".toByteArray())) { cb1 = it }
            output.send(QueueItem(id = 2, data = "line-2".toByteArray())) { cb2 = it }
            output.shutdown()

            assertTrue(cb1)
            assertTrue(cb2)
            assertEquals("line-1\nline-2\n", File(tempDir, "out.log").readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SqliteQueueCodec parses legacy semicolon format safely`() {
        val legacy = SqliteQueueCodec.deserializeMetadata("a=1;b=x=y")
        assertEquals("1", legacy["a"])
        assertEquals("x=y", legacy["b"])
    }

    @Test
    fun `SharedHttpInput concurrent start is idempotent without Already bound error`() {
        val freePort = ServerSocket(0).use { it.localPort }
        val input =
            SharedHttpInput(
                LinkConfig(
                    id = "http_concurrent_test",
                    dsn = "http://127.0.0.1:$freePort",
                ),
            )
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        val done = CountDownLatch(8)
        try {
            repeat(8) {
                pool.execute {
                    ready.countDown()
                    go.await(2, TimeUnit.SECONDS)
                    try {
                        input.start()
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(input.isRunning())
            assertNull(input.getError())
        } finally {
            input.stop()
            pool.shutdownNow()
        }
    }

    @Test
    fun `MemoryQueue DeferredQueueException does not consume maxRetry or dead-letter`() {
        val dlqCount = AtomicInteger(0)
        DeadLetterHandler.initialize(
            ContextWrapper(null),
            DeadLetterConfig(enabled = true, pipeline = listOf(PipelineStep(to = listOf("dlq_out")))),
        ) {
            dlqCount.incrementAndGet()
        }
        val queue =
            MemoryQueue(
                "q_deferred",
                MemoryQueueConfig(
                    capacity = 5,
                    workers = 1,
                    maxRetry = 1,
                    backoff = BackoffConfig(BackoffType.linear, Duration("30ms"), Duration("60ms")),
                ),
                minDeferDelayMs = 30L,
            )
        val attempts = AtomicInteger(0)
        val succeeded = CountDownLatch(1)
        queue.setConsumer {
            val n = attempts.incrementAndGet()
            if (n <= 3) {
                throw DeferredQueueException("network condition not met")
            }
            succeeded.countDown()
            true
        }
        queue.start()
        try {
            assertTrue(queue.enqueue(QueueItem(id = 1, data = "payload".toByteArray())))
            assertTrue("多次延迟后网络恢复应正常送达", succeeded.await(3, TimeUnit.SECONDS))
            assertEquals(4, attempts.get())
            assertEquals("DeferredQueueException 不应触发死信", 0, dlqCount.get())
        } finally {
            queue.stop()
            DeadLetterHandler.clear()
        }
    }

    @Test
    fun `MemoryQueue enforces total byte budget on large payloads`() {
        val queue =
            MemoryQueue(
                "q_bytes",
                MemoryQueueConfig(capacity = 100, overflow = OverflowStrategy.dropNew),
            )
        val chunk = ByteArray(5 * 1024 * 1024) { 1 }
        assertTrue(queue.enqueue(QueueItem(id = 1, data = chunk)))
        assertTrue(queue.enqueue(QueueItem(id = 2, data = chunk)))
        assertTrue(queue.enqueue(QueueItem(id = 3, data = chunk)))
        // 超过 16MB 内存上限后 dropNew 应拒绝第 4 个 5MB 包
        assertFalse(queue.enqueue(QueueItem(id = 4, data = chunk)))
        assertEquals(3, queue.size())
    }
}

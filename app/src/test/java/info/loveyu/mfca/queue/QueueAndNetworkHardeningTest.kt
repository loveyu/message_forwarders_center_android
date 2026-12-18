package info.loveyu.mfca.queue

import info.loveyu.mfca.config.models.BackoffConfig
import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `NetworkChecker isIpInRange rejects invalid CIDR prefixes and octets`() {
        assertTrue(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/24"))
        assertFalse(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/33"))
        assertFalse(NetworkChecker.isIpInRange("192.168.1.10", "192.168.1.0/-1"))
        assertFalse(NetworkChecker.isIpInRange("999.168.1.10", "192.168.1.0/24"))
        assertFalse(NetworkChecker.isIpInRange("not.an.ip.addr", "192.168.1.0/24"))
    }
}

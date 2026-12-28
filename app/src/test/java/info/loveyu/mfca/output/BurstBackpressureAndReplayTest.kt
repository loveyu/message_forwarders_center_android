package info.loveyu.mfca.output

import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.NotificationDedupConfig
import info.loveyu.mfca.input.notification.CapturedNotificationEvent
import info.loveyu.mfca.input.notification.NotificationDedupPreFilter
import info.loveyu.mfca.link.DEFAULT_MQTT_MAX_INFLIGHT
import info.loveyu.mfca.link.resolveMqttMaxInflight
import info.loveyu.mfca.output.internal.ShellOutput
import info.loveyu.mfca.output.notify.NotifyThrottleCoordinator
import info.loveyu.mfca.queue.MemoryQueue
import info.loveyu.mfca.queue.QueueItem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BurstBackpressureAndReplayTest {

    @Test
    fun `resolveMqttMaxInflight applies safe default and clamps bounds`() {
        assertEquals(DEFAULT_MQTT_MAX_INFLIGHT, resolveMqttMaxInflight(null))
        assertEquals(DEFAULT_MQTT_MAX_INFLIGHT, resolveMqttMaxInflight("bad"))
        assertEquals(16, resolveMqttMaxInflight("4"))
        assertEquals(128, resolveMqttMaxInflight("128"))
        assertEquals(1024, resolveMqttMaxInflight("9999"))
    }

    @Test
    fun `applyRetryJitterMs stays within configured jitter ratio`() {
        assertEquals(800L, applyRetryJitterMs(1_000L, jitterRatio = 0.2, randomUnit = 0.0))
        assertEquals(1_000L, applyRetryJitterMs(1_000L, jitterRatio = 0.2, randomUnit = 0.5))
        assertEquals(1_200L, applyRetryJitterMs(1_000L, jitterRatio = 0.2, randomUnit = 1.0))
        assertEquals(100L, applyRetryJitterMs(10L, jitterRatio = 0.2, randomUnit = 0.0))
    }

    @Test
    fun `notify throttle coordinator debounces group summary and rate limits bursts`() = runBlocking {
        var fakeClock = 10_000L
        val coordinator =
            NotifyThrottleCoordinator(
                minIntervalMs = 200L,
                summaryDebounceMs = 1_500L,
                clockMs = { fakeClock },
            )

        assertTrue(coordinator.shouldEmitSummary("grp_a"))
        fakeClock += 500L
        assertFalse(coordinator.shouldEmitSummary("grp_a"))
        assertTrue(coordinator.shouldEmitSummary("grp_b"))
        fakeClock += 1_100L
        assertTrue(coordinator.shouldEmitSummary("grp_a"))

        val realCoordinator = NotifyThrottleCoordinator(minIntervalMs = 40L, summaryDebounceMs = 500L)
        val t0 = System.nanoTime()
        realCoordinator.withRateLimit { Unit }
        realCoordinator.withRateLimit { Unit }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected rate-limited gap >= 30ms, got ${elapsedMs}ms", elapsedMs >= 30L)
    }

    @Test
    fun `shell output buildMessageEnv truncates oversized payload and headers to prevent E2BIG`() {
        val hugePayload = "A".repeat(200 * 1024)
        val hugeHeader = "B".repeat(16 * 1024)
        val item =
            QueueItem(
                data = hugePayload.toByteArray(Charsets.UTF_8),
                headers = mapOf("X-Big" to hugeHeader),
            )
        val env = ShellOutput.buildMessageEnv(emptyMap(), item)
        assertEquals(ShellOutput.MAX_ENV_DATA_CHARS, env["FG_DATA"]?.length)
        assertEquals(ShellOutput.MAX_ENV_HEADER_CHARS, env["FG_HEADER_X_BIG"]?.length)
    }

    @Test
    fun `queue item default ids are strictly unique during same-millisecond bursts`() {
        val ids = (1..200).map { QueueItem(data = "msg-$it".toByteArray()).id }.toSet()
        assertEquals(200, ids.size)
    }

    @Test
    fun `memory queue honors nextAttemptAt delay before delivering`() {
        val queue =
            MemoryQueue(
                name = "test_delayed",
                config =
                    MemoryQueueConfig(
                        capacity = 16,
                        workers = 1,
                        maxRetry = 1,
                        retryInterval = Duration("100ms"),
                    ),
            )
        val deliveredAt = AtomicLong(0L)
        val latch = CountDownLatch(1)
        queue.setConsumer {
            deliveredAt.set(System.currentTimeMillis())
            latch.countDown()
            true
        }
        queue.start()
        try {
            val enqueueTime = System.currentTimeMillis()
            val delayedItem =
                QueueItem(
                    data = "delayed".toByteArray(),
                    nextAttemptAt = enqueueTime + 120L,
                )
            assertTrue(queue.enqueue(delayedItem))
            assertTrue("Delayed item should be delivered", latch.await(2, TimeUnit.SECONDS))
            val actualDelay = deliveredAt.get() - enqueueTime
            assertTrue("Expected delay >= 80ms, actual=${actualDelay}ms", actualDelay >= 80L)
        } finally {
            queue.stop()
        }
    }

    @Test
    fun `notification dedup prefilter evicts oldest entries cleanly above 500 packages`() {
        val filter =
            NotificationDedupPreFilter(
                config = NotificationDedupConfig(enabled = true, timeWindowSec = 30),
                clockMs = { 100_000L },
            )
        fun makeEvent(pkg: String) =
            CapturedNotificationEvent(
                notifyId = 1,
                packageName = pkg,
                appName = "App",
                title = "t",
                content = "c",
                uniqueId = pkg,
                postTime = 100_000L,
                iconMd5 = null,
                iconBase64 = null,
            )

        for (i in 1..600) {
            assertNull(filter.shouldDrop(makeEvent("com.example.app$i")))
        }
        // 最早的 app1 已被 LRU 淘汰，再次出现不应被误判重复；最新的 app600 仍在窗内应判重复
        assertNull(filter.shouldDrop(makeEvent("com.example.app1")))
        assertEquals("deduped", filter.shouldDrop(makeEvent("com.example.app600")))
    }

    @Test
    fun `multi output delegates canQueueWhenUnavailable to sub outputs`() {
        val unavailableNoQueue =
            object : Output {
                override val name = "sub1"
                override val type = OutputType.mqtt
                override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) = Unit
                override fun isAvailable(): Boolean = false
            }
        val unavailableWithQueue =
            object : Output {
                override val name = "sub2"
                override val type = OutputType.mqtt
                override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) = Unit
                override fun isAvailable(): Boolean = false
                override fun canQueueWhenUnavailable(): Boolean = true
            }

        assertFalse(MultiOutput("m_none", listOf(unavailableNoQueue)).canQueueWhenUnavailable())
        assertTrue(MultiOutput("m_any", listOf(unavailableNoQueue, unavailableWithQueue)).canQueueWhenUnavailable())
    }
}

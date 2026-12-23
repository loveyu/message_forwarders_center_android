package info.loveyu.mfca.concurrency

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.debug.LiveMessageTraceSession
import info.loveyu.mfca.debug.RuleTraceRecord
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.output.file.FileOutput
import info.loveyu.mfca.pipeline.core.OutputTrace
import info.loveyu.mfca.pipeline.core.RuleExecutionTrace
import info.loveyu.mfca.pipeline.core.StepTrace
import info.loveyu.mfca.queue.MemoryQueue
import info.loveyu.mfca.queue.QueueItem
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RaceHardeningTest {

    @Test
    fun `LiveMessageTraceSession always submits INSERT before any UPDATE under concurrent callbacks`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(40) { round ->
                val events = Collections.synchronizedList(mutableListOf<String>())
                var persisted = false
                var finalStatus = ""
                val session =
                    LiveMessageTraceSession(
                        traceId = "trace-$round",
                        createdAt = System.currentTimeMillis(),
                        startNs = System.nanoTime(),
                        source = "http_in",
                        triggerType = "live",
                        inputSize = 8,
                        inputPreview = "hello-$round",
                        inputHeaders = emptyMap(),
                        expectedRuleCount = 1,
                        onPersist = { rec: RuleTraceRecord ->
                            events.add("INSERT:${rec.status}")
                            persisted = true
                            finalStatus = rec.status
                        },
                        onUpdate = { _, status, _, _, _ ->
                            events.add("UPDATE:$status")
                            assertTrue("UPDATE arrived before INSERT in round $round: $events", persisted)
                            finalStatus = status
                        },
                    )
                val trace =
                    RuleExecutionTrace(
                        ruleName = "r1",
                        steps =
                            listOf(
                                StepTrace(
                                    stepIndex = 0,
                                    outputs =
                                        listOf(
                                            OutputTrace(
                                                name = "out_a",
                                                found = true,
                                                type = "http",
                                                available = true,
                                                status = "dispatching",
                                            ),
                                            OutputTrace(
                                                name = "out_b",
                                                found = true,
                                                type = "mqtt",
                                                available = true,
                                                status = "dispatching",
                                            ),
                                        ),
                                ),
                            ),
                    )
                val startGate = CountDownLatch(1)
                val done = CountDownLatch(3)
                pool.execute {
                    startGate.await(2, TimeUnit.SECONDS)
                    try {
                        session.completeRule(0, trace)
                    } finally {
                        done.countDown()
                    }
                }
                pool.execute {
                    startGate.await(2, TimeUnit.SECONDS)
                    try {
                        session.recordAsyncOutputResult(0, 0, 0, "r1", "out_a", true, 5L)
                    } finally {
                        done.countDown()
                    }
                }
                pool.execute {
                    startGate.await(2, TimeUnit.SECONDS)
                    try {
                        session.recordAsyncOutputResult(0, 0, 1, "r1", "out_b", true, 7L)
                    } finally {
                        done.countDown()
                    }
                }
                startGate.countDown()
                assertTrue(done.await(3, TimeUnit.SECONDS))
                assertTrue("Expected at least INSERT in $events", events.isNotEmpty())
                assertTrue("First db op must be INSERT: $events", events.first().startsWith("INSERT:"))
                assertEquals("Final status must not stay dispatching: $events", "sent", finalStatus)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `MemoryQueue block overflow unblocks immediately on stop and survives concurrent start stop`() {
        val queue =
            MemoryQueue(
                "q_block_stop",
                MemoryQueueConfig(capacity = 1, workers = 2, overflow = OverflowStrategy.block),
            )
        assertTrue(queue.enqueue(QueueItem(id = 1, data = "first".toByteArray())))

        val enqueueReturned = CountDownLatch(1)
        val enqueueResult = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val producer =
            Thread {
                started.countDown()
                enqueueResult.set(queue.enqueue(QueueItem(id = 2, data = "second".toByteArray())))
                enqueueReturned.countDown()
            }
        producer.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(60)
        val stopAt = System.currentTimeMillis()
        queue.stop()
        assertTrue("Block enqueue should abort immediately on stop()", enqueueReturned.await(1, TimeUnit.SECONDS))
        assertFalse(enqueueResult.get())
        assertTrue("Stop took too long: ${System.currentTimeMillis() - stopAt}ms", System.currentTimeMillis() - stopAt < 1000)

        // 并发 start/stop 不应抛出 ConcurrentModificationException
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(20)
        val failed = AtomicBoolean(false)
        try {
            repeat(20) { i ->
                pool.execute {
                    try {
                        if (i % 2 == 0) queue.start() else queue.stop()
                    } catch (_: Throwable) {
                        failed.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(failed.get())
        } finally {
            queue.stop()
            pool.shutdownNow()
        }
    }

    @Test
    fun `FileOutput concurrent send and shutdown never loses acknowledged writes`() {
        val tempDir = Files.createTempDirectory("mfca-file-race-").toFile()
        try {
            val output =
                FileOutput(
                    context = ContextWrapper(null),
                    name = "race_file",
                    config =
                        InternalOutputConfig(
                            name = "race_file",
                            type = InternalOutputType.file,
                            basePath = "file://${tempDir.absolutePath}",
                            fileName = "race.log",
                            options = mapOf("append" to true, "eof" to "\n"),
                        ),
                )
            val total = 40
            val done = CountDownLatch(total + 1)
            val pool = Executors.newFixedThreadPool(4)
            try {
                repeat(total) { i ->
                    pool.execute {
                        try {
                            output.send(QueueItem(id = i.toLong(), data = "msg-$i".toByteArray()))
                        } finally {
                            done.countDown()
                        }
                    }
                }
                pool.execute {
                    try {
                        Thread.sleep(10)
                        output.shutdown()
                    } finally {
                        done.countDown()
                    }
                }
                assertTrue(done.await(5, TimeUnit.SECONDS))
            } finally {
                output.shutdown()
                pool.shutdownNow()
            }
            val lines = File(tempDir, "race.log").readLines().filter { it.isNotBlank() }
            assertEquals("Every acknowledged write must reach disk cleanly", total, lines.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

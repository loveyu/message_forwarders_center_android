package info.loveyu.mfca.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class LogManagerTest {

    @Before
    fun setUp() {
        LogManager.logToStdout = true
        LogManager.resumeLogs()
        LogManager.clearLogs()
    }

    @After
    fun tearDown() {
        LogManager.clearLogs()
        LogManager.logToStdout = false
    }

    @Test
    fun `logs buffered without subscribers appear immediately when subscriber enters`() =
        runBlocking {
            LogManager.logInfo("TEST", "background-1")
            LogManager.logInfo("TEST", "background-2")

            // 模拟 Compose collectAsState 首次读取 value 与开始 collect
            val initialValue = LogManager.logs.value
            assertEquals(listOf("background-1", "background-2"), initialValue.map { it.message })

            // 再写入一条仍无活跃 collector 的日志，随后进入 collect 应立即收到完整列表
            LogManager.logInfo("TEST", "background-3")
            val firstEmitted = CompletableDeferred<List<LogEntry>>()
            val job =
                launch(Dispatchers.Default) {
                    LogManager.logs.collect { list ->
                        if (!firstEmitted.isCompleted) {
                            firstEmitted.complete(list)
                        }
                    }
                }
            try {
                val received = withTimeout(2_000L) { firstEmitted.await() }
                assertEquals(
                    listOf("background-1", "background-2", "background-3"),
                    received.map { it.message },
                )
            } finally {
                job.cancel()
            }
        }

    @Test
    fun `burst logs within throttle window flush trailing entries to active subscriber`() =
        runBlocking {
            val subscribed = CompletableDeferred<Unit>()
            val allDelivered = CompletableDeferred<List<LogEntry>>()
            val job =
                launch(Dispatchers.Default) {
                    LogManager.logs.collect { list ->
                        if (!subscribed.isCompleted) subscribed.complete(Unit)
                        if (list.size >= 5 && !allDelivered.isCompleted) {
                            allDelivered.complete(list)
                        }
                    }
                }
            try {
                withTimeout(2_000L) { subscribed.await() }
                repeat(5) { idx -> LogManager.logInfo("BURST", "msg-$idx") }

                val received = withTimeout(2_000L) { allDelivered.await() }
                assertEquals(
                    listOf("msg-0", "msg-1", "msg-2", "msg-3", "msg-4"),
                    received.map { it.message },
                )
            } finally {
                job.cancel()
            }
        }

    @Test
    fun `controlState reflects pause and resume transitions`() {
        LogManager.pauseLogs()
        assertEquals(true, LogManager.controlState.value.isPaused)

        LogManager.resumeLogs()
        assertEquals(false, LogManager.controlState.value.isPaused)
    }
}

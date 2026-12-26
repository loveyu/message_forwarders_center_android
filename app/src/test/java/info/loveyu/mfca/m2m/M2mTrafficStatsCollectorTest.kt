package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M2mTrafficStatsCollectorTest {

    @Test
    fun `parseProcNetDevLine handles both spaced and no-space large byte counters`() {
        val spaced = "  tun0:  12345  100  0  0  0  0  0  0  67890  200  0  0  0  0  0  0"
        val res1 = M2mTrafficStatsCollector.parseProcNetDevLine(spaced, "tun0")
        assertNotNull(res1)
        assertEquals(12345L, res1!!.first)
        assertEquals(67890L, res1.second)

        val largeNoSpace = "tun0:123456789012  999  0  0  0  0  0  0  987654321098  888  0  0  0  0  0  0"
        val res2 = M2mTrafficStatsCollector.parseProcNetDevLine(largeNoSpace, "tun0")
        assertNotNull(res2)
        assertEquals(123456789012L, res2!!.first)
        assertEquals(987654321098L, res2.second)
    }

    @Test
    fun `applyNativeTrafficStats tracks deltas and resets baseline after core restart`() {
        val collector = M2mTrafficStatsCollector()

        // 首帧建基线
        collector.applyNativeTrafficStats(upRate = 100, downRate = 200, upTotal = 1000, downTotal = 2000, now = 1000L)
        val first = collector.trafficStats.value!!
        assertEquals(0L, first.totalRxBytes)
        assertEquals(0L, first.totalTxBytes)
        assertEquals(200L, first.rxSpeed)
        assertEquals(100L, first.txSpeed)

        // 增量更新
        collector.applyNativeTrafficStats(upRate = 50, downRate = 80, upTotal = 1500, downTotal = 2800, now = 2000L)
        val second = collector.trafficStats.value!!
        assertEquals(800L, second.totalRxBytes)
        assertEquals(500L, second.totalTxBytes)

        // 核心重启导致累计计数回零时自动重设基线
        collector.applyNativeTrafficStats(upRate = 10, downRate = 20, upTotal = 30, downTotal = 60, now = 3000L)
        val afterRestart = collector.trafficStats.value!!
        assertEquals(60L, afterRestart.totalRxBytes)
        assertEquals(30L, afterRestart.totalTxBytes)
    }

    @Test
    fun `parseTrafficStreamLine parses valid totals and rejects invalid lines`() {
        val parsed = M2mTrafficStatsCollector.parseTrafficStreamLine("""{"up":12,"down":34,"upTotal":567,"downTotal":890}""")
        assertEquals(890L to 567L, parsed)
        assertNull(M2mTrafficStatsCollector.parseTrafficStreamLine("""{"up":12,"down":34}"""))
        assertNull(M2mTrafficStatsCollector.parseTrafficStreamLine("not-json"))
    }

    @Test
    fun `polling wakes immediately on subscriber enter and zeroes stale speeds on leave`() =
        runBlocking {
            val collector = M2mTrafficStatsCollector()
            val refreshed = AtomicInteger(0)
            val firstSampleDone = CompletableDeferred<Unit>()

            collector.startPollingLoop(scope = this, pollIntervalMs = 5_000L) {
                val n = refreshed.incrementAndGet()
                collector.applyNativeTrafficStats(
                    upRate = 128L,
                    downRate = 512L,
                    upTotal = n * 1000L,
                    downTotal = n * 2000L,
                    now = n * 1000L,
                )
                firstSampleDone.complete(Unit)
            }

            try {
                // 无订阅者时不执行后台轮询
                delay(50)
                assertEquals(0, refreshed.get())

                // 订阅者进入后立即唤醒首次采样（无需等待长周期）
                val subJob = launch(Dispatchers.Default) { collector.trafficStats.collect {} }
                withTimeout(1_000L) { firstSampleDone.await() }
                assertTrue(refreshed.get() >= 1)
                assertEquals(512L, collector.trafficStats.value?.rxSpeed)

                // 订阅者离开后瞬时速度清零，避免下次进入闪现过期速率
                subJob.cancel()
                subJob.join()
                withTimeout(1_000L) {
                    while (collector.trafficStats.value?.rxSpeed != 0L) {
                        delay(10)
                    }
                }
                assertEquals(0L, collector.trafficStats.value?.rxSpeed)
                assertEquals(0L, collector.trafficStats.value?.txSpeed)
            } finally {
                collector.stopTrafficPolling()
            }
        }

    @Test
    fun `computeTrafficStats avoids stale average speed after idle gap`() {
        val collector = M2mTrafficStatsCollector()
        collector.computeTrafficStats(rx = 1_000L, tx = 500L, now = 1_000L)
        collector.computeTrafficStats(rx = 2_000L, tx = 1_500L, now = 2_000L)
        assertEquals(1_000L, collector.trafficStats.value?.rxSpeed)

        // 模拟长时间无订阅后恢复
        collector.onSubscribersCleared()
        assertEquals(0L, collector.trafficStats.value?.rxSpeed)

        collector.computeTrafficStats(rx = 50_000L, tx = 20_000L, now = 3_600_000L)
        val afterIdle = collector.trafficStats.value!!
        assertEquals(49_000L, afterIdle.totalRxBytes)
        assertEquals(19_500L, afterIdle.totalTxBytes)
        assertEquals(0L, afterIdle.rxSpeed)
        assertEquals(0L, afterIdle.txSpeed)
    }
}

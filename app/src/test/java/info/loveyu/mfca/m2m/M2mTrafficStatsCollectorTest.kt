package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
}

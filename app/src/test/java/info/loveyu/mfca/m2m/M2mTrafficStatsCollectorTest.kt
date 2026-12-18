package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}

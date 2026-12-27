package info.loveyu.mfca.util.network

import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.util.MonotonicClock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkAndSchedulerHardeningTest {

    @Test
    fun `isVirtualTunnelInterface filters VPN tunnel interfaces and keeps physical NICs`() {
        assertTrue(NetworkChecker.isVirtualTunnelInterface("tun0"))
        assertTrue(NetworkChecker.isVirtualTunnelInterface("TUN1"))
        assertTrue(NetworkChecker.isVirtualTunnelInterface("tap0"))
        assertTrue(NetworkChecker.isVirtualTunnelInterface("ppp0"))
        assertTrue(NetworkChecker.isVirtualTunnelInterface("dummy0"))
        assertTrue(NetworkChecker.isVirtualTunnelInterface("utun3"))

        assertFalse(NetworkChecker.isVirtualTunnelInterface("wlan0"))
        assertFalse(NetworkChecker.isVirtualTunnelInterface("eth0"))
        assertFalse(NetworkChecker.isVirtualTunnelInterface("rmnet_data0"))
        assertFalse(NetworkChecker.isVirtualTunnelInterface(null))
    }

    @Test
    fun `monotonic clock returns non-negative progression in JVM tests`() {
        val t1 = MonotonicClock.elapsedRealtimeMs()
        val t2 = MonotonicClock.elapsedRealtimeMs()
        assertTrue("Expected monotonic non-decreasing clock: t1=$t1 t2=$t2", t2 >= t1)
    }

    @Test
    fun `debug api expireIfNeeded is a safe no-op when server is not running`() {
        assertFalse(DebugApiManager.expireIfNeeded(MonotonicClock.elapsedRealtimeMs() + 10_000_000L))
    }
}

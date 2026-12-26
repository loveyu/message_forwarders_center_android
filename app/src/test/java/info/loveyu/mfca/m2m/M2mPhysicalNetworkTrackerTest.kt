package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.util.MfcaM2mPhysicalNetworkTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M2mPhysicalNetworkTrackerTest {

    @Test
    fun `validated cellular outranks unvalidated wifi`() {
        val unvalidatedWifi =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_WIFI,
                validated = false,
                losing = false,
            )
        val validatedCellular =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_CELLULAR,
                validated = true,
                losing = false,
            )

        assertTrue(
            "Validated cellular ($validatedCellular) must outrank unvalidated wifi ($unvalidatedWifi)",
            validatedCellular > unvalidatedWifi,
        )
    }

    @Test
    fun `validated cellular outranks losing validated wifi`() {
        val losingWifi =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_WIFI,
                validated = true,
                losing = true,
            )
        val validatedCellular =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_CELLULAR,
                validated = true,
                losing = false,
            )

        assertTrue(
            "Validated cellular ($validatedCellular) must outrank losing wifi ($losingWifi)",
            validatedCellular > losingWifi,
        )
    }

    @Test
    fun `validated networks follow ethernet greater than wifi greater than cellular`() {
        val ethernet =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_ETHERNET,
                validated = true,
                losing = false,
            )
        val wifi =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_WIFI,
                validated = true,
                losing = false,
            )
        val cellular =
            MfcaM2mPhysicalNetworkTracker.scorePhysicalNetwork(
                transportRank = MfcaM2mPhysicalNetworkTracker.TRANSPORT_RANK_CELLULAR,
                validated = true,
                losing = false,
            )

        assertTrue(ethernet > wifi)
        assertTrue(wifi > cellular)
    }

    @Test
    fun `buildLinkSignature ignores ipv6 privacy rotation on dual-stack networks`() {
        val before =
            MfcaM2mPhysicalNetworkTracker.buildLinkSignature(
                interfaceName = "wlan0",
                ipv4Addrs = listOf("192.168.1.100"),
                ipv4Gateways = listOf("192.168.1.1"),
                ipv6Gateways = listOf("240e:1::1"),
            )
        val afterIpv6Rotation =
            MfcaM2mPhysicalNetworkTracker.buildLinkSignature(
                interfaceName = "wlan0",
                ipv4Addrs = listOf("192.168.1.100"),
                ipv4Gateways = listOf("192.168.1.1"),
                ipv6Gateways = listOf("240e:2::99"),
            )
        val afterIpv4Change =
            MfcaM2mPhysicalNetworkTracker.buildLinkSignature(
                interfaceName = "wlan0",
                ipv4Addrs = listOf("192.168.1.105"),
                ipv4Gateways = listOf("192.168.1.1"),
                ipv6Gateways = listOf("240e:2::99"),
            )
        assertEquals(before, afterIpv6Rotation)
        assertNotEquals(before, afterIpv4Change)

        val ipv6Only1 =
            MfcaM2mPhysicalNetworkTracker.buildLinkSignature(
                interfaceName = "rmnet0",
                ipv4Addrs = emptyList(),
                ipv4Gateways = emptyList(),
                ipv6Gateways = listOf("2409:8900::1"),
            )
        val ipv6Only2 =
            MfcaM2mPhysicalNetworkTracker.buildLinkSignature(
                interfaceName = "rmnet0",
                ipv4Addrs = emptyList(),
                ipv4Gateways = emptyList(),
                ipv6Gateways = listOf("2409:8900::2"),
            )
        assertNotEquals(ipv6Only1, ipv6Only2)
    }

    @Test
    fun `bindFailureGuard cools down failing network and throttles repeated warnings`() {
        val guard =
            MfcaM2mPhysicalNetworkTracker.BindFailureGuard(
                cooldownMs = 5_000L,
                warnThrottleMs = 30_000L,
            )

        assertFalse(guard.isBackedOff("net-254", nowMs = 1_000L))
        assertTrue(guard.onFailure("net-254", nowMs = 1_000L))
        assertTrue(guard.isBackedOff("net-254", nowMs = 3_000L))
        assertFalse(guard.isBackedOff("net-247", nowMs = 3_000L))

        // 并发或冷却期后再次失败时，30s 节流窗口内不再重复打 WARN
        assertFalse(guard.onFailure("net-254", nowMs = 1_050L))
        assertFalse(guard.isBackedOff("net-254", nowMs = 6_050L))
        assertFalse(guard.onFailure("net-254", nowMs = 6_050L))

        // 超过节流窗口或切换网络后重新允许 WARN
        assertTrue(guard.onFailure("net-254", nowMs = 31_000L))
        assertTrue(guard.onFailure("net-259", nowMs = 31_500L))

        // 重置后恢复初始状态
        guard.reset()
        assertFalse(guard.isBackedOff("net-259", nowMs = 31_600L))
        assertTrue(guard.onFailure("net-259", nowMs = 31_600L))
    }
}

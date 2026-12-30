package info.loveyu.mfca.util.network

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.debug.DebugApiServer
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.link.LinkNetworkMonitor
import info.loveyu.mfca.service.TickWakeupHelper
import info.loveyu.mfca.ui.main.ConfigPermissionHelper
import info.loveyu.mfca.util.MonotonicClock
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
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
    fun `monotonic clock returns positive and advancing timestamps in JVM tests`() {
        val t1 = MonotonicClock.elapsedRealtimeMs()
        Thread.sleep(15L)
        val t2 = MonotonicClock.elapsedRealtimeMs()
        assertTrue("Expected positive monotonic clock: t1=$t1", t1 > 0L)
        assertTrue("Expected advancing monotonic clock: t1=$t1 t2=$t2", t2 > t1)
    }

    @Test
    fun `debug api expireIfNeeded is a safe no-op when server is not running`() {
        assertFalse(DebugApiManager.expireIfNeeded(MonotonicClock.elapsedRealtimeMs() + 10_000_000L))
    }

    @Test
    fun `expired debug api server delivers HTTP 503 JSON before stopping asynchronously`() {
        val port = ServerSocket(0).use { it.localPort }
        val stopExecutor = Executors.newSingleThreadScheduledExecutor()
        val stoppedLatch = CountDownLatch(1)
        lateinit var server: DebugApiServer
        val fakeCtx =
            object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
        server =
            DebugApiServer(
                context = fakeCtx,
                listenPort = port,
                initialToken = "test-token",
                expirationChecker = {
                    stopExecutor.schedule(
                        {
                            server.stopServer()
                            stoppedLatch.countDown()
                        },
                        250L,
                        TimeUnit.MILLISECONDS,
                    )
                    true
                },
            )
        server.startServer()
        try {
            val conn =
                URL("http://127.0.0.1:$port/api/debug/health")
                    .openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.connectTimeout = 2_000
            conn.readTimeout = 2_000
            val code = conn.responseCode
            val body = (conn.errorStream ?: conn.inputStream).bufferedReader().use { it.readText() }
            conn.disconnect()

            assertEquals(503, code)
            assertTrue("Expected expired JSON body, got: $body", body.contains("debug api expired"))
            assertTrue("Server should stop asynchronously", stoppedLatch.await(2, TimeUnit.SECONDS))
        } finally {
            server.stopServer()
            stopExecutor.shutdownNow()
        }
    }

    @Test
    fun `shouldReconnectOnAvailable ignores VPN tunnel churn when physical network is unchanged`() {
        // VPN 上线/下线，但底层物理 WiFi 句柄与传输类型不变 -> 不应误拆连接或停 udp2raw
        assertFalse(
            LinkNetworkMonitor.shouldReconnectOnAvailable(
                prevPhysicalHandle = 297L,
                newPhysicalHandle = 297L,
                prevTransport = LinkManager.NetworkType.WIFI,
                newTransport = LinkManager.NetworkType.WIFI,
            ),
        )
        // 同类型 WiFi 切换不同物理网络句柄（换路由/换网段） -> 应重连
        assertTrue(
            LinkNetworkMonitor.shouldReconnectOnAvailable(
                prevPhysicalHandle = 297L,
                newPhysicalHandle = 305L,
                prevTransport = LinkManager.NetworkType.WIFI,
                newTransport = LinkManager.NetworkType.WIFI,
            ),
        )
        // WiFi -> Mobile 传输切换 -> 应重连
        assertTrue(
            LinkNetworkMonitor.shouldReconnectOnAvailable(
                prevPhysicalHandle = 297L,
                newPhysicalHandle = 297L,
                prevTransport = LinkManager.NetworkType.WIFI,
                newTransport = LinkManager.NetworkType.MOBILE,
            ),
        )
        // 首次连接（prev 为 null / UNKNOWN） -> 不应视为切网
        assertFalse(
            LinkNetworkMonitor.shouldReconnectOnAvailable(
                prevPhysicalHandle = null,
                newPhysicalHandle = 297L,
                prevTransport = LinkManager.NetworkType.UNKNOWN,
                newTransport = LinkManager.NetworkType.WIFI,
            ),
        )
    }

    @Test
    fun `config permission helper treats Android 14 partial media grant as satisfied`() {
        val required = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_MEDIA_IMAGES)
        val partialOnly: (String) -> Boolean = { perm ->
            perm == Manifest.permission.ACCESS_FINE_LOCATION ||
                perm == Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        }

        val missingOnApi34 =
            ConfigPermissionHelper.filterMissingPermissions(
                required = required,
                isGranted = partialOnly,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            )
        assertTrue(missingOnApi34.isEmpty())

        val missingOnApi33 =
            ConfigPermissionHelper.filterMissingPermissions(
                required = required,
                isGranted = partialOnly,
                sdkInt = Build.VERSION_CODES.TIRAMISU,
            )
        assertEquals(listOf(Manifest.permission.READ_MEDIA_IMAGES), missingOnApi33)
    }

    @Test
    fun `resolveAlarmDegradationWarning detects missing battery whitelist even when exact alarm is allowed`() {
        assertTrue(
            TickWakeupHelper.resolveAlarmDegradationWarning(
                canScheduleExactAlarms = false,
                batteryOptimizationIgnored = false,
            )!!.contains("非精确闹钟"),
        )
        assertTrue(
            TickWakeupHelper.resolveAlarmDegradationWarning(
                canScheduleExactAlarms = true,
                batteryOptimizationIgnored = false,
            )!!.contains("电池优化白名单"),
        )
        assertEquals(
            null,
            TickWakeupHelper.resolveAlarmDegradationWarning(
                canScheduleExactAlarms = true,
                batteryOptimizationIgnored = true,
            ),
        )
    }

    @Test
    fun `NetworkConditionChecker rejects empty or unknown condition keys instead of matching all networks`() {
        val wifiSnap =
            NetworkChecker.NetworkSnapshot(
                networkType = "wifi",
                ssid = "Office-WiFi",
                bssid = "AA:BB:CC:DD:EE:FF",
                ipAddress = "10.0.1.5",
            )
        assertFalse("空条件串不应误判为 matched=true", NetworkConditionChecker.checkConditionSnapshot(wifiSnap, "").matched)
        assertFalse("纯空白条件串不应误判为 matched=true", NetworkConditionChecker.checkConditionSnapshot(wifiSnap, "   ").matched)
        assertFalse("拼写错误条件键不应误判为 matched=true", NetworkConditionChecker.checkConditionSnapshot(wifiSnap, "net=wifi").matched)
        assertFalse(
            "混合未知条件键不应被静默忽略",
            NetworkConditionChecker.checkConditionSnapshot(wifiSnap, "network=wifi&unknownKey=1").matched,
        )
        assertTrue(NetworkConditionChecker.checkConditionSnapshot(wifiSnap, "network=wifi&ssid=Office-WiFi").matched)
    }
}

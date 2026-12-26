package info.loveyu.mfca.debug

import info.loveyu.mfca.util.network.CellTowerInfo
import info.loveyu.mfca.util.network.NetworkChecker
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.BindException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DebugApiCoreTest {

    @Test
    fun `generateRandomToken returns 32 hex chars and is unique`() {
        val t1 = DebugPortBinder.generateRandomToken()
        val t2 = DebugPortBinder.generateRandomToken()
        assertEquals(32, t1.length)
        assertTrue(t1.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(t1, t2)
    }

    @Test
    fun `bindWithPortReuseOrRotate reuses preferred port when available`() {
        val attempted = mutableListOf<Int>()
        val bound =
            DebugPortBinder.bindWithPortReuseOrRotate(preferredPort = 34567) { port ->
                attempted.add(port)
            }
        assertEquals(34567, bound)
        assertEquals(listOf(34567), attempted)
    }

    @Test
    fun `bindWithPortReuseOrRotate rotates when preferred port is occupied`() {
        val attempted = mutableListOf<Int>()
        val bound =
            DebugPortBinder.bindWithPortReuseOrRotate(preferredPort = 34567) { port ->
                attempted.add(port)
                if (port == 34567) {
                    throw BindException("Address already in use")
                }
            }
        assertNotEquals(34567, bound)
        assertTrue(bound in 1024..65535)
        assertEquals(34567, attempted.first())
        assertEquals(bound, attempted.last())
    }

    @Test
    fun `bindWithPortReuseOrRotate picks random port when preferred is zero`() {
        var calledPort = -1
        val bound =
            DebugPortBinder.bindWithPortReuseOrRotate(preferredPort = 0) { port ->
                calledPort = port
            }
        assertEquals(calledPort, bound)
        assertTrue(bound in 20_000..59_999)
    }

    @Test(expected = IOException::class)
    fun `bindWithPortReuseOrRotate propagates IOException when all binds fail`() {
        DebugPortBinder.bindWithPortReuseOrRotate(preferredPort = 34567) {
            throw BindException("always occupied")
        }
    }

    @Test
    fun `isAuthorized supports Bearer and X-Debug-Token and rejects invalid tokens`() {
        val expected = "0123456789abcdef0123456789abcdef"

        assertTrue(
            DebugApiServer.isAuthorized(
                mapOf("authorization" to "Bearer $expected"),
                expected,
            ),
        )
        assertTrue(
            DebugApiServer.isAuthorized(
                mapOf("authorization" to "bearer  $expected "),
                expected,
            ),
        )
        assertTrue(
            DebugApiServer.isAuthorized(
                mapOf("x-debug-token" to expected),
                expected,
            ),
        )
        assertFalse(DebugApiServer.isAuthorized(emptyMap(), expected))
        assertFalse(
            DebugApiServer.isAuthorized(
                mapOf("authorization" to "Bearer wrong-token"),
                expected,
            ),
        )
        assertFalse(
            DebugApiServer.isAuthorized(
                mapOf("authorization" to "Bearer $expected"),
                "",
            ),
        )
    }

    @Test
    fun `parseQueryParams decodes values and ignores empty pairs`() {
        val parsed = DebugApiServer.parseQueryParams("tag=CONFIG%2CRULE&sinceId=42&&flag")
        assertEquals("CONFIG,RULE", parsed["tag"])
        assertEquals("42", parsed["sinceId"])
        assertEquals("", parsed["flag"])
    }

    @Test
    fun `DebugApiState remainingMs clamps to zero when stopped or expired`() {
        val running = DebugApiState(isRunning = true, expiresAtMs = 10_000L)
        assertEquals(4_000L, running.remainingMs(nowMs = 6_000L))
        assertEquals(0L, running.remainingMs(nowMs = 12_000L))

        val stopped = DebugApiState(isRunning = false, expiresAtMs = 10_000L)
        assertEquals(0L, stopped.remainingMs(nowMs = 6_000L))
    }

    @Test
    fun `ScreenshotSize parses presets and scales proportionally`() {
        assertEquals(ScreenshotSize.SMALL, ScreenshotSize.parseOrNull("small"))
        assertEquals(ScreenshotSize.MEDIUM, ScreenshotSize.parseOrNull("MEDIUM"))
        assertEquals(ScreenshotSize.LARGE, ScreenshotSize.parseOrNull("large"))
        assertEquals(ScreenshotSize.ORIGINAL, ScreenshotSize.parseOrNull("original"))
        assertEquals(null, ScreenshotSize.parseOrNull(null))
        assertEquals(null, ScreenshotSize.parseOrNull("invalid"))

        assertEquals(480 to 1067, DebugScreenshotHelper.computeTargetDimensions(1220, 2712, ScreenshotSize.SMALL))
        assertEquals(720 to 1601, DebugScreenshotHelper.computeTargetDimensions(1220, 2712, ScreenshotSize.MEDIUM))
        assertEquals(1080 to 2401, DebugScreenshotHelper.computeTargetDimensions(1220, 2712, ScreenshotSize.LARGE))
        assertEquals(1220 to 2712, DebugScreenshotHelper.computeTargetDimensions(1220, 2712, ScreenshotSize.ORIGINAL))
        // 原图宽度小于目标档位时不放大
        assertEquals(400 to 800, DebugScreenshotHelper.computeTargetDimensions(400, 800, ScreenshotSize.SMALL))
    }

    @Test
    fun `resolveWebAssetPath normalizes routes and blocks traversal`() {
        assertEquals("web/index.html", DebugApiServer.resolveWebAssetPath("/"))
        assertEquals("web/index.html", DebugApiServer.resolveWebAssetPath(""))
        assertEquals("web/static/app.js", DebugApiServer.resolveWebAssetPath("/static/app.js"))
        assertEquals("web/components", DebugApiServer.resolveWebAssetPath("/components?tab=1"))
        assertEquals(null, DebugApiServer.resolveWebAssetPath("/../config_schema.md"))
        assertEquals(null, DebugApiServer.resolveWebAssetPath("/static/../../etc/passwd"))
        assertEquals(null, DebugApiServer.resolveWebAssetPath("/static\\app.js"))

        assertTrue(DebugApiServer.isStaticAssetPath("/static/index-abc.js"))
        assertTrue(DebugApiServer.isStaticAssetPath("/favicon.svg"))
        assertFalse(DebugApiServer.isStaticAssetPath("/components"))
        assertFalse(DebugApiServer.isStaticAssetPath("/rule-lab"))

        assertEquals("text/html; charset=utf-8", DebugApiServer.guessMimeType("web/index.html"))
        assertEquals(
            "application/javascript; charset=utf-8",
            DebugApiServer.guessMimeType("web/static/index.js"),
        )
        assertEquals("text/css; charset=utf-8", DebugApiServer.guessMimeType("web/static/index.css"))
        assertEquals("image/svg+xml", DebugApiServer.guessMimeType("web/favicon.svg"))
    }

    @Test
    fun `resolveClientIp extracts forwarded headers safely and formats via peer`() {
        assertEquals("127.0.0.1", DebugApiServer.resolveClientIp("127.0.0.1", emptyMap()))
        assertEquals(
            "10.4.125.53 (via 127.0.0.1)",
            DebugApiServer.resolveClientIp(
                "127.0.0.1",
                mapOf("x-forwarded-for" to "10.4.125.53, 10.4.125.1"),
            ),
        )
        assertEquals(
            "10.4.125.53 (via 127.0.0.1)",
            DebugApiServer.resolveClientIp(
                "::ffff:127.0.0.1",
                mapOf("x-real-ip" to "::ffff:10.4.125.53"),
            ),
        )
        assertEquals(
            "10.4.125.53",
            DebugApiServer.resolveClientIp(
                "10.4.125.53",
                mapOf("x-forwarded-for" to "10.4.125.53"),
            ),
        )
        // 含非法字符的伪造头应被忽略并回退到直连地址
        assertEquals(
            "127.0.0.1",
            DebugApiServer.resolveClientIp(
                "127.0.0.1",
                mapOf("x-forwarded-for" to "10.0.0.1\r\nInjected"),
            ),
        )
    }

    @Test
    fun `network normalizers strip invalid placeholders and ipv6 scope`() {
        assertEquals("OfficeWiFi", NetworkChecker.normalizeSsid("\"OfficeWiFi\""))
        assertNull(NetworkChecker.normalizeSsid("\"<unknown ssid>\""))
        assertNull(NetworkChecker.normalizeSsid("   "))

        assertEquals("aa:bb:cc:dd:ee:ff", NetworkChecker.normalizeBssid("aa:bb:cc:dd:ee:ff"))
        assertNull(NetworkChecker.normalizeBssid("02:00:00:00:00:00"))
        assertNull(NetworkChecker.normalizeBssid(""))

        assertEquals("2409:8a1e::1", NetworkChecker.normalizeIpv6Address("2409:8a1e::1%wlan0"))
        assertNull(NetworkChecker.normalizeIpv6Address("   "))
    }

    @Test
    fun `CellTowerInfo toJson serializes fields and nulls`() {
        val json =
            CellTowerInfo(
                    type = "NR",
                    id = "nr:1a2b3c",
                    cellId = 0x1a2b3cL,
                    tacOrLac = 12345,
                    pciOrPsc = 321,
                    dbm = -95,
                    operatorName = "CMCC",
                    mcc = "460",
                    mnc = "00",
                    registered = true,
                )
                .toJson()

        assertEquals("NR", json.getString("type"))
        assertEquals("nr:1a2b3c", json.getString("id"))
        assertEquals(0x1a2b3cL, json.getLong("cellId"))
        assertEquals(12345, json.getInt("tacOrLac"))
        assertEquals(321, json.getInt("pciOrPsc"))
        assertEquals(-95, json.getInt("dbm"))
        assertEquals("CMCC", json.getString("operatorName"))
        assertTrue(json.getBoolean("registered"))
    }

    @Test
    fun `readRequestBody rejects premature EOF and chunked transfer encoding`() {
        assertEquals(
            "hello",
            DebugApiServer.readRequestBody(
                mapOf("content-length" to "5"),
                ByteArrayInputStream("hello".toByteArray()),
            ),
        )
        try {
            DebugApiServer.readRequestBody(
                mapOf("content-length" to "10"),
                ByteArrayInputStream("short".toByteArray()),
            )
            fail("Expected IOException on premature EOF")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("未完整传输"))
        }
        try {
            DebugApiServer.readRequestBody(
                mapOf("transfer-encoding" to "chunked", "content-length" to "5"),
                ByteArrayInputStream("hello".toByteArray()),
            )
            fail("Expected LengthRequiredException for chunked")
        } catch (_: DebugApiServer.LengthRequiredException) {
            // expected
        }
    }

    @Test
    fun `Syncthing isSameOriginRequest handles IPv6 host literals with and without ports`() {
        assertTrue(
            DebugApiSyncthingHandlers.isSameOriginRequest(
                mapOf("host" to "[::1]:18080", "origin" to "http://[::1]:18080"),
            ),
        )
        assertTrue(
            DebugApiSyncthingHandlers.isSameOriginRequest(
                mapOf("host" to "[::1]", "origin" to "http://[::1]"),
            ),
        )
        assertFalse(
            DebugApiSyncthingHandlers.isSameOriginRequest(
                mapOf("host" to "[::1]:18080", "origin" to "http://[::1]:9999"),
            ),
        )
        assertFalse(
            DebugApiSyncthingHandlers.isSameOriginRequest(
                mapOf("host" to "127.0.0.1:18080", "origin" to "http://evil.example:18080"),
            ),
        )
    }
}

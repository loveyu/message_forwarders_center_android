package info.loveyu.mfca.util

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.util.http.HttpDownloader
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndHttpDownloaderTest {

    @Test
    fun `redactUrl masks http ws mqtt socks userinfo and query secrets`() {
        assertEquals(
            "https://***@example.com/sub?token=***&mode=full",
            SensitiveRedactor.redactUrl("https://user:pass@example.com/sub?token=abc123&mode=full"),
        )
        assertEquals(
            "socks5h://***@127.0.0.1:1080",
            SensitiveRedactor.redactUrl("socks5h://alice:s3cr3t@127.0.0.1:1080"),
        )
        assertEquals(
            "wss://gotify.example.com/stream?token=***",
            SensitiveRedactor.redactUrl("wss://gotify.example.com/stream?token=xyz"),
        )
    }

    @Test
    fun `redactHeaders and redactCliArgs mask credentials`() {
        val redacted =
            SensitiveRedactor.redactHeaders(
                mapOf(
                    "Authorization" to "Bearer top-secret",
                    "X-Gotify-Key" to "app-key",
                    "Content-Type" to "application/json",
                ),
            )
        assertEquals("***", redacted["Authorization"])
        assertEquals("***", redacted["X-Gotify-Key"])
        assertEquals("application/json", redacted["Content-Type"])

        val cli = SensitiveRedactor.redactCliArgs(listOf("-c", "-l", "127.0.0.1:4000", "-k", "mySecretKey"))
        assertFalse(cli.contains("mySecretKey"))
        assertTrue(cli.contains("-k ***"))
    }

    @Test
    fun `sanitizeSafeFileName rejects dot traversal`() {
        assertEquals("unnamed", SensitiveRedactor.sanitizeSafeFileName(".."))
        assertEquals("unnamed", SensitiveRedactor.sanitizeSafeFileName("."))
        assertEquals("unnamed", SensitiveRedactor.sanitizeSafeFileName("../evil"))
        assertEquals("my_profile-1.yaml", SensitiveRedactor.sanitizeSafeFileName("my_profile-1.yaml"))
    }

    @Test
    fun `parseProxy handles socks5 with userinfo and default ports`() {
        val socks = HttpDownloader.parseProxy("socks5://user:pass@127.0.0.1:10808")
        assertNotNull(socks)
        assertEquals(Proxy.Type.SOCKS, socks!!.type())
        val addr = socks.address() as InetSocketAddress
        assertEquals("127.0.0.1", addr.hostString)
        assertEquals(10808, addr.port)

        val httpDefault = HttpDownloader.parseProxy("http://proxy.local")
        assertEquals(Proxy.Type.HTTP, httpDefault!!.type())
        assertEquals(8080, (httpDefault.address() as InetSocketAddress).port)
    }

    @Test
    fun `StoragePathResolver rejects path traversal outside root`() {
        val traversal =
            runCatching {
                StoragePathResolver.resolveFile(
                    path = "data://../../shared_prefs/mfca_prefs.xml",
                    externalFilesDir = null,
                    filesDir = java.io.File("/tmp/app-files"),
                    cacheDir = java.io.File("/tmp/app-cache"),
                    sdcardDir = java.io.File("/tmp/sdcard"),
                )
            }.exceptionOrNull()
        assertTrue(traversal is SecurityException)
    }

    @Test
    fun `ConfigLoader loadConfig is thread-safe under concurrent calls`() {
        val yaml =
            """
            version: "1.0"
            outputs:
              http:
                - name: out1
                  url: https://example.com/hook
                  method: POST
                  timeout: 15s
            rules:
              - name: r1
                from: in1
                pipeline:
                  - to: [out1]
            """.trimIndent()

        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..32).map { Callable { ConfigLoader.loadConfig(yaml) } }
            val results = pool.invokeAll(tasks).map { it.get() }
            assertEquals(32, results.size)
            results.forEach { cfg ->
                assertEquals("1.0", cfg.version)
                assertEquals(1, cfg.rules.size)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}

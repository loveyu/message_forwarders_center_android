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

        val resolved = info.loveyu.mfca.tools.NetProxyResolver.parseCustomProxyUrl("socks5://alice:p%40ss@127.0.0.1").getOrThrow()
        assertEquals("alice", resolved.username)
        assertEquals("p@ss", resolved.password)
        assertEquals(1080, resolved.port)

        // 畸形代理地址报错不得泄露明文密码
        val err = runCatching { HttpDownloader.parseProxy("socks5://alice:topSecret@bad host:1080") }.exceptionOrNull()
        assertNotNull(err)
        assertFalse(err!!.message.orEmpty().contains("topSecret"))
    }

    @Test
    fun `redactUrl redactHeaders and redactYamlSecrets cover udp2raw ssl queryRaw and flow-style yaml`() {
        assertEquals(
            "udp2raw://***@1.2.3.4:4096?rawMode=faketcp",
            SensitiveRedactor.redactUrl("udp2raw://mySecret@1.2.3.4:4096?rawMode=faketcp"),
        )
        assertEquals(
            "ssl://***@broker.example.com:8883",
            SensitiveRedactor.redactUrl("ssl://user:p@ss@broker.example.com:8883"),
        )
        assertEquals(
            "http://0.0.0.0:8080?bearerToken=***&queryTokenValue=***",
            SensitiveRedactor.redactUrl("http://0.0.0.0:8080?bearerToken=abc&queryTokenValue=def"),
        )

        val hdrs = SensitiveRedactor.redactHeaders(
            mapOf(
                "queryRaw" to "token=secret123&mode=1",
                "X-Query-Params" to """{"token":"secret456","k":"v"}""",
            ),
        )
        assertFalse(hdrs["queryRaw"].orEmpty().contains("secret123"))
        assertFalse(hdrs["X-Query-Params"].orEmpty().contains("secret456"))

        val flowYaml =
            """
            proxies:
              - { name: "hk", type: trojan, server: 1.2.3.4, password: "myTrojanPassword", uuid: "1111-2222" }
            """.trimIndent()
        val maskedYaml = SensitiveRedactor.redactYamlSecrets(flowYaml)
        assertFalse(maskedYaml.contains("myTrojanPassword"))
        assertFalse(maskedYaml.contains("1111-2222"))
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

package info.loveyu.mfca.util

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.util.http.HttpDownloader
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.assertArrayEquals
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
    fun `SensitiveRedactor handles multiline pem, block scalars, escaped flow quotes, and url email boundary`() {
        // URL 边界：无 path URL 后紧跟 JSON email 字段不应跨界吞字符
        val jsonLog = """{"url":"https://example.com","email":"alice@example.com"}"""
        assertEquals(jsonLog, SensitiveRedactor.redactUrl(jsonLog))
        assertEquals(
            "https://example.com?email=alice@example.com",
            SensitiveRedactor.redactUrl("https://example.com?email=alice@example.com"),
        )
        // fragment 中的 #token= 应被脱敏
        assertEquals(
            "https://example.com/ui#token=***",
            SensitiveRedactor.redactUrl("https://example.com/ui#token=myFragToken"),
        )
        // 紧凑型 CLI -k<secret> 应被脱敏
        val cliRedacted = SensitiveRedactor.redactText("udp2raw -c -kTopSecretKey -r 1.2.3.4:4096")
        assertFalse(cliRedacted.contains("TopSecretKey"))
        assertTrue(cliRedacted.contains("-k***"))

        // 多行 PEM 私钥、块标量、引号键名与 Flow-Style 转义引号
        val yaml =
            """
            tls:
              "private-key": |
                -----BEGIN RSA PRIVATE KEY-----
                MIIEowIBAAKCAQEASecretLineOne
                SecretLineTwoBody
                -----END RSA PRIVATE KEY-----
              ca: /etc/ca.pem
            wg:
              pre-shared-key: |-
                pskLine1
                pskLine2
              obfs-password: "myObfsPwd"
              auth-str: myAuthStr
              key: |
                -----BEGIN PRIVATE KEY-----
                RawPemBodySecret
                -----END PRIVATE KEY-----
            proxies:
              - { name: "hk", password: "abc\"def,ghi", "client-secret": "cs\"123" }
            """.trimIndent()
        val masked = SensitiveRedactor.redactYamlSecrets(yaml)
        assertFalse(masked.contains("SecretLineOne"))
        assertFalse(masked.contains("SecretLineTwoBody"))
        assertFalse(masked.contains("pskLine1"))
        assertFalse(masked.contains("pskLine2"))
        assertFalse(masked.contains("myObfsPwd"))
        assertFalse(masked.contains("myAuthStr"))
        assertFalse(masked.contains("RawPemBodySecret"))
        assertFalse(masked.contains("def,ghi"))
        assertFalse(masked.contains("123"))
        assertTrue(masked.contains("ca: /etc/ca.pem"))
    }

    @Test
    fun `CertResolver loadPrivateKeyFromPem parses PKCS#8 and wraps PKCS#1 RSA private key`() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pkcs8Bytes = kpg.generateKeyPair().private.encoded

        val pkcs8Pem =
            "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs8Bytes) +
                "\n-----END PRIVATE KEY-----\n"
        val loadedPkcs8 = CertResolver.loadPrivateKeyFromPem(pkcs8Pem, "RSA")
        assertNotNull(loadedPkcs8)
        assertArrayEquals(pkcs8Bytes, loadedPkcs8!!.encoded)

        // 从 PKCS#8 DER 中提取 RSA AlgorithmIdentifier 后的 OCTET STRING 内容作为真实 PKCS#1
        val marker = byteArrayOf(0x05, 0x00, 0x04)
        var markerIdx = -1
        for (i in 0..(pkcs8Bytes.size - marker.size)) {
            if (pkcs8Bytes[i] == marker[0] && pkcs8Bytes[i + 1] == marker[1] && pkcs8Bytes[i + 2] == marker[2]) {
                markerIdx = i + 2
                break
            }
        }
        assertTrue(markerIdx > 0)
        var pos = markerIdx + 1
        val firstLen = pkcs8Bytes[pos++].toInt() and 0xFF
        val octLen =
            if (firstLen < 0x80) {
                firstLen
            } else {
                val lenBytes = firstLen and 0x7F
                var v = 0
                repeat(lenBytes) { v = (v shl 8) or (pkcs8Bytes[pos++].toInt() and 0xFF) }
                v
            }
        val pkcs1Bytes = pkcs8Bytes.copyOfRange(pos, pos + octLen)
        val pkcs1Pem =
            "-----BEGIN RSA PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs1Bytes) +
                "\n-----END RSA PRIVATE KEY-----\n"
        val loadedPkcs1 = CertResolver.loadPrivateKeyFromPem(pkcs1Pem, "RSA")
        assertNotNull(loadedPkcs1)
        assertArrayEquals(pkcs8Bytes, loadedPkcs1!!.encoded)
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

    @Test
    fun `SensitiveRedactor masks dns schemes, sdns stamps, query keys, and yaml authentication blocks`() {
        assertEquals(
            "tls://***@dns.corp.local:853",
            SensitiveRedactor.redactUrl("tls://alice:secret@dns.corp.local:853"),
        )
        assertEquals(
            "quic://***@dns.corp.local:853?auth_token=***",
            SensitiveRedactor.redactUrl("quic://user:pass@dns.corp.local:853?auth_token=tok123"),
        )
        assertEquals(
            "h3://dns.corp.local/dns-query?api_key=***",
            SensitiveRedactor.redactUrl("h3://dns.corp.local/dns-query?api_key=key999"),
        )
        assertEquals(
            "[https://***@example.com/hook]",
            SensitiveRedactor.redactUrl("[https://u:p@example.com/hook]"),
        )
        assertEquals(
            "sdns://***",
            SensitiveRedactor.redactUrl("sdns://AgcAAAAAAAAABzguOC44Ljg"),
        )

        val yaml =
            """
            authentication:
              - "admin:superSecretPass"
              - "guest:guestPass"
            proxy-groups:
              - name: g1
            dns:
              nameserver-policy:
                "*.corp.local":
                  - https://dns.corp.local/dns-query?token=dnsSecretToken
            inlineAuth:
              authentication: ["u1:p1", "u2:p2"]
            zeroIndentAuth:
              authentication:
              - "zeroUser:zeroPass"
            wrappedFlowAuth:
              authentication: ["w1:p1",
                "w2:wrappedSecret"]
            """.trimIndent()
        val masked = SensitiveRedactor.redactYamlSecrets(yaml)
        assertFalse(masked.contains("superSecretPass"))
        assertFalse(masked.contains("guestPass"))
        assertFalse(masked.contains("dnsSecretToken"))
        assertFalse(masked.contains("u1:p1"))
        assertFalse(masked.contains("u2:p2"))
        assertFalse(masked.contains("zeroPass"))
        assertFalse(masked.contains("wrappedSecret"))
        assertTrue(masked.contains("name: g1"))
    }
}

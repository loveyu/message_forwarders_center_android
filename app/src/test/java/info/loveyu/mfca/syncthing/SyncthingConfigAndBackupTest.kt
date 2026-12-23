package info.loveyu.mfca.syncthing

import info.loveyu.mfca.config.ConfigLoadException
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.debug.DebugApiServer
import info.loveyu.mfca.debug.DebugApiSyncthingHandlers
import info.loveyu.mfca.debug.SyncthingUiTicketStore
import info.loveyu.mfca.output.internal.SyncthingOutput
import info.loveyu.mfca.util.http.BoundedNanoHttpdRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 Syncthing 配置解析、`config.xml` 接管修正及加解密 ZIP 格式兼容性。 */
class SyncthingConfigAndBackupTest {

    @Test
    fun `config loader parses plugin syncthingCore and syncthing block`() {
        val yaml =
            """
            version: "1.0"
            plugin:
              syncthingCore: "https://example.com/libsyncthing_plugin.so.gz"
            syncthing:
              enabled: true
              guiPort: 19384
              when: "network=wifi & charging=true"
              deny: "network=mobile"
              localDiscovery: false
              proxy: "socks5://127.0.0.1:7890"
              env:
                ALL_PROXY_NO_FALLBACK: 1
                GOGC: "30"
                STTRACE: "connections"
            outputs:
              internal:
                - name: st_proxy_on
                  type: syncthing
                  options:
                    action: proxyEnable
                    debounceMs: 2000
            """.trimIndent()

        val cfg = ConfigLoader.loadConfig(yaml)
        assertEquals("https://example.com/libsyncthing_plugin.so.gz", cfg.plugin.syncthingCore)
        assertTrue(cfg.syncthing.enabled)
        assertEquals(19384, cfg.syncthing.guiPort)
        assertEquals("network=wifi & charging=true", cfg.syncthing.whenCondition)
        assertEquals("network=mobile", cfg.syncthing.denyCondition)
        assertFalse(cfg.syncthing.localDiscovery)
        assertEquals("socks5://127.0.0.1:7890", cfg.syncthing.proxy)
        assertEquals(
            mapOf("ALL_PROXY_NO_FALLBACK" to "1", "GOGC" to "30", "STTRACE" to "connections"),
            cfg.syncthing.env,
        )
        val stOut = cfg.outputs.internal.single { it.name == "st_proxy_on" }
        assertEquals(InternalOutputType.syncthing, stOut.type)
        val spec = SyncthingOutput.parseOptions(stOut.options)
        assertEquals(SyncthingOutput.Action.PROXY_ENABLE, spec.action)
        assertEquals(2000L, spec.debounceMs)
    }

    @Test
    fun `adoptImportedConfig rewrites gui to local http clears password and forces ignorePerms`() {
        val tmpDir = Files.createTempDirectory("st-cfg-test").toFile()
        try {
            val cfgFile = File(tmpDir, "config.xml")
            cfgFile.writeText(
                """
                <configuration version="37">
                    <folder id="photos" label="Photos" path="/storage/emulated/0/DCIM" ignorePerms="false">
                        <device id="TEST-DEV-1"></device>
                    </folder>
                    <gui enabled="true" tls="true" debugging="false">
                        <address>127.0.0.1:8384</address>
                        <user>syncthing</user>
                        <password>bcrypt-hash-from-old-app</password>
                        <apikey>existing-api-key-999</apikey>
                    </gui>
                    <options>
                        <localAnnounceEnabled>false</localAnnounceEnabled>
                    </options>
                </configuration>
                """.trimIndent(),
                Charsets.UTF_8,
            )

            assertFalse(SyncthingConfigHelper.isLocalDiscoveryEnabled(cfgFile, fallback = true))

            val apiKey = SyncthingConfigHelper.adoptImportedConfig(cfgFile, guiPort = 18384)
            assertEquals("existing-api-key-999", apiKey)

            val rewritten = cfgFile.readText(Charsets.UTF_8)
            assertTrue(rewritten.contains("127.0.0.1:18384"))
            assertTrue(rewritten.contains("""tls="false""""))
            assertTrue(rewritten.contains("""ignorePerms="true""""))
            assertFalse(rewritten.contains("<user>"))
            assertFalse(rewritten.contains("<password>"))
            assertEquals("existing-api-key-999", SyncthingConfigHelper.readApiKeyFromConfig(cfgFile))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `zip4j supports plain and aes256 encrypted archives compatible with syncthing-android`() {
        val tmpDir = Files.createTempDirectory("st-zip-test").toFile()
        try {
            val srcFile = File(tmpDir, "config.xml").apply { writeText("<configuration/>") }

            val plainZip = File(tmpDir, "plain.zip")
            ZipFile(plainZip).use { zf ->
                zf.addFile(srcFile, ZipParameters().apply {
                    compressionMethod = CompressionMethod.DEFLATE
                    compressionLevel = CompressionLevel.NORMAL
                    isEncryptFiles = false
                })
            }
            ZipFile(plainZip).use { zf ->
                assertTrue(zf.isValidZipFile)
                assertFalse(zf.isEncrypted)
            }

            val encZip = File(tmpDir, "enc.zip")
            ZipFile(encZip, "secret123".toCharArray()).use { zf ->
                zf.addFile(srcFile, ZipParameters().apply {
                    compressionMethod = CompressionMethod.DEFLATE
                    compressionLevel = CompressionLevel.NORMAL
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.AES
                    aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                })
            }
            ZipFile(encZip).use { zf ->
                assertTrue(zf.isValidZipFile)
                assertTrue(zf.isEncrypted)
            }

            val extractDir = File(tmpDir, "out").apply { mkdirs() }
            ZipFile(encZip, "secret123".toCharArray()).use { it.extractAll(extractDir.absolutePath) }
            assertEquals("<configuration/>", File(extractDir, "config.xml").readText())
            assertNotEquals(0L, File(extractDir, "config.xml").length())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `debug ui ticket is single-use, bounded, and expires after ttl`() {
        val store = SyncthingUiTicketStore(ttlMs = 30_000L, maxActive = 2)
        val t1 = store.issue(nowMs = 1_000L)
        assertTrue(store.consume(t1, nowMs = 20_000L))
        // 用后即焚，不可重放
        assertFalse(store.consume(t1, nowMs = 20_001L))

        // 超时自动拒绝
        val t2 = store.issue(nowMs = 10_000L)
        assertFalse(store.consume(t2, nowMs = 40_001L))

        // 超过容量淘汰最旧票据
        val a = store.issue(nowMs = 50_000L)
        val b = store.issue(nowMs = 50_100L)
        val c = store.issue(nowMs = 50_200L)
        assertFalse(store.consume(a, nowMs = 51_000L))
        assertTrue(store.consume(b, nowMs = 51_000L))
        assertTrue(store.consume(c, nowMs = 51_000L))

        // Cookie 与常量时间校验
        assertEquals("abc", DebugApiServer.extractCookie("foo=1; fg_syncthing_token=abc; bar=2", "fg_syncthing_token"))
        assertTrue(DebugApiServer.tokenMatches("secret-token", "secret-token"))
        assertFalse(DebugApiServer.tokenMatches("wrong-token", "secret-token"))
    }

    @Test
    fun `condition stop debouncer delays shutdown during transient outage and resets on recovery`() {
        val debouncer = SyncthingConditionStopDebouncer(delayMs = 60_000L)

        // 首次检测到条件不满足：进入观察期但不立即停机
        val d1 = debouncer.onConditionUnmatched(nowMs = 10_000L)
        assertFalse(d1.shouldStop)
        assertTrue(d1.justEntered)

        // 观察期内仍不满足：继续等待
        val d2 = debouncer.onConditionUnmatched(nowMs = 50_000L)
        assertFalse(d2.shouldStop)
        assertFalse(d2.justEntered)
        assertEquals(40_000L, d2.elapsedMs)

        // 网络恢复后重置观察期
        assertTrue(debouncer.reset())
        assertFalse(debouncer.reset())

        // 再次条件不满足时重新计时，持续满 60s 才触发停机
        val d3 = debouncer.onConditionUnmatched(nowMs = 100_000L)
        assertFalse(d3.shouldStop)
        assertTrue(d3.justEntered)

        val d4 = debouncer.onConditionUnmatched(nowMs = 160_000L)
        assertTrue(d4.shouldStop)
        assertEquals(60_000L, d4.elapsedMs)

        // 若当次停机超时未调用 reset()，下一轮应继续立即触发停机而非重等 60s
        val d5 = debouncer.onConditionUnmatched(nowMs = 165_000L)
        assertTrue(d5.shouldStop)
        assertEquals(65_000L, d5.elapsedMs)

        // 外部确认停机成功后调用 reset() 归零
        assertTrue(debouncer.reset())
        assertFalse(debouncer.reset())
    }

    @Test
    fun `launch options detects runtime parameter changes requiring process restart`() {
        val base = SyncthingLaunchOptions(guiPort = 18384, localDiscovery = true, proxy = "")
        // 相同参数且运行端口一致：不重启
        assertFalse(base.requiresRestart(runningGuiPort = 18384, applied = base))
        assertFalse(base.requiresRestart(runningGuiPort = 18384, applied = null))

        // guiPort / localDiscovery / proxy 任一变化：需要重启
        assertTrue(base.copy(guiPort = 18385).requiresRestart(runningGuiPort = 18384, applied = base))
        assertTrue(base.copy(localDiscovery = false).requiresRestart(runningGuiPort = 18384, applied = base))
        assertTrue(base.copy(proxy = "socks5://127.0.0.1:7890").requiresRestart(runningGuiPort = 18384, applied = base))

        // 进程重启后内存 applied 丢失，通过快照端口与 launchHash 检测全参数变更
        val baseHash = base.launchHash()
        assertTrue(base.copy(guiPort = 19384).requiresRestart(runningGuiPort = 18384, applied = null))
        assertFalse(base.requiresRestart(runningGuiPort = 18384, applied = null, runningLaunchHash = baseHash))
        assertTrue(
            base.copy(proxy = "socks5://127.0.0.1:17890")
                .requiresRestart(runningGuiPort = 18384, applied = null, runningLaunchHash = baseHash),
        )
        assertTrue(
            base.copy(localDiscovery = false)
                .requiresRestart(runningGuiPort = 18384, applied = null, runningLaunchHash = baseHash),
        )
        assertTrue(
            base.copy(env = mapOf("GOGC" to "30"))
                .requiresRestart(runningGuiPort = 18384, applied = null, runningLaunchHash = baseHash),
        )
        assertEquals(
            base.copy(env = linkedMapOf("A" to "1", "B" to "2")).launchHash(),
            base.copy(env = linkedMapOf("B" to "2", "A" to "1")).launchHash(),
        )
        assertTrue(base.copy(env = mapOf("GOGC" to "30")).requiresRestart(runningGuiPort = 18384, applied = base))
        assertTrue(base.copy(proxy = "socks5://127.0.0.1:17890").isProxyOnlyChangeFrom(applied = base, runningGuiPort = 18384))
        assertFalse(base.copy(env = mapOf("GOGC" to "30")).isProxyOnlyChangeFrom(applied = base, runningGuiPort = 18384))
    }

    @Test
    fun `proxy resolution honors manual switch and dynamic m2m port`() {
        // 代理开关默认关闭：即使配置了代理也直连
        assertEquals("", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = false, configuredProxy = "m2m", m2mLocalProxyPort = 17890))
        assertEquals("", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = false, configuredProxy = "socks5://127.0.0.1:7890", m2mLocalProxyPort = 17890))

        // 开启后：m2m 跟随实时端口，m2m 未运行时回退直连
        assertEquals("socks5://127.0.0.1:17890", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = true, configuredProxy = "m2m", m2mLocalProxyPort = 17890))
        assertEquals("socks5://127.0.0.1:27890", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = true, configuredProxy = "M2M", m2mLocalProxyPort = 27890))
        assertEquals("", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = true, configuredProxy = "m2m", m2mLocalProxyPort = 0))

        // 开启后：固定代理地址直接生效；未配置则仍直连
        assertEquals("socks5://127.0.0.1:7890", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = true, configuredProxy = "socks5://127.0.0.1:7890", m2mLocalProxyPort = 0))
        assertEquals("", SyncthingEnvHelper.resolveEffectiveProxy(proxyEnabled = true, configuredProxy = "", m2mLocalProxyPort = 17890))
    }

    @Test
    fun `buildEnvMap merges custom env and enforces direct proxy when switch is off`() {
        val withSocks =
            SyncthingEnvHelper.buildEnvMap(
                sqliteTmpDir = "/tmp/st",
                gatewayIpv4 = "192.168.1.1",
                proxy = "socks5://127.0.0.1:17890",
                forceDirectProxy = false,
                customEnv = mapOf("GOGC" to "30", "ALL_PROXY_NO_FALLBACK" to "1"),
            )
        assertEquals("/tmp/st", withSocks["SQLITE_TMPDIR"])
        assertEquals("/tmp/st", withSocks["TMPDIR"])
        assertEquals("30", withSocks["GOGC"])
        assertEquals("48MiB", withSocks["GOMEMLIMIT"])
        assertEquals("1", withSocks["ALL_PROXY_NO_FALLBACK"])
        assertEquals("socks5://127.0.0.1:17890", withSocks["all_proxy"])
        assertEquals("", withSocks["http_proxy"])
        assertEquals("", withSocks["HTTP_PROXY"])
        assertEquals("", withSocks["HTTPS_PROXY"])
        assertEquals("127.0.0.1,localhost", withSocks["NO_PROXY"])

        // 开启代理时：customEnv 中残留的大写 HTTP_PROXY/HTTPS_PROXY 必须被清空，自定义 NO_PROXY 兜底保留本机回环，宿主保留键必须被拦截
        val withSocksAndOverrides =
            SyncthingEnvHelper.buildEnvMap(
                sqliteTmpDir = "/tmp/st",
                gatewayIpv4 = null,
                proxy = "socks5://127.0.0.1:17890",
                forceDirectProxy = false,
                customEnv =
                    mapOf(
                        "HTTP_PROXY" to "http://127.0.0.1:9999",
                        "HTTPS_PROXY" to "http://127.0.0.1:9999",
                        "NO_PROXY" to "10.0.0.0/8,localhost",
                        "STGUIADDRESS" to "0.0.0.0:8384",
                        "STGUIAPIKEY" to "evil-key",
                        "STHOMEDIR" to "/evil",
                    ),
            )
        assertEquals("", withSocksAndOverrides["HTTP_PROXY"])
        assertEquals("", withSocksAndOverrides["HTTPS_PROXY"])
        assertEquals("127.0.0.1,localhost,10.0.0.0/8", withSocksAndOverrides["NO_PROXY"])
        assertEquals("127.0.0.1,localhost,10.0.0.0/8", withSocksAndOverrides["no_proxy"])
        assertEquals("", withSocksAndOverrides["STGUIADDRESS"])
        assertEquals("", withSocksAndOverrides["STGUIAPIKEY"])
        assertNull(withSocksAndOverrides["STHOMEDIR"])

        // 开关关闭时即使自定义 env 里写了 all_proxy 也必须清空
        val forcedDirect =
            SyncthingEnvHelper.buildEnvMap(
                sqliteTmpDir = "/tmp/st",
                gatewayIpv4 = null,
                proxy = "",
                forceDirectProxy = true,
                customEnv = mapOf("all_proxy" to "socks5://127.0.0.1:17890", "STTRACE" to "model"),
            )
        assertEquals("", forcedDirect["all_proxy"])
        assertEquals("", forcedDirect["ALL_PROXY"])
        assertEquals("", forcedDirect["http_proxy"])
        assertEquals("model", forcedDirect["STTRACE"])

        // 代理为空（即使 forceDirectProxy=false）也必须清空 customEnv 夹带的代理变量，杜绝绕过与重启循环
        val emptyProxyCleared =
            SyncthingEnvHelper.buildEnvMap(
                sqliteTmpDir = "/tmp/st",
                gatewayIpv4 = null,
                proxy = "",
                forceDirectProxy = false,
                customEnv = mapOf("all_proxy" to "socks5://127.0.0.1:17890", "HTTP_PROXY" to "http://127.0.0.1:8080"),
            )
        assertEquals("", emptyProxyCleared["all_proxy"])
        assertEquals("", emptyProxyCleared["ALL_PROXY"])
        assertEquals("", emptyProxyCleared["http_proxy"])
        assertEquals("", emptyProxyCleared["HTTP_PROXY"])

        // 含认证凭据的代理 URL 展示与日志脱敏
        assertEquals(
            "socks5://***@1.2.3.4:1080",
            SyncthingEnvHelper.redactProxy("socks5://alice:s3cr3t@1.2.3.4:1080"),
        )
    }

    @Test
    fun `value change debouncer ignores transient flips and resets timer on new target`() {
        val debouncer = SyncthingValueChangeDebouncer<String>(delayMs = 15_000L)

        // m2m 短暂掉线：进入观察期
        val d1 = debouncer.evaluate("socks5://127.0.0.1:17890", "", nowMs = 1_000L)
        assertFalse(d1.shouldApply)
        assertTrue(d1.justChanged)

        // 5s 后 m2m 恢复原端口：立即取消防抖
        val d2 = debouncer.evaluate("socks5://127.0.0.1:17890", "socks5://127.0.0.1:17890", nowMs = 6_000L)
        assertFalse(d2.shouldApply)
        assertFalse(d2.justChanged)

        // 切到新端口：计时，未满 15s 不触发，满 15s 触发
        val d3 = debouncer.evaluate("socks5://127.0.0.1:17890", "socks5://127.0.0.1:27890", nowMs = 10_000L)
        assertFalse(d3.shouldApply)
        assertTrue(d3.justChanged)

        val d4 = debouncer.evaluate("socks5://127.0.0.1:17890", "socks5://127.0.0.1:27890", nowMs = 20_000L)
        assertFalse(d4.shouldApply)

        val d5 = debouncer.evaluate("socks5://127.0.0.1:17890", "socks5://127.0.0.1:27890", nowMs = 25_000L)
        assertTrue(d5.shouldApply)
    }

    @Test
    fun `syncthing output resolves action from options or message payload`() {
        val dynamicSpec = SyncthingOutput.parseOptions(emptyMap())
        assertEquals(
            SyncthingOutput.Action.PROXY_TOGGLE,
            SyncthingOutput.resolveAction(dynamicSpec, "proxy_toggle".toByteArray()),
        )
        assertEquals(
            SyncthingOutput.Action.PROXY_DISABLE,
            SyncthingOutput.resolveAction(dynamicSpec, "proxyOff".toByteArray()),
        )
        assertEquals(SyncthingOutput.Action.PROXY_ENABLE, SyncthingOutput.parseAction("enableProxy"))
        assertEquals(null, SyncthingOutput.parseAction("unknown"))
    }

    @Test
    fun `bounded nanohttpd runner scales beyond 4 concurrent connections`() {
        val runner = BoundedNanoHttpdRunner("test-nano", maxThreads = 8)
        val entered = CountDownLatch(8)
        val release = CountDownLatch(1)
        val server =
            object : fi.iki.elonen.NanoHTTPD("127.0.0.1", 0) {
                fun makeHandler(): ClientHandler =
                    object : ClientHandler(ByteArrayInputStream(ByteArray(0)), Socket()) {
                        override fun run() {
                            entered.countDown()
                            release.await(3, TimeUnit.SECONDS)
                        }
                    }
            }
        try {
            repeat(8) {
                runner.exec(server.makeHandler())
            }
            assertTrue("BoundedNanoHttpdRunner 应支持超过 4 个并发连接", entered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            runner.closeAll()
        }
    }

    @Test
    fun `syncthing ui ticket clear cookie derivation and non-enum status passthrough`() {
        val store = SyncthingUiTicketStore(ttlMs = 30_000L)
        val t1 = store.issue(nowMs = 1_000L)
        val t2 = store.issue(nowMs = 1_000L)
        store.clear()
        assertFalse(store.consume(t1, nowMs = 1_500L))
        assertFalse(store.consume(t2, nowMs = 1_500L))

        val cookieA = DebugApiSyncthingHandlers.deriveUiCookieToken("master-token-A")
        val cookieB = DebugApiSyncthingHandlers.deriveUiCookieToken("master-token-B")
        assertNotEquals("master-token-A", cookieA)
        assertNotEquals(cookieA, cookieB)

        val status502 = DebugApiSyncthingHandlers.toNanoStatus(502, "Bad Gateway")
        assertEquals(502, status502.requestStatus)
        assertTrue(status502.description.startsWith("502"))
    }

    @Test
    fun `extractEntriesBounded enforces real written byte ceiling`() {
        val tmpDir = Files.createTempDirectory("st-bounded-zip").toFile()
        try {
            val payload = File(tmpDir, "config.xml").apply { writeBytes(ByteArray(2048) { 'A'.code.toByte() }) }
            val zipFile = File(tmpDir, "test.zip")
            ZipFile(zipFile).use { it.addFile(payload) }

            val staging = File(tmpDir, "out").apply { mkdirs() }
            val prefix = staging.canonicalPath + File.separator
            var rejected = false
            try {
                ZipFile(zipFile).use { zf ->
                    SyncthingBackupManager.extractEntriesBounded(zf, staging, prefix, maxExtractBytes = 1024L)
                }
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("超过真实写入字节上限必须中止解压", rejected)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `config loader rejects duplicate plugin slot empty url and non-scalar syncthing env`() {
        val dupSlotYaml =
            """
            version: "1.0"
            plugin:
              input:
                - slot: 0
                  url: "https://example.com/a.so"
                - slot: 0
                  url: "https://example.com/b.so"
            """.trimIndent()
        assertTrue(runCatching { ConfigLoader.loadConfig(dupSlotYaml) }.exceptionOrNull() is ConfigLoadException)

        val emptyUrlYaml =
            """
            version: "1.0"
            plugin:
              output:
                - slot: 1
                  url: "   "
            """.trimIndent()
        assertTrue(runCatching { ConfigLoader.loadConfig(emptyUrlYaml) }.exceptionOrNull() is ConfigLoadException)

        val badEnvYaml =
            """
            version: "1.0"
            syncthing:
              enabled: true
              env:
                BAD_LIST:
                  - a
                  - b
            """.trimIndent()
        assertTrue(runCatching { ConfigLoader.loadConfig(badEnvYaml) }.exceptionOrNull() is ConfigLoadException)
    }
}

package info.loveyu.mfca.syncthing

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.debug.DebugApiServer
import info.loveyu.mfca.debug.SyncthingUiTicketStore
import java.io.File
import java.nio.file.Files
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
            """.trimIndent()

        val cfg = ConfigLoader.loadConfig(yaml)
        assertEquals("https://example.com/libsyncthing_plugin.so.gz", cfg.plugin.syncthingCore)
        assertTrue(cfg.syncthing.enabled)
        assertEquals(19384, cfg.syncthing.guiPort)
        assertEquals("network=wifi & charging=true", cfg.syncthing.whenCondition)
        assertEquals("network=mobile", cfg.syncthing.denyCondition)
        assertFalse(cfg.syncthing.localDiscovery)
        assertEquals("socks5://127.0.0.1:7890", cfg.syncthing.proxy)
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

        // 进程重启后内存 applied 丢失，但快照端口与新配置端口不一致：需要重启
        assertTrue(base.copy(guiPort = 19384).requiresRestart(runningGuiPort = 18384, applied = null))
    }
}

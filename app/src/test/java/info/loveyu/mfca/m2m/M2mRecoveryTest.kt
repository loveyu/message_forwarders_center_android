package info.loveyu.mfca.m2m

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import info.loveyu.mfca.m2m.util.MfcaM2mRetryHandler
import info.loveyu.mfca.plugin.PluginManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class M2mRecoveryTest {

    private class FakeFilesContext(
        private val rootFilesDir: File,
        private val rootCacheDir: File,
    ) : ContextWrapper(null) {
        override fun getFilesDir(): File = rootFilesDir

        override fun getCacheDir(): File = rootCacheDir
    }

    private fun fakeElfBytes(tag: String): ByteArray {
        // 标准 20 字节 ELF64 LE ET_DYN EM_AARCH64 (183 = 0x00B7) 头，匹配默认测试 ABI arm64-v8a
        val header =
            ByteArray(20).apply {
                this[0] = 0x7F
                this[1] = 'E'.code.toByte()
                this[2] = 'L'.code.toByte()
                this[3] = 'F'.code.toByte()
                this[4] = 2 // ELFCLASS64
                this[5] = 1 // ELFDATA2LSB
                this[6] = 1 // EV_CURRENT
                this[16] = 3 // ET_DYN
                this[17] = 0
                this[18] = 183.toByte() // EM_AARCH64
                this[19] = 0
            }
        return header + tag.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `config last-known-good snapshot supports one-shot rollback without loop`() {
        val dir = createTempDirectory("fg-m2m-config-recovery").toFile()
        try {
            val ctx = FakeFilesContext(File(dir, "files"), File(dir, "cache"))
            val cfg = M2mInputConfig(name = "home", configUrl = "https://example.com/home.yaml")
            val cacheDir = File(ctx.filesDir, "vpn/config_cache").apply { mkdirs() }
            val sourceFile = File(cacheDir, "home.yaml")
            val goodYaml = "port: 7890\nmode: rule\n"
            val brokenYaml = "port: 7890\nmode: broken\n"

            sourceFile.writeText(goodYaml)
            assertTrue(M2mConfigCacheManager.markLastGood(ctx, "home"))
            assertFalse(M2mConfigCacheManager.hasDifferentLastGood(ctx, "home"))

            // 模拟订阅刷新写入了能解析但启动失败的新配置
            sourceFile.writeText(brokenYaml)
            assertTrue(M2mConfigCacheManager.hasDifferentLastGood(ctx, "home"))
            assertTrue(M2mConfigCacheManager.inspect(ctx, cfg).canRollback)

            // 第一次回滚恢复旧版好配置
            val restored = M2mConfigCacheManager.rollbackToLastGood(ctx, "home").getOrThrow()
            assertTrue(restored)
            assertEquals(goodYaml, sourceFile.readText())
            assertFalse(M2mConfigCacheManager.hasDifferentLastGood(ctx, "home"))
            assertFalse(M2mConfigCacheManager.inspect(ctx, cfg).canRollback)

            // 二次回滚返回 false，避免死循环
            val second = M2mConfigCacheManager.rollbackToLastGood(ctx, "home").getOrThrow()
            assertFalse(second)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `plugin so install validates ELF, preserves backup, and rolls back once`() {
        val dir = createTempDirectory("fg-m2m-so-recovery").toFile()
        try {
            val ctx = FakeFilesContext(File(dir, "files"), File(dir, "cache"))
            val v1File = File(dir, "v1.so").apply { writeBytes(fakeElfBytes("v1-good")) }
            val v2File = File(dir, "v2.so").apply { writeBytes(fakeElfBytes("v2-bad")) }
            val htmlFile = File(dir, "bad.so").apply { writeText("<html>502 Bad Gateway</html>") }

            // 首次安装合法 ELF
            val installed = PluginManager.installFromFile(ctx, "m2m", v1File)
            assertArrayEquals(fakeElfBytes("v1-good"), installed.readBytes())
            assertFalse(PluginManager.hasBackup(ctx, "m2m"))

            // 非 ELF 拦截且保留原 v1 不变
            val invalidError = runCatching { PluginManager.installFromFile(ctx, "m2m", htmlFile) }.exceptionOrNull()
            assertTrue(invalidError is IllegalArgumentException)
            assertArrayEquals(fakeElfBytes("v1-good"), installed.readBytes())
            assertFalse(PluginManager.hasBackup(ctx, "m2m"))

            // 升级为 v2 时自动保留 v1 到 .so.bak
            PluginManager.installFromFile(ctx, "m2m", v2File)
            assertArrayEquals(fakeElfBytes("v2-bad"), installed.readBytes())
            assertTrue(PluginManager.hasBackup(ctx, "m2m"))

            // 回滚后恢复 v1 并消费 .so.bak（防止重复回滚循环）
            PluginManager.rollbackFromBackup(ctx, "m2m").getOrThrow()
            assertArrayEquals(fakeElfBytes("v1-good"), installed.readBytes())
            assertFalse(PluginManager.hasBackup(ctx, "m2m"))
            assertTrue(PluginManager.rollbackFromBackup(ctx, "m2m").isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `retry handler skips passive tick during exhausted backoff and excludes port conflicts from core rollback`() {
        assertFalse(
            MfcaM2mRetryHandler.isCoreRollbackCandidateError(
                "m2m local proxy listen failed: listen tcp 127.0.0.1:47890: bind: address already in use",
            ),
        )
        assertFalse(MfcaM2mRetryHandler.isCoreRollbackCandidateError("Failed to download config for home"))
        assertTrue(MfcaM2mRetryHandler.isCoreRollbackCandidateError("m2m exited (-1): fatal error"))

        val handler = MfcaM2mRetryHandler(MfcaM2mService(), exhaustedBackoffMs = 60_000L)
        handler.markExhausted("home-us01", "Wi-Fi · Home", nowMs = 1_000L)
        assertTrue(handler.shouldSkipPassiveSync("home-us01", "Wi-Fi · Home", nowMs = 30_000L))
        // 切网或切换候选或冷却到期后立即放行
        assertFalse(handler.shouldSkipPassiveSync("home-us01", "蜂窝网络", nowMs = 30_000L))
        assertFalse(handler.shouldSkipPassiveSync("backup-hk", "Wi-Fi · Home", nowMs = 30_000L))
        assertFalse(handler.shouldSkipPassiveSync("home-us01", "Wi-Fi · Home", nowMs = 61_000L))
    }

    @Test
    fun `port diagnostics identifies active listener vs ephemeral self-connect and suggests safe port`() {
        assertEquals(37000..50000, M2mPortDiagnostics.parseEphemeralPortRange("37000\t50000"))

        val busyByOther =
            M2mPortDiagnostics.diagnosePortConflict(
                port = 17890,
                ephemeralRange = 37000..50000,
                connectProbe = { it == 17890 },
                bindProbe = { it != 17890 },
                selfConnectTimeWaitDetected = false,
            )
        assertTrue(busyByOther.reason.contains("其他进程监听占用"))
        assertEquals(27890, busyByOther.suggestedPort)

        val selfConnect =
            M2mPortDiagnostics.diagnosePortConflict(
                port = 47890,
                ephemeralRange = 37000..50000,
                connectProbe = { false },
                bindProbe = { it != 47890 },
                selfConnectTimeWaitDetected = true,
            )
        assertTrue(selfConnect.reason.contains("自连占口"))
        assertTrue(selfConnect.reason.contains("37000–50000"))
        assertEquals(17890, selfConnect.suggestedPort)

        val ephemeralHighRisk =
            M2mPortDiagnostics.diagnosePortConflict(
                port = 47890,
                ephemeralRange = 37000..50000,
                connectProbe = { false },
                bindProbe = { it != 17890 && it != 27890 },
                selfConnectTimeWaitDetected = false,
            )
        assertTrue(ephemeralHighRisk.reason.contains("临时端口区间"))
        assertEquals(17891, ephemeralHighRisk.suggestedPort)

        // 多端口解析与内部随机安全口分配
        assertEquals(listOf(17890, 27890), M2mPortDiagnostics.parsePortListInput("17890, 27890，17890"))
        assertEquals(emptyList<Int>(), M2mPortDiagnostics.parsePortListInput("  "))
        assertEquals(null, M2mPortDiagnostics.parsePortListInput("17890, 80"))
        assertEquals(null, M2mPortDiagnostics.parsePortListInput("abc"))

        val internalPort =
            M2mPortDiagnostics.allocateInternalVpnPort(
                excludePorts = setOf(17890, 27890),
                ephemeralRange = 37000..50000,
                bindProbe = { true },
            )
        assertTrue(internalPort in 20000..31999)
        assertFalse(internalPort in setOf(17890, 27890))
    }

    @Test
    fun `config cache extracts top-level rule mode and falls back for legacy meta without rule mode`() {
        assertEquals(M2mRuleMode.global, M2mConfigCacheManager.extractRuleModeFromYamlText("port: 7890\nmode: \"Global\" # note\n"))
        assertEquals(M2mRuleMode.direct, M2mConfigCacheManager.extractRuleModeFromYamlText("\uFEFFmode: 'DIRECT'\ndns:\n  mode: fake-ip\n"))
        assertEquals(M2mRuleMode.rule, M2mConfigCacheManager.extractRuleModeFromYamlText("dns:\n  mode: global\n# mode: direct\n"))

        val dir = createTempDirectory("fg-m2m-rule-mode").toFile()
        try {
            val ctx = FakeFilesContext(File(dir, "files"), File(dir, "cache"))
            val cfg = M2mInputConfig(name = "legacy", configUrl = "https://example.com/legacy.yaml")
            val cacheDir = File(ctx.filesDir, "vpn/config_cache").apply { mkdirs() }
            File(cacheDir, "legacy.yaml").writeText("port: 7890\nmode: global\n")
            // 模拟旧版本未记录 configuredRuleMode 的 meta.json
            File(cacheDir, "legacy.meta.json").writeText("""{"lastUpdatedMs":1000,"contentHash":"hash-v1"}""")

            val state = M2mConfigCacheManager.inspect(ctx, cfg)
            assertTrue(state.isCached)
            assertEquals(M2mRuleMode.global, state.configuredRuleMode)
        } finally {
            dir.deleteRecursively()
        }
    }
}

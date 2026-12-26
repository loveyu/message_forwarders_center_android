package info.loveyu.mfca.m2m

import android.content.ContextWrapper
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.debug.DebugApiM2mControlHandlers
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.config.M2mProfileManager
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.geo.GeoFileType
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class M2mProfileAndCacheFixTest {

    private class FakeFilesContext(
        private val rootFilesDir: File,
        private val rootCacheDir: File,
    ) : ContextWrapper(null) {
        override fun getFilesDir(): File = rootFilesDir

        override fun getCacheDir(): File = rootCacheDir
    }

    @Test
    fun shouldSkipRedundantMarkRunning_onlyWhenSameCandidateAlreadyRunning() {
        val runningHome =
            M2mUiState(
                runtimeStatus = M2mRuntimeStatus.running,
                runningCandidateName = "home",
                needsRestart = true,
                restartReason = "配置已更新",
            )
        assertTrue(MfcaM2mService.shouldSkipRedundantMarkRunning(runningHome, "home"))
        assertFalse(MfcaM2mService.shouldSkipRedundantMarkRunning(runningHome, "office"))

        val idleHome = runningHome.copy(runtimeStatus = M2mRuntimeStatus.idle)
        assertFalse(MfcaM2mService.shouldSkipRedundantMarkRunning(idleHome, "home"))
    }

    @Test
    fun copyGeoFiles_preservesCacheDbAndCleansOnlyRemovedKnownGeoFiles() {
        val dir = createTempDirectory("fg-m2m-geo-sync").toFile()
        try {
            val ctx = FakeFilesContext(File(dir, "files"), File(dir, "cache"))
            val geoDir = File(ctx.filesDir, "vpn/geo").apply { mkdirs() }
            val workDir = File(ctx.filesDir, "vpn/runtime/home").apply { mkdirs() }

            // geoDir 仅有 geoip.dat
            File(geoDir, GeoFileType.GEOIP.fileName).writeText("geoip-v2")
            // workDir 中有持久化 cache.db 与已从 geoDir 删除的旧 ASN.mmdb
            val cacheDb = File(workDir, "cache.db").apply { writeText("sqlite-state") }
            val staleAsn = File(workDir, GeoFileType.ASN.fileName).apply { writeText("old-asn") }
            val staleAsnHash = File(workDir, "${GeoFileType.ASN.fileName}.hash").apply { writeText("deadbeef") }

            M2mProcessManager.copyGeoFiles(ctx, workDir)

            assertTrue("cache.db must be preserved", cacheDb.exists())
            assertEquals("sqlite-state", cacheDb.readText())
            assertTrue("geoip.dat should be synced", File(workDir, GeoFileType.GEOIP.fileName).exists())
            assertEquals("geoip-v2", File(workDir, GeoFileType.GEOIP.fileName).readText())
            assertFalse("removed known geo file should be cleaned", staleAsn.exists())
            assertFalse("removed known geo hash should be cleaned", staleAsnHash.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rollbackAndDeleteCache_cleanProviderCachesAndRuntimeProfile() {
        val dir = createTempDirectory("fg-m2m-provider-cache").toFile()
        try {
            val ctx = FakeFilesContext(File(dir, "files"), File(dir, "cache"))
            val cacheDir = File(ctx.filesDir, "vpn/config_cache").apply { mkdirs() }
            val runtimeDir = File(ctx.filesDir, "vpn/runtime/home").apply { mkdirs() }
            val profileFile = File(ctx.filesDir, "vpn/profiles/home.runtime.yaml").apply {
                parentFile?.mkdirs()
                writeText("mixed-port: 17890\n")
            }
            val cacheDb = File(runtimeDir, "cache.db").apply { writeText("keep-me") }
            val rulesFile = File(runtimeDir, "rules/r1.yaml").apply { parentFile?.mkdirs(); writeText("r1") }
            val rulesetFile = File(runtimeDir, "ruleset/rs1.mrs").apply { parentFile?.mkdirs(); writeText("rs1") }
            val proxiesFile = File(runtimeDir, "proxies/p1.yaml").apply { parentFile?.mkdirs(); writeText("p1") }

            val sourceFile = File(cacheDir, "home.yaml").apply { writeText("port: 7890\nmode: rule\n") }
            assertTrue(M2mConfigCacheManager.markLastGood(ctx, "home"))
            sourceFile.writeText("port: 7890\nmode: global\n")

            // 回滚后应清理 provider 缓存目录，保留 cache.db
            assertTrue(M2mConfigCacheManager.rollbackToLastGood(ctx, "home").getOrThrow())
            assertFalse(rulesFile.exists())
            assertFalse(rulesetFile.exists())
            assertFalse(proxiesFile.exists())
            assertTrue(cacheDb.exists())
            assertTrue(profileFile.exists())

            // 重建 provider 缓存后执行 deleteCache，应连同 runtime.yaml 一并清理
            File(runtimeDir, "rules/r2.yaml").apply { parentFile?.mkdirs(); writeText("r2") }
            M2mConfigCacheManager.deleteCache(ctx, "home").getOrThrow()
            assertFalse(sourceFile.exists())
            assertFalse(profileFile.exists())
            assertFalse(File(runtimeDir, "rules").exists())
            assertTrue(cacheDb.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bridgeConfigContent_includesIpv6OnlyWhenEnabled() {
        val base =
            PreparedM2mArtifacts(
                candidate = M2mInputConfig(name = "home", configUrl = "https://example.com/a.yaml"),
                coreFilePath = "/tmp/libm2m.so",
                profileFilePath = "/tmp/home.runtime.yaml",
                localProxyPort = 24567,
                apiPort = 19090,
                apiSecret = "sec",
                ipv6 = false,
            )
        val ipv4Only = M2mBridgeProcessManager.buildConfigContent(base)
        assertFalse(ipv4Only.contains("ipv6:"))

        val dualStack = M2mBridgeProcessManager.buildConfigContent(base.copy(ipv6 = true))
        assertTrue(dualStack.contains("ipv6: '${MfcaM2mService.TUN_GATEWAY_IPV6}'"))
    }

    @Test
    fun debugControlRestart_preservesAutoModeWhenCandidateMatchesActive() {
        assertFalse(
            DebugApiM2mControlHandlers.shouldSelectManualCandidateForAction(
                restart = true,
                requestedCandidate = "home",
                activeCandidateName = "home",
            ),
        )
        assertTrue(
            DebugApiM2mControlHandlers.shouldSelectManualCandidateForAction(
                restart = true,
                requestedCandidate = "office",
                activeCandidateName = "home",
            ),
        )
        assertTrue(
            DebugApiM2mControlHandlers.shouldSelectManualCandidateForAction(
                restart = false,
                requestedCandidate = "home",
                activeCandidateName = "home",
            ),
        )
        assertFalse(
            DebugApiM2mControlHandlers.shouldSelectManualCandidateForAction(
                restart = true,
                requestedCandidate = null,
                activeCandidateName = "home",
            ),
        )
    }

    @Test
    fun dnsPortAllocation_andLogTruncation_andServiceGenerationGuard() {
        val defaultPort =
            M2mPortDiagnostics.allocateDnsListenPort(
                preferredPort = MfcaM2mService.M2M_DNS_PORT,
                ephemeralRange = 32768..60999,
                bindProbe = { true },
            )
        assertEquals(MfcaM2mService.M2M_DNS_PORT, defaultPort)

        val fallbackPort =
            M2mPortDiagnostics.allocateDnsListenPort(
                preferredPort = MfcaM2mService.M2M_DNS_PORT,
                excludePorts = setOf(17890),
                ephemeralRange = 32768..60999,
                bindProbe = { it != MfcaM2mService.M2M_DNS_PORT },
            )
        assertTrue(fallbackPort in 20000..31999)

        val customDnsProfile =
            M2mProfileManager.buildRuntimeProfileContent(
                source = "port: 7890\n",
                localProxyPort = 24567,
                apiPort = 19090,
                apiSecret = "sec",
                dnsListenPort = fallbackPort,
            )
        assertTrue(customDnsProfile.contains("127.0.0.1:$fallbackPort"))

        val dir = createTempDirectory("fg-m2m-log-truncate").toFile()
        try {
            val logFile = File(dir, "m2m.stdout.log").apply { writeBytes(ByteArray(128) { 'a'.code.toByte() }) }
            assertFalse(M2mProcessManager.truncateLogIfOversized(logFile, maxBytes = 256L))
            assertEquals(128L, logFile.length())
            assertTrue(M2mProcessManager.truncateLogIfOversized(logFile, maxBytes = 64L))
            assertEquals(0L, logFile.length())
        } finally {
            dir.deleteRecursively()
        }

        val older = MfcaM2mService()
        val newer = MfcaM2mService()
        assertFalse(older.isLatestServiceInstance())
        assertTrue(newer.isLatestServiceInstance())
    }
}

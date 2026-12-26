package info.loveyu.mfca.receiver

import android.content.pm.ServiceInfo
import info.loveyu.mfca.config.AppStatusConfig
import info.loveyu.mfca.service.ForwardServiceNotificationDelegate
import info.loveyu.mfca.util.AppStatusManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoStartReliabilityTest {

    @get:Rule val tempFolder = TemporaryFolder()

    // ── AppStatusManager 内部优先存储与旧外部文件迁移 ──

    @Test
    fun `loadStatusFromFiles migrates legacy external file to internal and removes external`() {
        val internalFile = File(tempFolder.newFolder("internal"), "app_status.yaml")
        val legacyExternalFile = File(tempFolder.newFolder("external"), "app_status.yaml")
        AppStatusManager.saveStatusToFile(
            legacyExternalFile,
            AppStatusConfig(
                configUrl = "https://example.com/cfg.yaml",
                isRunning = true,
                autoStart = true,
                appAutoStartOnBoot = true,
            ),
        )

        val loaded =
            AppStatusManager.loadStatusFromFiles(
                internalFile = internalFile,
                legacyExternalFile = legacyExternalFile,
                fallbackAutoStart = false,
            )

        assertTrue(loaded.autoStart)
        assertTrue(loaded.isRunning)
        assertEquals("https://example.com/cfg.yaml", loaded.configUrl)
        assertTrue("内部状态文件应已迁移生成", internalFile.exists())
        assertFalse("迁移完成后旧外部状态文件应被清理", legacyExternalFile.exists())
    }

    @Test
    fun `loadStatusFromFiles prefers internal file and falls back to preference when missing`() {
        val internalFile = File(tempFolder.newFolder("internal2"), "app_status.yaml")
        val legacyExternalFile = File(tempFolder.newFolder("external2"), "app_status.yaml")

        // 两个文件均不存在（例如外部未挂载且首次冷启）时应回退到 Preferences 的 autoStart
        val fallbackLoaded =
            AppStatusManager.loadStatusFromFiles(
                internalFile = internalFile,
                legacyExternalFile = legacyExternalFile,
                fallbackAutoStart = true,
            )
        assertTrue(fallbackLoaded.autoStart)
        assertTrue(fallbackLoaded.appAutoStartOnBoot)

        // 内部文件存在时优先读取内部文件，不被旧外部文件覆盖
        AppStatusManager.saveStatusToFile(
            internalFile,
            AppStatusConfig(isRunning = false, autoStart = true, appAutoStartOnBoot = true),
        )
        AppStatusManager.saveStatusToFile(
            legacyExternalFile,
            AppStatusConfig(isRunning = true, autoStart = false, appAutoStartOnBoot = false),
        )
        val internalLoaded =
            AppStatusManager.loadStatusFromFiles(
                internalFile = internalFile,
                legacyExternalFile = legacyExternalFile,
                fallbackAutoStart = false,
            )
        assertTrue(internalLoaded.autoStart)
        assertFalse(internalLoaded.isRunning)
    }

    // ── ForwardServiceNotificationDelegate Android 14/15 FGS 降级 ──

    @Test
    fun `resolveForegroundServiceType requires both fine and background location`() {
        val remoteOnly = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        val withLocation =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

        assertEquals(
            remoteOnly,
            ForwardServiceNotificationDelegate.resolveForegroundServiceType(
                hasFineLocation = false,
                hasBackgroundLocation = false,
            ),
        )
        assertEquals(
            remoteOnly,
            ForwardServiceNotificationDelegate.resolveForegroundServiceType(
                hasFineLocation = true,
                hasBackgroundLocation = false,
            ),
        )
        assertEquals(
            withLocation,
            ForwardServiceNotificationDelegate.resolveForegroundServiceType(
                hasFineLocation = true,
                hasBackgroundLocation = true,
            ),
        )
    }

    @Test
    fun `startForegroundWithFallbackInternal falls back on both IllegalStateException and SecurityException`() {
        val remoteOnly = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        val withLocation =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

        // 模拟 Android 15 BOOT_COMPLETED 启动 location FGS 抛 ForegroundServiceStartNotAllowedException (IllegalStateException 子类)
        val callsOnIllegalState = mutableListOf<Int>()
        ForwardServiceNotificationDelegate.startForegroundWithFallbackInternal(
            preferredType = withLocation,
            fallbackType = remoteOnly,
            onFallback = {},
        ) { type ->
            callsOnIllegalState += type
            if (type == withLocation) {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException simulated")
            }
        }
        assertEquals(listOf(withLocation, remoteOnly), callsOnIllegalState)

        // 模拟权限受限抛 SecurityException
        val callsOnSecurity = mutableListOf<Int>()
        ForwardServiceNotificationDelegate.startForegroundWithFallbackInternal(
            preferredType = withLocation,
            fallbackType = remoteOnly,
            onFallback = {},
        ) { type ->
            callsOnSecurity += type
            if (type == withLocation) {
                throw SecurityException("Location permission revoked")
            }
        }
        assertEquals(listOf(withLocation, remoteOnly), callsOnSecurity)
    }

    // ── BootCompletedReceiver 与 ServiceWatchdogJob 启动判定 ──

    @Test
    fun `shouldStartOnBootBroadcast skips when disabled or already starting`() {
        assertFalse(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = false,
                serviceAlive = false,
                serviceRunning = false,
                serviceStarting = false,
            )
        )
        assertFalse(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = true,
                serviceAlive = true,
                serviceRunning = true,
                serviceStarting = false,
            )
        )
        assertFalse(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = true,
                serviceAlive = true,
                serviceRunning = false,
                serviceStarting = true,
            )
        )
        assertTrue(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = true,
                serviceAlive = false,
                serviceRunning = false,
                serviceStarting = false,
            )
        )
        // QUICKBOOT_POWERON / USER_UNLOCKED 需校验同一次开机周期内未主动停服
        assertFalse(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = true,
                serviceAlive = false,
                serviceRunning = false,
                serviceStarting = false,
                enforceUserStopCheck = true,
                currentBootCount = 42,
                userStoppedBootCount = 42,
            )
        )
        assertTrue(
            BootCompletedReceiver.shouldStartOnBootBroadcast(
                autoStart = true,
                serviceAlive = false,
                serviceRunning = false,
                serviceStarting = false,
                enforceUserStopCheck = true,
                currentBootCount = 43,
                userStoppedBootCount = 42,
            )
        )
    }

    @Test
    fun `shouldStartServiceOnWatchdog distinguishes manual stop from reboot autoStart`() {
        // 服务存活时不重复拉起
        assertFalse(
            ServiceWatchdogJob.shouldStartServiceOnWatchdog(
                isServiceAlive = true,
                isBootRetryJob = false,
                isRunning = true,
                autoStart = true,
                currentBootCount = 156,
                userStoppedBootCount = -1,
            )
        )
        // 上次处于运行态（被系统强杀）应恢复
        assertTrue(
            ServiceWatchdogJob.shouldStartServiceOnWatchdog(
                isServiceAlive = false,
                isBootRetryJob = false,
                isRunning = true,
                autoStart = false,
                currentBootCount = 156,
                userStoppedBootCount = 156,
            )
        )
        // 同一次开机周期内用户主动停服，即使开启 autoStart 也不应误拉起
        assertFalse(
            ServiceWatchdogJob.shouldStartServiceOnWatchdog(
                isServiceAlive = false,
                isBootRetryJob = false,
                isRunning = false,
                autoStart = true,
                currentBootCount = 156,
                userStoppedBootCount = 156,
            )
        )
        // 手机重启后 bootCount 递增，即使关机前曾手动停服，仍应按 autoStart 拉起
        assertTrue(
            ServiceWatchdogJob.shouldStartServiceOnWatchdog(
                isServiceAlive = false,
                isBootRetryJob = false,
                isRunning = false,
                autoStart = true,
                currentBootCount = 157,
                userStoppedBootCount = 156,
            )
        )
        // 开机广播被拒后的一次性重试任务，只要 autoStart=true 即应拉起
        assertTrue(
            ServiceWatchdogJob.shouldStartServiceOnWatchdog(
                isServiceAlive = false,
                isBootRetryJob = true,
                isRunning = false,
                autoStart = true,
                currentBootCount = 157,
                userStoppedBootCount = 157,
            )
        )
    }
}

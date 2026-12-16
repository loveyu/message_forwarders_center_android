package info.loveyu.mfca.debug

import android.Manifest
import android.os.Build
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.InputsConfig
import info.loveyu.mfca.config.models.QuickSettingsConfig
import info.loveyu.mfca.config.models.SystemCallConfig
import info.loveyu.mfca.config.models.SystemCellTowerConfig
import info.loveyu.mfca.config.models.SystemInputConfig
import info.loveyu.mfca.config.models.SystemNetworkConfig
import info.loveyu.mfca.config.models.SystemSmsConfig
import info.loveyu.mfca.ui.main.ConfigPermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DebugApiPluginAndLogHandlersTest {

    @Test
    fun `readFileChunk supports tail backward forward and preserves UTF-8 boundaries`() {
        val dir = createTempDirectory("fg-log-chunk-test").toFile()
        try {
            val file = File(dir, "sample.log")
            val text = (1..400).joinToString("\n") { i -> "第${i}行中文日志内容-ABCDEFG" }
            file.writeText(text, Charsets.UTF_8)
            val totalBytes = file.length()
            assertTrue(totalBytes > 4096)

            val tail = DebugApiLogFileHandlers.readFileChunk(file, "tail", null, 2048)
            assertEquals(totalBytes, tail.endOffset)
            assertTrue(tail.hasMoreBefore)
            assertFalse(tail.hasMoreAfter)
            assertFalse(tail.content.contains('\uFFFD'))
            assertTrue(tail.content.endsWith("第400行中文日志内容-ABCDEFG"))

            val earlier = DebugApiLogFileHandlers.readFileChunk(file, "backward", tail.startOffset, 2048)
            assertTrue(earlier.endOffset <= tail.startOffset)
            assertFalse(earlier.content.contains('\uFFFD'))

            val head = DebugApiLogFileHandlers.readFileChunk(file, "forward", 0L, 1500)
            assertEquals(0L, head.startOffset)
            assertFalse(head.hasMoreBefore)
            assertTrue(head.hasMoreAfter)
            assertTrue(head.content.startsWith("第1行中文日志内容-ABCDEFG"))
            assertFalse(head.content.contains('\uFFFD'))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolveSafeFileUnderRoot blocks path traversal and allows nested files`() {
        val root = createTempDirectory("fg-log-root-test").toFile()
        val outside = File(root.parentFile, "fg-outside-${System.nanoTime()}.log")
        try {
            val nested = File(root, "exit/exit_1.log").apply {
                parentFile?.mkdirs()
                writeText("ok")
            }
            outside.writeText("secret")

            assertEquals(
                nested.canonicalFile,
                DebugApiLogFileHandlers.resolveSafeFileUnderRoot(root, "exit/exit_1.log"),
            )
            assertNull(DebugApiLogFileHandlers.resolveSafeFileUnderRoot(root, "../${outside.name}"))
            assertNull(DebugApiLogFileHandlers.resolveSafeFileUnderRoot(root, "exit/../../${outside.name}"))
            assertNull(DebugApiLogFileHandlers.resolveSafeFileUnderRoot(root, "exit\\exit_1.log"))
            assertNull(DebugApiLogFileHandlers.resolveSafeFileUnderRoot(root, "missing.log"))
        } finally {
            root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun `requiredRuntimePermissions derives permissions from active system and quickSettings config`() {
        val fullCfg =
            AppConfig(
                quickSettings = QuickSettingsConfig(sendImage = true),
                inputs =
                    InputsConfig(
                        system =
                            listOf(
                                SystemInputConfig(
                                    name = "sys",
                                    sms = SystemSmsConfig(received = true, sent = true),
                                    call = SystemCallConfig(incoming = true, outgoing = false),
                                    network = SystemNetworkConfig(wifi = true, bluetooth = true),
                                    cellTower = SystemCellTowerConfig(enabled = true),
                                ),
                            ),
                    ),
            )
        val perms = ConfigPermissionHelper.requiredRuntimePermissions(fullCfg, sdkInt = Build.VERSION_CODES.TIRAMISU)
        assertTrue(Manifest.permission.RECEIVE_SMS in perms)
        assertTrue(Manifest.permission.READ_SMS in perms)
        assertTrue(Manifest.permission.READ_PHONE_STATE in perms)
        assertTrue(Manifest.permission.READ_CALL_LOG in perms)
        assertTrue(Manifest.permission.BLUETOOTH_CONNECT in perms)
        assertTrue(Manifest.permission.READ_MEDIA_IMAGES in perms)
        assertNotNull(ConfigPermissionHelper.permissionDisplayName(Manifest.permission.RECEIVE_SMS))

        val minimalCfg = AppConfig(quickSettings = QuickSettingsConfig(sendImage = false))
        val minimalPerms = ConfigPermissionHelper.requiredRuntimePermissions(minimalCfg, sdkInt = Build.VERSION_CODES.TIRAMISU)
        assertFalse(Manifest.permission.RECEIVE_SMS in minimalPerms)
        assertFalse(Manifest.permission.READ_PHONE_STATE in minimalPerms)
        assertFalse(Manifest.permission.READ_MEDIA_IMAGES in minimalPerms)
    }
}

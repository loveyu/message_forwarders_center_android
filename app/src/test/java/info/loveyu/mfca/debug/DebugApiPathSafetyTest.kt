package info.loveyu.mfca.debug

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DebugApiPathSafetyTest {
    @Test
    fun `resolveSafePath allows valid paths and blocks traversal`() {
        val root = Files.createTempDirectory("fg_file_root").toFile()
        try {
            assertEquals(root.canonicalFile, DebugApiFileHandlers.resolveSafePath(root, "", allowRoot = true))
            assertNull(DebugApiFileHandlers.resolveSafePath(root, "", allowRoot = false))

            val valid = DebugApiFileHandlers.resolveSafePath(root, "plugins/libm2m_plugin.so")
            assertNotNull(valid)
            assertEquals(File(root.canonicalFile, "plugins/libm2m_plugin.so"), valid)

            assertNull(DebugApiFileHandlers.resolveSafePath(root, "../outside.txt"))
            assertNull(DebugApiFileHandlers.resolveSafePath(root, "plugins/../../outside.txt"))
            assertNull(DebugApiFileHandlers.resolveSafePath(root, "plugins\\bad.so"))
            assertNull(DebugApiFileHandlers.resolveSafePath(root, "plugins/a\u0000b"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `resolveSafeRestoreTarget allows whitelist dirs only and blocks zip slip`() {
        val dataRoot = Files.createTempDirectory("fg_data_root").toFile()
        try {
            assertNotNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    dataRoot,
                    "shared_prefs/mfca_prefs.xml",
                ),
            )
            assertNotNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    dataRoot,
                    "databases/notify_history.db",
                ),
            )
            assertNotNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    dataRoot,
                    "files/plugins/m2m/arm64-v8a/libm2m_plugin.so",
                ),
            )

            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "../evil"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "/shared_prefs/a.xml"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "cache/temp.bin"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "files/"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "files"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "files/../databases/a.db"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(dataRoot, "files\\a.json"))
        } finally {
            dataRoot.deleteRecursively()
        }
    }
}

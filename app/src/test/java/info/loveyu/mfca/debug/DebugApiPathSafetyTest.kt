package info.loveyu.mfca.debug

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            assertNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    dataRoot,
                    "files/plugins/syncthing/home/config.xml",
                ),
            )
            assertNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    dataRoot,
                    "files/plugins/syncthing/home.bak/key.pem",
                ),
            )
        } finally {
            dataRoot.deleteRecursively()
        }
    }

    @Test
    fun `isRestrictedFile blocks syncthing credential files under data root`() {
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/.api_key"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home/key.pem"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home/cert.pem"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home/config.xml"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home/https-key.pem"))
        assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/home.bak/key.pem"))
        assertFalse(DebugApiFileHandlers.isRestrictedFile("data", "plugins/syncthing/syncthing.log"))
        assertFalse(DebugApiFileHandlers.isRestrictedFile("sdcard", "plugins/syncthing/.api_key"))
    }

    @Test
    fun `parseSharedPrefsXml reads primitive and string set entries`() {
        val tmp = Files.createTempFile("mfca_prefs_", ".xml").toFile()
        try {
            tmp.writeText(
                """
                <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                <map>
                    <string name="config_file_path">https://example.com/a.yaml</string>
                    <int name="max_log_lines" value="2000" />
                    <long name="debug_api_expires_at_ms" value="1234567890123" />
                    <boolean name="auto_start" value="true" />
                    <set name="tags">
                        <string>a</string>
                        <string>b</string>
                    </set>
                </map>
                """.trimIndent(),
            )
            val parsed = DebugApiBackupHandlers.parseSharedPrefsXml(tmp)
            assertEquals("https://example.com/a.yaml", parsed["config_file_path"])
            assertEquals(2000, parsed["max_log_lines"])
            assertEquals(1234567890123L, parsed["debug_api_expires_at_ms"])
            assertEquals(true, parsed["auto_start"])
            assertEquals(setOf("a", "b"), parsed["tags"])
        } finally {
            tmp.delete()
        }
    }
}

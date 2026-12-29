package info.loveyu.mfca.syncthing

import info.loveyu.mfca.debug.DebugApiSyncthingHandlers
import info.loveyu.mfca.ui.syncthing.isPathWithinBaseDir
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncthingManagementTest {
    private val sampleId = "5EJD2WO-WSCFKLQ-KYGYVVG-5GGT4GJ-K6IWQXN-W6WLVRZ-AI6D7BG-TKKRIQP"
    private val remoteId = "YVSTYBF-6NBCUMC-GDXXJEW-L6JD7WJ-SHU7BRN-GCDET67-A3ODQG7-KSWKQQM"

    @Test
    fun normalizeAndValidateDeviceId() {
        val compact = sampleId.replace("-", "").lowercase()
        assertEquals(sampleId, SyncthingFormatHelper.normalizeDeviceId("  $compact  "))
        assertEquals(sampleId, SyncthingFormatHelper.normalizeDeviceId("syncthing://$compact?name=phone"))
        assertTrue(SyncthingFormatHelper.isLikelyValidDeviceId(sampleId))
        assertTrue(SyncthingFormatHelper.isLikelyValidDeviceId(compact))
        assertFalse(SyncthingFormatHelper.isLikelyValidDeviceId("INVALID-123"))
    }

    @Test
    fun extractPathFromSafTreeUriHandlesPrimaryAndSdCard() {
        assertEquals(
            "/storage/emulated/0/Documents/Syncthing/Sync",
            SyncthingFormatHelper.extractPathFromSafTreeUri(
                "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FSyncthing%2FSync",
            ),
        )
        assertEquals(
            "/storage/emulated/0",
            SyncthingFormatHelper.extractPathFromSafTreeUri(
                "content://com.android.externalstorage.documents/tree/primary%3A",
            ),
        )
        assertEquals(
            "/storage/1234-5678/Backups",
            SyncthingFormatHelper.extractPathFromSafTreeUri(
                "content://com.android.externalstorage.documents/tree/1234-5678%3ABackups",
            ),
        )
        assertNull(SyncthingFormatHelper.extractPathFromSafTreeUri("content://other/no-tree"))
    }

    @Test
    fun buildUrlEncodesUnicodeFolderIdPathSegments() {
        val url = SyncthingRestClient.buildUrl(18384, listOf("rest", "config", "folders", "22081212c_azcs-照片"))
        assertEquals("http://127.0.0.1:18384/rest/config/folders/22081212c_azcs-%E7%85%A7%E7%89%87", url.toString())
    }

    @Test
    fun mergeFolderJsonPreservesUnknownFieldsAndAlwaysIncludesLocalDevice() {
        val base =
            JSONObject().apply {
                put("id", "old")
                put("markerName", ".stfolder")
                put("maxConflicts", 10)
                put("versioning", JSONObject().put("cleanupIntervalS", 3600).put("fsType", "basic"))
            }
        val cfg =
            SyncthingFolderConfig(
                id = "abcde-12345",
                label = "相册同步",
                path = "/storage/emulated/0/DCIM",
                type = "sendonly",
                paused = true,
                versioningType = "trashcan",
                versioningParams = mapOf("cleanoutDays" to "30"),
                devices = listOf(SyncthingFolderDeviceRef(remoteId, encryptionPassword = "secret")),
            )

        val merged = SyncthingRestParsers.mergeFolderJson(base, cfg, sampleId)
        assertEquals("abcde-12345", merged.getString("id"))
        assertEquals("相册同步", merged.getString("label"))
        assertEquals("sendonly", merged.getString("type"))
        assertTrue(merged.getBoolean("paused"))
        // 保留未编辑的高级字段
        assertEquals(".stfolder", merged.getString("markerName"))
        assertEquals(10, merged.getInt("maxConflicts"))
        assertEquals(3600, merged.getJSONObject("versioning").getInt("cleanupIntervalS"))
        assertEquals("30", merged.getJSONObject("versioning").getJSONObject("params").getString("cleanoutDays"))

        // 设备列表自动保留本机 Device ID 并附带远端设备加密密码
        val devs = merged.getJSONArray("devices")
        assertEquals(2, devs.length())
        assertEquals(sampleId, devs.getJSONObject(0).getString("deviceID"))
        assertEquals(remoteId, devs.getJSONObject(1).getString("deviceID"))
        assertEquals("secret", devs.getJSONObject(1).getString("encryptionPassword"))
    }

    @Test
    fun parsePendingFoldersAndComputeRates() {
        val pendingJson =
            JSONObject().put(
                "notes-01",
                JSONObject().put(
                    "offeredBy",
                    JSONObject().put(
                        remoteId,
                        JSONObject()
                            .put("label", "工作笔记")
                            .put("time", "2026-12-29T12:00:00+08:00")
                            .put("receiveEncrypted", true),
                    ),
                ),
            )
        val parsed = SyncthingRestParsers.parsePendingFolders(pendingJson, mapOf(remoteId to "办公室 PC"))
        assertEquals(1, parsed.size)
        assertEquals("notes-01", parsed[0].folderId)
        assertEquals("工作笔记", parsed[0].label)
        assertEquals("办公室 PC", parsed[0].offeredByDeviceName)
        assertTrue(parsed[0].receiveEncrypted)

        assertEquals(2048L, SyncthingFormatHelper.computeRateBps(1000L, 11240L, 5000L))
        assertEquals(0L, SyncthingFormatHelper.computeRateBps(5000L, 1000L, 5000L))
        assertEquals("2.0 KB/s", SyncthingFormatHelper.formatRate(2048L))
    }

    @Test
    fun parseFolderAndDeviceConfigsRoundTrip() {
        val foldersArr =
            JSONArray().put(
                JSONObject()
                    .put("id", "f1")
                    .put("label", "文档")
                    .put("path", "/storage/emulated/0/Docs")
                    .put("type", "receiveonly")
                    .put("paused", false)
                    .put("ignorePerms", true)
                    .put("devices", JSONArray().put(JSONObject().put("deviceID", sampleId))),
            )
        val folders = SyncthingRestParsers.parseFolderConfigs(foldersArr)
        assertEquals(1, folders.size)
        assertEquals("receiveonly", folders[0].type)
        assertEquals(1, folders[0].devices.size)

        val devMerged =
            SyncthingRestParsers.mergeDeviceJson(
                JSONObject().put("remoteGUIPort", 8384),
                SyncthingDeviceConfig(
                    deviceId = remoteId,
                    name = "Home NAS",
                    addresses = listOf("tcp://10.0.0.2:22000", "dynamic"),
                    compression = "always",
                    introducer = true,
                    maxSendKbps = 512,
                ),
            )
        assertEquals(8384, devMerged.getInt("remoteGUIPort"))
        assertEquals("Home NAS", devMerged.getString("name"))
        assertEquals(2, devMerged.getJSONArray("addresses").length())
        assertEquals(512, devMerged.getInt("maxSendKbps"))
    }

    @Test
    fun buildUpstreamUrlEncodesSpecialPathCharsAndPreservesQuery() {
        val url =
            DebugApiSyncthingHandlers.buildUpstreamUrl(
                18384,
                "/rest/config/folders/a#b?c 照片",
                "folder=22081212c_azcs-%E7%85%A7%E7%89%87&limit=50",
            )
        assertEquals(
            "http://127.0.0.1:18384/rest/config/folders/a%23b%3Fc%20%E7%85%A7%E7%89%87?folder=22081212c_azcs-%E7%85%A7%E7%89%87&limit=50",
            url.toString(),
        )
        assertEquals(
            "http://127.0.0.1:18384/",
            DebugApiSyncthingHandlers.buildUpstreamUrl(18384, "", "").toString(),
        )
        assertEquals(
            "http://127.0.0.1:18384/assets/",
            DebugApiSyncthingHandlers.buildUpstreamUrl(18384, "/assets/", "").toString(),
        )
        assertEquals(
            "http://127.0.0.1:18384/",
            DebugApiSyncthingHandlers.buildUpstreamUrl(18384, "//", "").toString(),
        )
        assertEquals(
            "/api/debug/syncthing-ui/rest/config/folders/%E7%85%A7%E7%89%87?a=1",
            DebugApiSyncthingHandlers.buildRedirectLocation("/api/debug/syncthing-ui/rest/config/folders/照片", "a=1"),
        )
        assertEquals(
            "/api/debug/syncthing-ui/",
            DebugApiSyncthingHandlers.buildRedirectLocation("/api/debug/syncthing-ui", ""),
        )
        assertNull(
            DebugApiSyncthingHandlers.buildRedirectLocation("/api/debug/syncthing-ui/foo\r\nSet-Cookie: evil=1", ""),
        )
        assertNull(
            DebugApiSyncthingHandlers.buildRedirectLocation("/api/debug/syncthing-ui/", "a=1\nb=2"),
        )
    }

    @Test
    fun isPathWithinBaseDirRejectsTraversalAndPrefixSpoofing() {
        val root = Files.createTempDirectory("mfca-st-root").toFile()
        val sibling = File(root.parentFile, "${root.name}-sibling")
        sibling.mkdirs()
        try {
            val nested = File(root, "sub/file.txt")
            assertTrue(isPathWithinBaseDir(root, nested))
            assertTrue(isPathWithinBaseDir(root, root))
            assertFalse(isPathWithinBaseDir(root, File(root, "../outside.txt")))
            assertFalse(isPathWithinBaseDir(root, File(sibling, "leak.txt")))
        } finally {
            root.deleteRecursively()
            sibling.deleteRecursively()
        }
    }
}

package info.loveyu.mfca.plugin

import android.content.ContextWrapper
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.InputPluginConfig
import info.loveyu.mfca.config.models.OutputPluginConfig
import info.loveyu.mfca.config.models.PluginMode
import info.loveyu.mfca.config.models.PluginModeConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.output.plugin.OutputPluginDispatcher
import info.loveyu.mfca.plugin.core.PluginBase
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.util.http.HttpDownloader
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PluginRemoteConfigTest {

    @Test
    fun `plugin slot configUrl and configHeaders pass schema validation and load correctly`() {
        val yaml =
            """
            version: "0.1"
            plugin:
              input:
                - slot: 0
                  url: "https://example.com/libInput_plugin_slot_0_plugin.so"
                  configUrl: "https://example.com/api/config/read/message-forward/plugin-private-rules"
                  configHeaders:
                    Authorization: "Bearer test-token"
                    X-Custom: "123"
            """.trimIndent()

        val config = ConfigLoader.loadConfig(yaml)
        assertEquals(1, config.plugin.input.size)
        val slot0 = config.plugin.input.first()
        assertEquals(0, slot0.slot)
        assertEquals("https://example.com/api/config/read/message-forward/plugin-private-rules", slot0.configUrl)
        assertEquals("Bearer test-token", slot0.configHeaders["Authorization"])
        assertEquals("123", slot0.configHeaders["X-Custom"])
    }

    @Test
    fun `normalizeConfigToJson accepts JSON and YAML and rejects HTML error pages`() {
        val jsonText = """{"minWifiSignalStrength": -60.0, "profiles": [{"profile": "默认", "default": true}]}"""
        assertEquals(jsonText, PluginManager.normalizeConfigToJson(jsonText))

        val yamlText =
            """
            minWifiSignalStrength: -60.0
            debounceProfile: true
            profiles:
              - profile: 默认
                default: true
            """.trimIndent()
        val normalized = PluginManager.normalizeConfigToJson(yamlText)
        val parsed = JSONObject(normalized)
        assertEquals(-60.0, parsed.getDouble("minWifiSignalStrength"), 0.001)
        assertEquals(true, parsed.getBoolean("debounceProfile"))
        assertEquals("默认", parsed.getJSONArray("profiles").getJSONObject(0).getString("profile"))

        try {
            PluginManager.normalizeConfigToJson("<html><body>502 Bad Gateway</body></html>")
            fail("Expected HTML response to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `HttpDownloader buildRequest attaches custom headers`() {
        val req =
            HttpDownloader.buildRequest(
                "https://example.com/api/config/read/message-forward/plugin-private-rules",
                HttpDownloader.Config(
                    userAgent = "FlowGate-Android",
                    headers = mapOf("Authorization" to "Bearer secret-123", "X-Env" to "prod"),
                ),
            )
        assertEquals("FlowGate-Android", req.header("User-Agent"))
        assertEquals("Bearer secret-123", req.header("Authorization"))
        assertEquals("prod", req.header("X-Env"))
    }

    @Test
    fun `isValidElfFile validates ELF class, endianness, ET_DYN type, and ABI machine match`() {
        val dir = Files.createTempDirectory("elf-check").toFile()
        try {
            fun makeElf(eiClass: Int, eiData: Int, eType: Int, eMachine: Int): File {
                val bytes = ByteArray(24)
                bytes[0] = 0x7F
                bytes[1] = 'E'.code.toByte()
                bytes[2] = 'L'.code.toByte()
                bytes[3] = 'F'.code.toByte()
                bytes[4] = eiClass.toByte()
                bytes[5] = eiData.toByte()
                bytes[16] = (eType and 0xFF).toByte()
                bytes[17] = ((eType shr 8) and 0xFF).toByte()
                bytes[18] = (eMachine and 0xFF).toByte()
                bytes[19] = ((eMachine shr 8) and 0xFF).toByte()
                return File(dir, "lib_${eiClass}_${eiData}_${eType}_${eMachine}.so").apply {
                    writeBytes(bytes)
                }
            }

            val arm64 = makeElf(eiClass = 2, eiData = 1, eType = 3, eMachine = 183)
            val arm32 = makeElf(eiClass = 1, eiData = 1, eType = 3, eMachine = 40)
            val x8664 = makeElf(eiClass = 2, eiData = 1, eType = 3, eMachine = 62)
            val x86 = makeElf(eiClass = 1, eiData = 1, eType = 3, eMachine = 3)
            val execFile = makeElf(eiClass = 2, eiData = 1, eType = 2, eMachine = 183)
            val bigEndian = makeElf(eiClass = 2, eiData = 2, eType = 3, eMachine = 183)

            assertTrue(PluginManager.isValidElfFile(arm64, "arm64-v8a"))
            assertFalse(PluginManager.isValidElfFile(arm64, "armeabi-v7a"))
            assertFalse(PluginManager.isValidElfFile(arm64, "x86_64"))
            assertTrue(PluginManager.isValidElfFile(arm32, "armeabi-v7a"))
            assertTrue(PluginManager.isValidElfFile(x8664, "x86_64"))
            assertTrue(PluginManager.isValidElfFile(x86, "x86"))
            assertFalse(PluginManager.isValidElfFile(execFile, "arm64-v8a"))
            assertFalse(PluginManager.isValidElfFile(bigEndian, "arm64-v8a"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extractSoFromZip prefers matching ABI directory entry over earlier entries`() {
        val dir = Files.createTempDirectory("zip-abi-test").toFile()
        try {
            val zipFile = File(dir, "multi_abi.zip")
            val x86Payload = "x86-payload".toByteArray()
            val arm64Payload = "arm64-payload".toByteArray()
            ZipOutputStream(zipFile.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("jniLibs/x86_64/libdemo_plugin.so"))
                zos.write(x86Payload)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("jniLibs/arm64-v8a/libdemo_plugin.so"))
                zos.write(arm64Payload)
                zos.closeEntry()
            }

            val extracted = PluginManager.extractSoFromZip(zipFile, File(dir, "out"), targetAbi = "arm64-v8a")
            assertArrayEquals(arm64Payload, extracted.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `serial plugin mode passes previous slot modifications to subsequent slots`() {
        val tempDir = Files.createTempDirectory("plugin-serial-test").toFile()
        val fakeCtx =
            object : ContextWrapper(null) {
                override fun getFilesDir(): File = tempDir
            }
        val receivedBySlot1 = mutableListOf<JSONObject>()
        val slot0 =
            object : PluginBase("slot0") {
                override fun load(soPath: String) {
                    loaded = true
                }

                override fun getCapabilities(): Int = CAP_FRONT or CAP_REAR

                override fun process(inputJson: String): String {
                    val obj = JSONObject(inputJson)
                    return when (obj.optString("type")) {
                        "input_rear" ->
                            JSONObject().apply {
                                put("action", "modify")
                                put("statusCode", 201)
                                put("responseBody", "from-slot0")
                                put("responseHeaders", JSONObject(mapOf("X-Rear-0" to "r0")))
                            }.toString()
                        else ->
                            JSONObject().apply {
                                put("action", "modify")
                                put("headers", JSONObject(mapOf("X-Slot-0" to "v0")))
                                put("metadata", JSONObject(mapOf("m0" to "1")))
                            }.toString()
                    }
                }
            }
        val slot1 =
            object : PluginBase("slot1") {
                override fun load(soPath: String) {
                    loaded = true
                }

                override fun getCapabilities(): Int = CAP_FRONT or CAP_REAR

                override fun process(inputJson: String): String {
                    val obj = JSONObject(inputJson)
                    receivedBySlot1 += obj
                    return when (obj.optString("type")) {
                        "input_rear" ->
                            JSONObject().apply {
                                put("action", "modify")
                                put("responseBody", obj.optString("responseBody") + "+slot1")
                                put("responseHeaders", JSONObject(mapOf("X-Rear-1" to "r1")))
                            }.toString()
                        else ->
                            JSONObject().apply {
                                put("action", "modify")
                                put("headers", JSONObject(mapOf("X-Slot-1" to "v1")))
                            }.toString()
                    }
                }
            }

        val engine = PluginEngine(fakeCtx, "input") { slot -> if (slot == 0) slot0 else slot1 }
        try {
            listOf(0, 1).forEach { slot ->
                val so = engine.getInstalledPath(slot)
                so.parentFile?.mkdirs()
                so.writeBytes(byteArrayOf(0))
                assertTrue(engine.loadPlugin(slot))
            }

            // 1. Input front serial passthrough
            val inputDispatcher =
                InputPluginDispatcher(
                    engine,
                    InputPluginConfig(
                        enabled = true,
                        front = PluginModeConfig(mode = PluginMode.SERIAL, slots = listOf(0, 1)),
                        rear = PluginModeConfig(mode = PluginMode.SERIAL, slots = listOf(0, 1)),
                    ),
                )
            val frontOut =
                inputDispatcher.interceptFront(
                    InputMessage(
                        source = "in1",
                        data = "hello".toByteArray(),
                        headers = mapOf("X-Init" to "0"),
                    ),
                )!!
            assertEquals("v0", receivedBySlot1.last().getJSONObject("headers").getString("X-Slot-0"))
            assertEquals("1", receivedBySlot1.last().getJSONObject("metadata").getString("m0"))
            assertEquals("v0", frontOut.headers["X-Slot-0"])
            assertEquals("v1", frontOut.headers["X-Slot-1"])
            assertEquals("0", frontOut.headers["X-Init"])

            // 2. Input rear serial passthrough
            val rearOut =
                inputDispatcher.interceptRear(
                    sourceName = "in1",
                    uri = "/hook",
                    method = "POST",
                    statusCode = 200,
                    responseBody = "OK",
                    responseHeaders = mapOf("X-Orig" to "orig"),
                )!!
            assertEquals(201, receivedBySlot1.last().getInt("statusCode"))
            assertEquals("from-slot0", receivedBySlot1.last().getString("responseBody"))
            assertEquals("r0", receivedBySlot1.last().getJSONObject("responseHeaders").getString("X-Rear-0"))
            assertEquals(201, rearOut.statusCode)
            assertEquals("from-slot0+slot1", rearOut.responseBody)
            assertEquals("r0", rearOut.responseHeaders["X-Rear-0"])
            assertEquals("r1", rearOut.responseHeaders["X-Rear-1"])
            assertEquals("orig", rearOut.responseHeaders["X-Orig"])

            // 3. Output serial passthrough
            val outputDispatcher =
                OutputPluginDispatcher(
                    engine,
                    OutputPluginConfig(
                        enabled = true,
                        front = PluginModeConfig(mode = PluginMode.SERIAL, slots = listOf(0, 1)),
                    ),
                )
            val (_, outHeaders) =
                outputDispatcher.intercept(
                    outputName = "out1",
                    outputTypeName = "http",
                    data = "hello".toByteArray(),
                    headers = mapOf("X-Orig" to "orig"),
                    ruleName = "r1",
                    source = "in1",
                )!!
            assertEquals("v0", receivedBySlot1.last().getJSONObject("headers").getString("X-Slot-0"))
            assertEquals("v0", outHeaders["X-Slot-0"])
            assertEquals("v1", outHeaders["X-Slot-1"])
            assertEquals("orig", outHeaders["X-Orig"])
        } finally {
            engine.unloadAll()
            tempDir.deleteRecursively()
        }
    }
}

package info.loveyu.mfca.plugin

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.util.http.HttpDownloader
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
}

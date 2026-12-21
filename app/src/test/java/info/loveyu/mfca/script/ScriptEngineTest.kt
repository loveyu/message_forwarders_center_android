package info.loveyu.mfca.script

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.NetworkGroupConfig
import info.loveyu.mfca.config.models.ScriptItemConfig
import info.loveyu.mfca.util.network.NetworkConditionChecker
import info.loveyu.mfca.util.network.WifiEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptEngineTest {
    private val engine = ScriptEngine()

    @Test
    fun evaluatesModernEsSyntaxAndEvent() {
        val script =
            """
            const { ssid, captivePortal } = event;
            console.log("wifi", ssid);
            `ssid=${'$'}{ssid},portal=${'$'}{captivePortal}`;
            """.trimIndent()
        val result =
            engine.execute(
                script = script,
                context =
                    ScriptExecutionContext(
                        scriptName = "test",
                        eventJson = """{"ssid":"Corp-WiFi","captivePortal":true}""",
                    ),
            )
        assertTrue("expected ok, got error=${result.error}", result.ok)
        assertEquals("ssid=Corp-WiFi,portal=true", result.output)
        assertEquals(listOf("wifi Corp-WiFi"), result.logs)
    }

    @Test
    fun injectsConfigObjectAndDefaultsToEmptyObject() {
        val withConfig =
            engine.execute(
                script = """`${'$'}{config.username}@${'$'}{config.portalHost}:${'$'}{config.retries}`""",
                context =
                    ScriptExecutionContext(
                        scriptName = "portal",
                        configJson = """{"username":"alice","portalHost":"1.1.1.3","retries":2}""",
                    ),
            )
        assertTrue("expected ok, got error=${withConfig.error}", withConfig.ok)
        assertEquals("alice@1.1.1.3:2", withConfig.output)

        val defaultConfig =
            engine.execute(
                script = "typeof config === 'object' && Object.keys(config).length === 0 ? 'empty' : 'other'",
            )
        assertTrue(defaultConfig.ok)
        assertEquals("empty", defaultConfig.output)
    }

    @Test
    fun loadsScriptsNodeFromYamlConfigAndEncodesConfigMap() {
        val yaml =
            """
            version: "0.1"
            scripts:
              - name: wsw_portal_auth
                enabled: true
                events:
                  - wifi_captive_portal
                  - wifi_available
                wifiGroups:
                  - office
                ssids:
                  - wsw-download
                  - "~OP-.*"
                captivePortalOnly: true
                timeout: 15s
                config:
                  portalHost: "1.1.1.3"
                  username: "alice"
                  trustedHosts:
                    - "1.1.1.3"
                    - "10.0.2.210"
                content: |
                  `${'$'}{config.username}@${'$'}{config.portalHost}:${'$'}{config.trustedHosts.length}`;
            """.trimIndent()

        val appConfig = ConfigLoader.loadConfig(yaml)
        assertEquals(1, appConfig.scripts.size)
        val item = appConfig.scripts.first()
        assertEquals("wsw_portal_auth", item.name)
        assertTrue(item.enabled)
        assertTrue(item.captivePortalOnly)
        assertEquals(listOf("wifi_captive_portal", "wifi_available"), item.events)
        assertEquals(listOf("office"), item.wifiGroups)
        assertEquals(listOf("wsw-download", "~OP-.*"), item.ssids)
        assertEquals(15_000L, item.timeout.millis)

        val configJson = ScriptRuntime.encodeMapToJson(item.config)
        val run =
            engine.execute(
                script = item.content,
                context =
                    ScriptExecutionContext(
                        scriptName = item.name,
                        configJson = configJson,
                        timeoutMs = item.timeout.millis,
                    ),
            )
        assertTrue("expected ok, got error=${run.error}", run.ok)
        assertEquals("alice@1.1.1.3:2", run.output)
    }

    @Test
    fun loadsRemoteContentUrlScriptFromYamlAndResolvesRemoteMeta() {
        val yaml =
            """
            version: "0.1"
            scripts:
              - name: wsw_portal_auth
                enabled: true
                events:
                  - wifi_captive_portal
                wifiGroups:
                  - office
                captivePortalOnly: true
                timeout: 15s
                contentUrl: "https://example.com/api/config/read/flow-gate-scripts/wsw_portal_auth?token=abc"
                contentHeaders:
                  Authorization: "Bearer test"
                config:
                  username: "alice"
            """.trimIndent()

        val appConfig = ConfigLoader.loadConfig(yaml)
        assertEquals(1, appConfig.scripts.size)
        val item = appConfig.scripts.first()
        assertEquals("", item.content)
        assertEquals(
            "https://example.com/api/config/read/flow-gate-scripts/wsw_portal_auth?token=abc",
            item.contentUrl,
        )
        assertEquals(mapOf("Authorization" to "Bearer test"), item.contentHeaders)

        // 远端已缓存时使用缓存体积与更新时间
        val cached =
            ScriptRuntime.resolveEffectiveSummary(
                name = item.name,
                cfg = item,
                localSizeBytes = null,
                localRule = null,
                remoteMeta = 2048L to 1700000000000L,
            )!!
        assertEquals("config", cached.source)
        assertEquals(2048L, cached.sizeBytes)
        assertTrue(cached.remoteCached)
        assertEquals(1700000000000L, cached.remoteUpdatedMs)
        assertEquals(item.contentUrl, cached.contentUrl)

        // 远端尚未缓存且拉取失败时，仍保留摘要并透出 remoteError
        val failed =
            ScriptRuntime.resolveEffectiveSummary(
                name = item.name,
                cfg = item,
                localSizeBytes = null,
                localRule = null,
                remoteMeta = null,
                remoteError = "HTTP 403",
            )!!
        assertEquals(0L, failed.sizeBytes)
        assertFalse(failed.remoteCached)
        assertEquals("HTTP 403", failed.remoteError)
    }

    @Test
    fun validatesSyntaxWithoutExecutingScript() {
        val valid = engine.validateSyntax("const x = 1 + 2; function f() { return x; } throw new Error('must not run');")
        assertTrue("expected valid syntax, got error=${valid.error}", valid.ok)

        // 与 evaluate() 全局 Script 编译语义保持一致：顶层 return 必须被拦截
        val topLevelReturn = engine.validateSyntax("if (true) return 1;")
        assertFalse("top-level return must be rejected", topLevelReturn.ok)
        assertTrue(topLevelReturn.error?.isNotBlank() == true)

        val invalid = engine.validateSyntax("function broken( { return 1;")
        assertFalse(invalid.ok)
        assertTrue(invalid.error?.isNotBlank() == true)
    }

    @Test
    fun resolvesEffectiveSummaryAllowsClearingWifiFilterAndOverridingTimeout() {
        val cfg =
            ScriptItemConfig(
                name = "portal",
                enabled = true,
                events = listOf("wifi_captive_portal"),
                ssids = listOf("wsw-download", "~OP-.*"),
                wifiGroups = listOf("office"),
                captivePortalOnly = true,
                timeout = Duration("15s"),
                config = mapOf("host" to "1.1.1.3"),
                content = "const a = 1;",
            )

        // 仅主配置托管
        val fromConfig = ScriptRuntime.resolveEffectiveSummary("portal", cfg, null, null)!!
        assertEquals("config", fromConfig.source)
        assertEquals(listOf("wsw-download", "~OP-.*"), fromConfig.ssids)
        assertEquals(listOf("office"), fromConfig.wifiGroups)
        assertEquals(15_000L, fromConfig.timeoutMs)
        assertTrue(fromConfig.hasConfig)
        assertEquals("const a = 1;".toByteArray(Charsets.UTF_8).size.toLong(), fromConfig.sizeBytes)

        // 本地覆盖显式清空 ssids/wifiGroups 时，不得回落到主配置，且可覆盖 timeoutMs
        val clearedLocalRule =
            ScriptRule(
                name = "portal",
                enabled = true,
                events = listOf("wifi_available"),
                ssids = emptyList(),
                wifiGroups = emptyList(),
                captivePortalOnly = false,
                timeoutMs = 25_000L,
            )
        val overridden = ScriptRuntime.resolveEffectiveSummary("portal", cfg, 128L, clearedLocalRule)!!
        assertEquals("override", overridden.source)
        assertTrue(overridden.ssids.isEmpty())
        assertTrue(overridden.wifiGroups.isEmpty())
        assertEquals(25_000L, overridden.timeoutMs)
        assertEquals(128L, overridden.sizeBytes)
        assertEquals(listOf("wifi_available"), overridden.events)
        assertFalse(overridden.captivePortalOnly)
    }

    @Test
    fun matchesWifiEventByWifiGroupAndMultiSsidRegex() {
        val prevGroups = NetworkConditionChecker.getNetworkGroups()
        try {
            NetworkConditionChecker.setNetworkGroups(
                mapOf(
                    "office" to
                        NetworkGroupConfig(
                            ssid = listOf("wsw-download", "~OP-.*"),
                            bssid = listOf("aa:bb:cc:dd:ee:01"),
                        ),
                ),
            )

            val summary =
                EffectiveScriptSummary(
                    name = "wsw_portal_auth",
                    source = "local",
                    enabled = true,
                    events = listOf("wifi_captive_portal", "wifi_available"),
                    ssids = listOf("Guest-Lab", "~Test-\\d+"),
                    wifiGroups = listOf("office"),
                    captivePortalOnly = true,
                    timeoutMs = 15_000L,
                    hasConfig = false,
                    sizeBytes = 100L,
                )

            fun mkEvent(
                ssid: String?,
                bssid: String? = null,
                portal: Boolean = true,
                type: String = "wifi_captive_portal",
            ) = WifiEvent(
                event = type,
                ssid = ssid,
                bssid = bssid,
                ip = "10.4.117.50",
                validated = false,
                captivePortal = portal,
                networkHandle = 1L,
            )

            // 命中 wifiGroup 内精确 SSID
            assertTrue(ScriptRuntime.matchesWifiEvent(summary, mkEvent("wsw-download")))
            // 命中 wifiGroup 内正则 SSID
            assertTrue(ScriptRuntime.matchesWifiEvent(summary, mkEvent("OP-Office-5G")))
            // SSID 改名但命中 wifiGroup 内 BSSID（忽略大小写）
            assertTrue(ScriptRuntime.matchesWifiEvent(summary, mkEvent("Renamed-AP", bssid = "AA:BB:CC:DD:EE:01")))
            // 命中规则自身多 SSID / 正则（并集）
            assertTrue(ScriptRuntime.matchesWifiEvent(summary, mkEvent("Guest-Lab")))
            assertTrue(ScriptRuntime.matchesWifiEvent(summary, mkEvent("Test-42")))
            // 家庭 WiFi 不命中
            assertFalse(ScriptRuntime.matchesWifiEvent(summary, mkEvent("Home-WiFi", bssid = "11:22:33:44:55:66")))
            // 非 Captive Portal 不命中
            assertFalse(ScriptRuntime.matchesWifiEvent(summary, mkEvent("wsw-download", portal = false)))
        } finally {
            NetworkConditionChecker.setNetworkGroups(prevGroups)
        }
    }

    @Test
    fun catchesRuntimeErrorWithoutCrashing() {
        val result = engine.execute("throw new Error('boom');")
        assertFalse(result.ok)
        assertTrue(result.error?.contains("boom") == true)
    }

    @Test
    fun interruptsInfiniteLoopOnTimeout() {
        val result =
            engine.execute(
                script = "while (true) {}",
                context = ScriptExecutionContext(scriptName = "loop", timeoutMs = 300L),
            )
        assertFalse(result.ok)
        assertTrue(
            "expected timeout/interrupt error, got: ${result.error}",
            result.error != null,
        )
    }
}

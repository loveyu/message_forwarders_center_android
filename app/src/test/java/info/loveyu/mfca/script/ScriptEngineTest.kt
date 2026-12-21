package info.loveyu.mfca.script

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.ScriptItemConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun resolvesEffectiveSummaryAllowsClearingSsidAndOverridingTimeout() {
        val cfg =
            ScriptItemConfig(
                name = "portal",
                enabled = true,
                events = listOf("wifi_captive_portal"),
                ssid = "wsw-download",
                captivePortalOnly = true,
                timeout = Duration("15s"),
                config = mapOf("host" to "1.1.1.3"),
                content = "const a = 1;",
            )

        // 仅主配置托管
        val fromConfig = ScriptRuntime.resolveEffectiveSummary("portal", cfg, null, null)!!
        assertEquals("config", fromConfig.source)
        assertEquals("wsw-download", fromConfig.ssid)
        assertEquals(15_000L, fromConfig.timeoutMs)
        assertTrue(fromConfig.hasConfig)
        assertEquals("const a = 1;".toByteArray(Charsets.UTF_8).size.toLong(), fromConfig.sizeBytes)

        // 本地覆盖显式清空 ssid（localRule.ssid == null）时，不得回落到主配置 ssid，且可覆盖 timeoutMs
        val clearedLocalRule =
            ScriptRule(
                name = "portal",
                enabled = true,
                events = listOf("wifi_available"),
                ssid = null,
                captivePortalOnly = false,
                timeoutMs = 25_000L,
            )
        val overridden = ScriptRuntime.resolveEffectiveSummary("portal", cfg, 128L, clearedLocalRule)!!
        assertEquals("override", overridden.source)
        assertNull(overridden.ssid)
        assertEquals(25_000L, overridden.timeoutMs)
        assertEquals(128L, overridden.sizeBytes)
        assertEquals(listOf("wifi_available"), overridden.events)
        assertFalse(overridden.captivePortalOnly)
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

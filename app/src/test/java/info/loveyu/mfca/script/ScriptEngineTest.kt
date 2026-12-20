package info.loveyu.mfca.script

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

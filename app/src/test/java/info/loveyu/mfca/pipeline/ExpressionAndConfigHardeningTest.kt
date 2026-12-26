package info.loveyu.mfca.pipeline

import info.loveyu.mfca.config.ConfigLoadException
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.HttpInputDsnParser
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.pipeline.core.isText
import info.loveyu.mfca.pipeline.expression.executeFilter
import info.loveyu.mfca.pipeline.expression.executeTwoPhaseFilter
import info.loveyu.mfca.pipeline.expression.extractPath
import info.loveyu.mfca.pipeline.expression.evaluateFormatTemplate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressionAndConfigHardeningTest : ExpressionEngineBaseTest() {

    @Test
    fun `two-phase filter does not pollute compiledFilters cache`() {
        val beforeSize = engine.compiledFilters.size
        repeat(20) { idx ->
            val data = """{"title":"msg-$idx"}""".toByteArray()
            assertTrue(engine.executeTwoPhaseFilter("\"{data.title}\" == \"msg-$idx\"", data))
        }
        assertEquals(beforeSize, engine.compiledFilters.size)
    }

    @Test
    fun `two-phase filter prevents double-quote injection bypass`() {
        val payload = """{"msg":"hello\" || true"}""".toByteArray()
        assertFalse(engine.executeTwoPhaseFilter("\"{data.msg}\" == \"expected\"", payload))
        assertTrue(engine.executeTwoPhaseFilter("\"{data.msg}\" == \"hello\\\" || true\"", payload))
    }

    @Test
    fun `filter function respects string literal arguments, bang negation, and comparison`() {
        val data = """{"msg":"hello world","items":[1,2,3]}""".toByteArray()
        assertTrue(engine.executeFilter("contains(msg, \"hello\")", data))
        assertFalse(engine.executeFilter("contains(msg, \"urgent\")", data))
        assertTrue(engine.executeFilter("!contains(msg, \"urgent\")", data))
        assertFalse(engine.executeFilter("!contains(msg, \"hello\")", data))
        assertTrue(engine.executeFilter("length(items) > 2", data))
        assertFalse(engine.executeFilter("length(items) > 5", data))
        assertFalse(engine.executeFilter("unknownFunc(msg)", data))
    }

    @Test
    fun `extractPath preserves prefix before nested array index`() {
        val json = JSONObject("""{"payload":{"data":{"items":[{"id":"k1"},{"id":"k2"}]}}}""")
        assertEquals("k2", engine.extractPath(json, "payload.data.items[1].id"))
    }

    @Test
    fun `format template passes string literal arguments to functions`() {
        val data = """{"title":"foo-bar"}""".toByteArray()
        val json = JSONObject(String(data))
        val out = String(engine.evaluateFormatTemplate("{replace(title, \"foo\", \"baz\")}", data, json, emptyMap()))
        assertEquals("baz-bar", out)
    }

    @Test
    fun `isText recognizes UTF-8 Chinese text and rejects binary`() {
        assertTrue(isText("这是一条中文测试消息 123".toByteArray(Charsets.UTF_8)))
        assertFalse(isText(byteArrayOf(0x00, 0x01, 0x02, 0x7F, 0x00)))
    }

    @Test
    fun `HttpInputDsnParser preserves percent-encoded credentials without double decode`() {
        val parsed = HttpInputDsnParser.parse("http://user%3A1:p%25ss%3A2@127.0.0.1:8080?bearerToken=a%26b%3Dc")
        assertEquals("user:1", parsed.basicAuth?.username)
        assertEquals("p%ss:2", parsed.basicAuth?.password)
        assertEquals("a&b=c", parsed.bearerAuth?.token)
    }

    @Test
    fun `HttpInputDsnParser preserves plus sign in BasicAuth credentials`() {
        val parsed = HttpInputDsnParser.parse("http://user+1:p+ss+word@127.0.0.1:8080")
        assertEquals("user+1", parsed.basicAuth?.username)
        assertEquals("p+ss+word", parsed.basicAuth?.password)
    }

    @Test
    fun `ConfigLoader validates map-based formatSteps in rule transform`() {
        val cfg =
            ConfigLoader.loadConfig(
                """
                outputs:
                  http:
                    - name: out1
                      url: https://example.com/hook
                rules:
                  - name: r1
                    from: in1
                    pipeline:
                      - transform:
                          formatSteps:
                            - ${'$'}data.tag: "v1"
                            - ${'$'}header.X-Tag: "v1"
                        to: out1
                """.trimIndent(),
            )
        val steps = cfg.rules.single().pipeline.single().transform?.formatSteps
        assertEquals(2, steps?.size)
        assertEquals("\$data.tag", steps?.get(0)?.target)
        assertEquals("\$header.X-Tag", steps?.get(1)?.target)
    }

    @Test
    fun `ConfigLoader supports scalar stringList, refreshInterval 0, and rejects invalid workers`() {
        assertEquals(30_000L, Duration("30").millis)
        assertEquals(0L, Duration("0").millis)

        val valid =
            ConfigLoader.loadConfig(
                """
                inputs:
                  m2m:
                    - name: vpn1
                      configUrl: https://example.com/sub.yaml
                      refreshInterval: "0"
                outputs:
                  http:
                    - name: out1
                      url: https://example.com/hook
                rules:
                  - name: r1
                    from: vpn1
                    pipeline:
                      - to: out1
                """.trimIndent(),
            )
        assertEquals(listOf("out1"), valid.rules.single().pipeline.single().to)
        assertEquals(0L, valid.inputs.m2m.single().refreshIntervalMs)

        val invalidErr =
            runCatching {
                ConfigLoader.loadConfig(
                    """
                    queues:
                      memory:
                        q1:
                          workers: 0
                    """.trimIndent(),
                )
            }.exceptionOrNull()
        assertTrue(invalidErr is ConfigLoadException)
    }
}

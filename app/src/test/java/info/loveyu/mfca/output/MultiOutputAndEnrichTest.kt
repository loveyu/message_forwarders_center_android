package info.loveyu.mfca.output

import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.ClipboardRelayConfig
import info.loveyu.mfca.pipeline.enrich.ClipboardRelayEnricher
import info.loveyu.mfca.pipeline.enrich.EnrichAbortException
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.ui.component.MarkdownParser
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 针对 MultiOutput 回调聚合、ClipboardRelayEnricher 阻断语义与 Markdown 链接白名单的回归测试。 */
class MultiOutputAndEnrichTest {

    private class StubOutput(
        override val name: String,
        private val result: Boolean,
    ) : Output {
        override val type: OutputType = OutputType.mqtt

        override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
            callback?.invoke(result)
        }

        override fun isAvailable(): Boolean = true
    }

    @Test
    fun `MultiOutput aggregates sub-output callback results accurately`() {
        val item = QueueItem(data = "hi".toByteArray())

        var allFailResult: Boolean? = null
        MultiOutput("fanout_fail", listOf(StubOutput("a", false), StubOutput("b", false))).send(item) {
            allFailResult = it
        }
        assertFalse(allFailResult ?: true)

        var partialOkResult: Boolean? = null
        MultiOutput("fanout_partial", listOf(StubOutput("a", false), StubOutput("b", true))).send(item) {
            partialOkResult = it
        }
        assertTrue(partialOkResult ?: false)

        var emptyResult: Boolean? = null
        MultiOutput("fanout_empty", emptyList()).send(item) { emptyResult = it }
        assertFalse(emptyResult ?: true)
    }

    @Test
    fun `ClipboardRelayEnricher aborts step when payload exceeds threshold with no matching endpoint`() = runBlocking {
        val inputName = "test_relay_action_abort"
        val cfg =
            ActionInputConfig(
                name = inputName,
                deviceName = "test-dev",
                relay = ClipboardRelayConfig(thresholdKb = 1, endpoints = emptyList()),
            )
        val enricher = ClipboardRelayEnricher(context = null, configLookup = { if (it == inputName) cfg else null })
        try {
            val payload = JSONObject().put("type", "clipboardText").put("content", "a".repeat(2048))
            try {
                enricher.enrich(payload, inputName)
                fail("Expected EnrichAbortException for oversized payload without endpoint")
            } catch (_: EnrichAbortException) {
                assertFalse("失败阻断时不应污染原 JSON 的 relayType", payload.has("relayType"))
            }
        } finally {
            enricher.shutdown()
        }
    }

    @Test
    fun `MarkdownParser blocks javascript scheme and preserves safe https links`() {
        assertNull(MarkdownParser.sanitizeLinkUrl("javascript:alert(1)"))
        assertNull(MarkdownParser.sanitizeLinkUrl("file:///etc/passwd"))
        assertNull(MarkdownParser.sanitizeLinkUrl("/api/platform/v1/evidence/1"))
        assertEquals(
            "https://example.com/a\"b",
            MarkdownParser.sanitizeLinkUrl("https://example.com/a\"b"),
        )
    }
}

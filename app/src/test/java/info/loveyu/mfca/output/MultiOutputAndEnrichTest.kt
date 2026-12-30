package info.loveyu.mfca.output

import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.ClipboardRelayConfig
import info.loveyu.mfca.config.models.ClipboardRelayEndpointConfig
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
    fun `ClipboardRelayEnricher passes through small payloads under threshold but aborts oversized image or text without endpoint`() =
        runBlocking {
            val inputName = "test_relay_action_no_endpoint"
            val cfg =
                ActionInputConfig(
                    name = inputName,
                    deviceName = "test-dev",
                    relay = ClipboardRelayConfig(thresholdKb = 1, endpoints = emptyList()),
                )
            val enricher = ClipboardRelayEnricher(context = null, configLookup = { if (it == inputName) cfg else null })
            try {
                // 小文本与小图片（<= thresholdKb）允许直接走 MQTT
                val smallText = JSONObject().put("type", "clipboardText").put("content", "hello")
                val smallTextRes = enricher.enrich(smallText, inputName)
                assertEquals("text", smallTextRes?.optString("relayType"))
                assertEquals("hello", smallTextRes?.optString("content"))

                val smallPngB64 = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
                val smallImg = JSONObject().put("type", "latestImage").put("content", smallPngB64)
                val smallImgRes = enricher.enrich(smallImg, inputName)
                assertEquals("image", smallImgRes?.optString("relayType"))
                assertEquals(smallPngB64, smallImgRes?.optString("content"))

                // 超限文本无匹配 endpoint 时必须阻断，禁止大包直发 MQTT
                val bigText = JSONObject().put("type", "clipboardText").put("content", "a".repeat(2048))
                try {
                    enricher.enrich(bigText, inputName)
                    fail("Expected EnrichAbortException for oversized text without matching endpoint")
                } catch (_: EnrichAbortException) {
                    assertFalse(bigText.has("relayType"))
                }

                // 超限图片无匹配 endpoint 时必须阻断，禁止大图直发 MQTT
                val bigPngB64 = java.util.Base64.getEncoder().encodeToString(ByteArray(2048) { 7 })
                val bigImg = JSONObject().put("type", "latestImage").put("content", bigPngB64)
                try {
                    enricher.enrich(bigImg, inputName)
                    fail("Expected EnrichAbortException for oversized image without matching endpoint")
                } catch (_: EnrichAbortException) {
                    assertFalse(bigImg.has("relayType"))
                }
            } finally {
                enricher.shutdown()
            }
        }

    @Test
    fun `ClipboardRelayEnricher relays oversized image via HTTP and replaces content with V2 reference`() = runBlocking {
        val inputName = "test_relay_image_upload"
        var capturedPath: String? = null
        var capturedAuth: String? = null
        val server =
            object : fi.iki.elonen.NanoHTTPD("127.0.0.1", 0) {
                override fun serve(session: IHTTPSession): Response {
                    capturedPath = session.uri
                    capturedAuth = session.headers["authorization"]
                    return newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "ok")
                }
            }
        server.start()
        try {
            val cfg =
                ActionInputConfig(
                    name = inputName,
                    deviceName = "mobile-k50",
                    relay =
                        ClipboardRelayConfig(
                            thresholdKb = 1,
                            endpoints =
                                listOf(
                                    ClipboardRelayEndpointConfig(
                                        url = "http://127.0.0.1:${server.listeningPort}",
                                        centerId = "work",
                                        client = "mobile-k50",
                                        token = "tok123",
                                        imageMsgId = "clipboard-image",
                                        encoding = "raw",
                                    ),
                                ),
                        ),
                )
            val enricher = ClipboardRelayEnricher(context = null, configLookup = { if (it == inputName) cfg else null })
            val bigImageBytes = ByteArray(2048) { (it % 251).toByte() }
            val b64 = java.util.Base64.getEncoder().encodeToString(bigImageBytes)
            val payload = JSONObject().put("type", "latestImage").put("content", b64)
            val res = enricher.enrich(payload, inputName)
            assertEquals("/client/mobile-k50/clipboard-image", capturedPath)
            assertEquals("Bearer tok123", capturedAuth)
            assertEquals("image-v2", res?.optString("relayType"))
            val v2Ref = res?.optString("content").orEmpty()
            assertTrue("应替换为 V2 引用 ID，实际: $v2Ref", v2Ref.startsWith("mobile-k50/clipboard-image,centerId:work,sha1:"))
            assertTrue(v2Ref.endsWith(",length:${bigImageBytes.size},encoding:raw"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `ClipboardRelayEnricher aborts step when matched endpoint upload fails for oversized payload`() = runBlocking {
        val inputName = "test_relay_action_abort"
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val cfg =
            ActionInputConfig(
                name = inputName,
                deviceName = "test-dev",
                relay =
                    ClipboardRelayConfig(
                        thresholdKb = 1,
                        endpoints = listOf(ClipboardRelayEndpointConfig(url = "http://127.0.0.1:$deadPort", encoding = "raw")),
                    ),
            )
        val enricher = ClipboardRelayEnricher(context = null, configLookup = { if (it == inputName) cfg else null })
        try {
            val payload = JSONObject().put("type", "clipboardText").put("content", "a".repeat(2048))
            try {
                enricher.enrich(payload, inputName)
                fail("Expected EnrichAbortException when matched relay endpoint upload fails")
            } catch (_: EnrichAbortException) {
                assertFalse("上传失败阻断时不应污染原 JSON 的 relayType", payload.has("relayType"))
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

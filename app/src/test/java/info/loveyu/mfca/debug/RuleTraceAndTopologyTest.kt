package info.loveyu.mfca.debug

import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.HttpOutputConfig
import info.loveyu.mfca.config.models.InputsConfig
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.LinkOutputConfig
import info.loveyu.mfca.config.models.LinkRole
import info.loveyu.mfca.config.models.OutputsConfig
import info.loveyu.mfca.config.models.PipelineStep
import info.loveyu.mfca.config.models.QueueRefConfig
import info.loveyu.mfca.config.models.RuleConfig
import info.loveyu.mfca.pipeline.core.OutputTrace
import info.loveyu.mfca.pipeline.core.RuleExecutionTrace
import info.loveyu.mfca.pipeline.core.StepTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleTraceAndTopologyTest {

    @Test
    fun `summarizeTraceExecution reports skipped unavailable with concrete reason`() {
        val ruleTrace =
            RuleExecutionTrace(
                ruleName = "quick_clipboard_text",
                steps =
                    listOf(
                        StepTrace(
                            stepIndex = 0,
                            outputs =
                                listOf(
                                    OutputTrace(
                                        name = "clipboard_mqtt",
                                        found = true,
                                        type = "mqtt",
                                        available = false,
                                        status = "skipped_unavailable",
                                        reason = "link [mqtt_main] 未连接",
                                    ),
                                ),
                        ),
                    ),
            )

        val (status, summary) = summarizeTraceExecution(listOf(ruleTrace))
        assertEquals(RuleTraceRecord.STATUS_SKIPPED, status)
        assertTrue(summary.contains("quick_clipboard_text -> clipboard_mqtt"))
        assertTrue(summary.contains("link [mqtt_main] 未连接"))
    }

    @Test
    fun `summarizeTraceExecution reports partial when mixed sent and skipped`() {
        val ruleTrace =
            RuleExecutionTrace(
                ruleName = "dual_rule",
                steps =
                    listOf(
                        StepTrace(
                            stepIndex = 0,
                            outputs =
                                listOf(
                                    OutputTrace(name = "out_ok", found = true, available = true, status = "sent"),
                                    OutputTrace(
                                        name = "out_skip",
                                        found = true,
                                        available = false,
                                        status = "skipped_unavailable",
                                        reason = "link 未连接",
                                    ),
                                ),
                        ),
                    ),
            )

        val (status, summary) = summarizeTraceExecution(listOf(ruleTrace))
        assertEquals(RuleTraceRecord.STATUS_PARTIAL, status)
        assertTrue(summary.contains("out_skip"))
    }

    @Test
    fun `buildComponentTopology wires links inputs rules outputs and queues`() {
        val config =
            AppConfig(
                links = listOf(LinkConfig(id = "mqtt_main", dsn = "mqtt://127.0.0.1:1883")),
                inputs =
                    InputsConfig(
                        http = listOf(HttpInputConfig(name = "http_in", dsn = "http://0.0.0.0:8080")),
                        link =
                            listOf(
                                LinkInputConfig(
                                    name = "mqtt_in",
                                    linkIds = listOf("mqtt_main"),
                                    role = LinkRole.consumer,
                                ),
                            ),
                        action = listOf(ActionInputConfig(name = "quick_clipboard")),
                    ),
                outputs =
                    OutputsConfig(
                        http =
                            listOf(
                                HttpOutputConfig(
                                    name = "webhook",
                                    url = "https://example.com",
                                    queue = QueueRefConfig(name = "mem_q"),
                                    onFailureQueue = QueueRefConfig(name = "retry_q"),
                                ),
                            ),
                        link =
                            listOf(
                                LinkOutputConfig(
                                    name = "clipboard_mqtt",
                                    linkIds = listOf("mqtt_main"),
                                    role = LinkRole.producer,
                                ),
                            ),
                    ),
                rules =
                    listOf(
                        RuleConfig(
                            name = "quick_clipboard_text",
                            froms = listOf("quick_clipboard"),
                            pipeline = listOf(PipelineStep(to = listOf("clipboard_mqtt", "webhook"))),
                        ),
                    ),
            )

        val topology = buildComponentTopology(config)
        assertEquals(listOf("SYSTEM_INPUT:quick_clipboard"), topology.sourceMap["quick_clipboard"])
        assertEquals(listOf("LINK_INPUT:mqtt_in@mqtt_main"), topology.sourceMap["mqtt_in"])

        val edgeKeys = topology.edges.map { "${it.fromKey}->${it.toKey}:${it.kind}" }.toSet()
        assertTrue("LINK:mqtt_main->LINK_INPUT:mqtt_in@mqtt_main:link_in" in edgeKeys)
        assertTrue("SYSTEM_INPUT:quick_clipboard->RULE:quick_clipboard_text:rule_from" in edgeKeys)
        assertTrue("RULE:quick_clipboard_text->OUTPUT:clipboard_mqtt:rule_to" in edgeKeys)
        assertTrue("OUTPUT:clipboard_mqtt->LINK:mqtt_main:output_link" in edgeKeys)
        assertTrue("OUTPUT:webhook->QUEUE:queue:mem_q:output_queue" in edgeKeys)
        assertTrue("OUTPUT:webhook->QUEUE:queue:retry_q:output_fail_queue" in edgeKeys)
    }

    @Test
    fun `formatInputPreview detects binary payload and parseStatus validates values`() {
        val bin = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01)
        assertEquals("[binary 6 bytes]", RuleTraceRecorder.formatInputPreview(bin))
        assertEquals("hello", RuleTraceRecorder.formatInputPreview("hello".toByteArray()))

        val largePayload = "a".repeat(20_000).toByteArray()
        val preview = RuleTraceRecorder.formatInputPreview(largePayload)
        assertTrue(preview.contains("truncated, total=20000 bytes"))
        assertTrue(preview.length < 2200)

        val hugeEvents =
            (1..2000).map { idx ->
                TraceTimelineEvent(
                    atMs = idx.toLong(),
                    stage = "step",
                    status = "ok",
                    detail = "x".repeat(256),
                )
            }
        val detailJson =
            buildDetailJson(
                traceId = "trace-cap-test",
                source = "http_in",
                triggerType = RuleTraceRecord.TRIGGER_LIVE,
                createdAt = 1L,
                elapsedMs = 2L,
                inputSize = 10,
                inputPreview = "hello",
                inputHeaders = emptyMap(),
                rules = emptyList(),
                events = hugeEvents,
            )
        assertTrue(detailJson.length <= 256 * 1024)
        assertTrue(detailJson.contains("\"truncated\":true"))

        assertEquals("sent", DebugApiTraceHandlers.parseStatus("SENT"))
        assertEquals("", DebugApiTraceHandlers.parseStatus(""))
        assertNull(DebugApiTraceHandlers.parseStatus("invalid_status"))
    }
}

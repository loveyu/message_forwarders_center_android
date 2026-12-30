package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.util.LogManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RuleEngineTraceTest {

    @Before
    fun setUp() {
        LogManager.logToStdout = true
    }

    @After
    fun tearDown() {
        LogManager.logToStdout = false
    }

    @Test
    fun `traceMessage reports filter pass, transform output and dryRun output status`() {
        val yaml =
            """
            version: "1.0"
            rules:
              - name: filter_and_format
                from: test_in
                pipeline:
                  - transform:
                      filter: 'data.level == "error"'
                      format: '[{data.level}] {data.msg}'
                    to:
                      - notify_out
            """.trimIndent()

        val engine = RuleEngine(ConfigLoader.loadConfig(yaml))
        try {
            val passMsg =
                InputMessage(
                    source = "test_in",
                    data = """{"level":"error","msg":"disk full"}""".toByteArray(),
                )
            val passTrace = engine.traceMessage(passMsg, dryRun = true)
            assertEquals(1, passTrace.matchedRules.size)
            val step = passTrace.matchedRules.first().steps.first()
            assertFalse(step.skipped)
            assertTrue(step.filter!!.getBoolean("passed"))
            assertEquals("[error] disk full", step.transform!!.getString("outputPreview"))
            assertEquals(1, step.outputs.size)
            assertEquals("not_found", step.outputs.first().status)

            val rejectMsg =
                InputMessage(
                    source = "test_in",
                    data = """{"level":"info","msg":"ok"}""".toByteArray(),
                )
            val rejectTrace = engine.traceMessage(rejectMsg, dryRun = true)
            val rejectStep = rejectTrace.matchedRules.first().steps.first()
            assertTrue(rejectStep.skipped)
            assertFalse(rejectStep.filter!!.getBoolean("passed"))
            assertTrue(rejectStep.outputs.isEmpty())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `traceMessage respects breakOnReject and targetRuleName`() {
        val yaml =
            """
            version: "1.0"
            rules:
              - name: r_break
                from: test_in
                pipeline:
                  - transform:
                      filter: 'data.ok == "yes"'
                      breakOnReject: true
                    to:
                      - out_a
                  - to:
                      - out_b
              - name: r_other
                from: test_in
                pipeline:
                  - to:
                      - out_c
            """.trimIndent()

        val engine = RuleEngine(ConfigLoader.loadConfig(yaml))
        try {
            val msg = InputMessage(source = "test_in", data = """{"ok":"no"}""".toByteArray())
            val trace = engine.traceMessage(msg, dryRun = true, targetRuleName = "r_break")
            assertEquals(1, trace.matchedRules.size)
            assertEquals("r_break", trace.matchedRules.first().ruleName)
            assertEquals(1, trace.matchedRules.first().steps.size)
            assertTrue(trace.matchedRules.first().steps.first().breakTriggered)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `traceMessage skips enrich in dryRun when executeCalls is false`() {
        val yaml =
            """
            version: "1.0"
            rules:
              - name: r_enrich
                from: test_in
                pipeline:
                  - transform:
                      enrich: "gotifyIcon:test_link"
                    to:
                      - out_a
            """.trimIndent()

        val engine = RuleEngine(ConfigLoader.loadConfig(yaml))
        try {
            val msg = InputMessage(source = "test_in", data = """{"appid":5,"message":"hi"}""".toByteArray())
            val trace = engine.traceMessage(msg, dryRun = true, executeCalls = false)
            val step = trace.matchedRules.single().steps.single()
            assertFalse(step.skipped)
            assertFalse(step.enrich!!.getBoolean("applied"))
            assertEquals("dry_run", step.enrich.getString("skippedReason"))
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `traceMessage blocks write side-effect enricher and shell call in dryRun even when executeCalls is true`() {
        val yaml =
            """
            version: "1.0"
            call:
              - name: run_sh
                type: shell
                command: "echo hi"
            rules:
              - name: r_side_effect
                from: test_in
                pipeline:
                  - transform:
                      call:
                        - out: "run_sh()"
                      enrich: "clipboardRelay:quick_actions"
                    to:
                      - out_a
            """.trimIndent()

        val engine = RuleEngine(ConfigLoader.loadConfig(yaml))
        try {
            val msg = InputMessage(source = "test_in", data = """{"type":"image","content":"abc"}""".toByteArray())
            val trace = engine.traceMessage(msg, dryRun = true, executeCalls = true)
            val step = trace.matchedRules.single().steps.single()
            assertFalse(step.call!!.getBoolean("executed"))
            assertEquals("dry_run_shell_blocked", step.call.getString("skippedReason"))
            assertFalse(step.enrich!!.getBoolean("applied"))
            assertEquals("dry_run_side_effect", step.enrich.getString("skippedReason"))
        } finally {
            engine.shutdown()
        }
    }
}

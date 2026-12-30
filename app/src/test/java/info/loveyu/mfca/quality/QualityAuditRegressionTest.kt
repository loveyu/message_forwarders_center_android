package info.loveyu.mfca.quality

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.LinkRole
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.config.models.QueueRefConfig
import info.loveyu.mfca.debug.DebugApiBackupHandlers
import info.loveyu.mfca.debug.DebugApiFileHandlers
import info.loveyu.mfca.link.tcp.SplitProtocol
import info.loveyu.mfca.m2m.traffic.M2mTrafficStatsCollector
import info.loveyu.mfca.output.MultiOutput
import info.loveyu.mfca.output.Output
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.pipeline.core.RuleEngineOutputDispatcher
import info.loveyu.mfca.pipeline.core.isJson
import info.loveyu.mfca.pipeline.core.parseJson
import info.loveyu.mfca.pipeline.expression.ExpressionEngine
import info.loveyu.mfca.pipeline.expression.executeTwoPhaseFilter
import info.loveyu.mfca.pipeline.expression.parseJsonValueOrString
import info.loveyu.mfca.queue.MemoryQueue
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.http.GotifyApiSupport
import info.loveyu.mfca.util.network.NetworkChecker
import info.loveyu.mfca.util.network.NetworkConditionChecker
import java.io.ByteArrayInputStream
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖本次全仓质量审查修复的核心 P0/P1/P2 边界回归用例。 */
class QualityAuditRegressionTest {
    @Test
    fun `split protocol KMP matches overlapping repeating prefix delimiters accurately`() =
        runBlocking {
            val proto = SplitProtocol("aaba".toByteArray())
            val frames = mutableListOf<String>()
            var invalid: String? = null
            val stream = ByteArrayInputStream("xaaabayaaabaz".toByteArray())

            proto.readLoop(
                input = stream,
                maxLength = 1024,
                onMessage = { frames.add(String(it)) },
                onInvalid = { invalid = it },
            )

            assertNull(invalid)
            assertEquals(listOf("xa", "ya"), frames)
        }

    @Test(expected = IllegalArgumentException::class)
    fun `split protocol rejects empty delimiter`() {
        SplitProtocol(ByteArray(0))
    }

    @Test
    fun `strict json prevents lenient org json truncation across rule engine and expressions`() {
        val bracketedText = "[PROD] 告警: 服务异常"
        assertNull(parseJson(bracketedText.toByteArray()))
        assertFalse(isJson(bracketedText.toByteArray()))
        assertTrue(isJson("""{"k": 1}""".toByteArray()))
        assertEquals(bracketedText, parseJsonValueOrString(bracketedText))

        val engine = ExpressionEngine()
        val jsonDecode = engine.builtinFunctions["jsonDecode"]!!
        assertEquals(bracketedText, jsonDecode.invoke(arrayOf(bracketedText)))
        assertEquals(mapOf("k" to 1), jsonDecode.invoke(arrayOf("""{"k":1}""")))
    }

    @Test
    fun `fanOut dispatcher skips unavailable subtargets without invoking send or enqueue`() {
        var skippedSubSent = false
        var availableSubSent = false
        val unavailableSub =
            object : Output {
                override val name = "mqtt_down"
                override val type = OutputType.mqtt
                override val queueRef = QueueRefConfig("missing_queue")

                override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
                    skippedSubSent = true
                    callback?.invoke(true)
                }

                override fun isAvailable(): Boolean = false
            }
        val availableSub =
            object : Output {
                override val name = "mqtt_up"
                override val type = OutputType.mqtt

                override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
                    availableSubSent = true
                    callback?.invoke(true)
                }

                override fun isAvailable(): Boolean = true
            }

        val dispatcher = RuleEngineOutputDispatcher()
        val multi = MultiOutput("multi_mqtt", listOf(unavailableSub, availableSub))
        val outcome =
            dispatcher.dispatchToOutput(
                output = multi,
                outputName = multi.name,
                outData = "hello".toByteArray(),
                outHeaders = emptyMap(),
                ruleName = "r1",
                source = "in1",
                onForwarded = null,
            )

        assertEquals("dispatched", outcome.status)
        assertFalse(skippedSubSent)
        assertTrue(availableSubSent)

        val allDown = MultiOutput("all_down", listOf(unavailableSub))
        val downOutcome =
            dispatcher.dispatchToOutput(
                output = allDown,
                outputName = allDown.name,
                outData = "hello".toByteArray(),
                outHeaders = emptyMap(),
                ruleName = "r1",
                source = "in1",
                onForwarded = null,
            )
        assertEquals("skipped_unavailable", downOutcome.status)
    }

    @Test
    fun `memory queue clear cancels pending delayed items and frees capacity immediately`() =
        runBlocking {
            val queue =
                MemoryQueue(
                    name = "mem_clear_test",
                    config =
                        MemoryQueueConfig(
                            capacity = 1,
                            overflow = OverflowStrategy.dropNew,
                            workers = 1,
                            maxRetry = 1,
                            retryInterval = Duration("1s"),
                        ),
                )
            try {
                val delayed =
                    QueueItem(
                        data = "delayed".toByteArray(),
                        nextAttemptAt = System.currentTimeMillis() + 5_000L,
                    )
                assertTrue(queue.enqueue(delayed))
                assertEquals(1, queue.pendingRetryCount())

                queue.clear()
                delay(50L)

                assertEquals(0, queue.pendingRetryCount())
                assertTrue(queue.enqueue(QueueItem(data = "fresh".toByteArray())))
                assertEquals("fresh", String(queue.dequeue()!!.data))
            } finally {
                queue.stop()
            }
        }

    @Test
    fun `native traffic stats still initialize baseline after onTunEstablished`() {
        val collector = M2mTrafficStatsCollector()
        collector.onTunEstablished("tun0")

        collector.applyNativeTrafficStats(
            upRate = 10L,
            downRate = 20L,
            upTotal = 5_000L,
            downTotal = 9_000L,
            now = 1_000L,
        )
        assertEquals(0L, collector.trafficStats.value?.totalRxBytes)
        assertEquals(0L, collector.trafficStats.value?.totalTxBytes)

        collector.applyNativeTrafficStats(
            upRate = 30L,
            downRate = 40L,
            upTotal = 5_300L,
            downTotal = 9_500L,
            now = 2_000L,
        )
        assertEquals(500L, collector.trafficStats.value?.totalRxBytes)
        assertEquals(300L, collector.trafficStats.value?.totalTxBytes)
    }

    @Test
    fun `backup restore and file handlers block syncthing api key and certs directory`() {
        val root = Files.createTempDirectory("fg_sec_root").toFile()
        try {
            assertNull(
                DebugApiBackupHandlers.resolveSafeRestoreTarget(
                    root,
                    "files/plugins/syncthing/.api_key",
                ),
            )
            assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "certs"))
            assertTrue(DebugApiFileHandlers.isRestrictedFile("data", "certs/client.key"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `sensitive redactor masks camelCase secrets and custom auth headers in yaml`() {
        val yaml =
            """
            apiKey: my-secret-api-key
            accessToken: tok-123456
            privateKey: priv-key-data
            X-Gotify-Key: gotify-secret
            X-Debug-Token: debug-secret
            Proxy-Authorization: Basic dXNlcjpwYXNz
            """.trimIndent()
        val redacted = SensitiveRedactor.redactYamlSecrets(yaml)
        assertFalse(redacted.contains("my-secret-api-key"))
        assertFalse(redacted.contains("tok-123456"))
        assertFalse(redacted.contains("priv-key-data"))
        assertFalse(redacted.contains("gotify-secret"))
        assertFalse(redacted.contains("debug-secret"))
        assertFalse(redacted.contains("dXNlcjpwYXNz"))
    }

    @Test
    fun `gotify token preserves plus and network condition survives unescaped percent`() {
        val (_, token) = GotifyApiSupport.parseRestConfig("wss://gotify.example.com/stream?token=abc+def%2B1")
        assertEquals("abc+def+1", token)

        val snap = NetworkChecker.NetworkSnapshot("wifi", "Hotel 100% Free", "aa:bb:cc:dd:ee:ff", "192.168.1.2")
        val res = NetworkConditionChecker.checkConditionSnapshot(snap, "network=wifi&ssid=Hotel 100% Free")
        assertTrue(res.matched)
    }

    @Test
    fun `link output defaults role to producer and deadLetter schema accepts structured format`() {
        val yaml =
            """
            links:
              - id: l1
                dsn: mqtt://127.0.0.1:1883
            outputs:
              link:
                - name: out1
                  linkId: l1
                  topic: test/topic
            deadLetter:
              enabled: true
              pipeline:
                - transform:
                    format:
                      - target: ${'$'}header.X-Dead
                        value: "1"
                    formatSteps:
                      - target: ${'$'}data
                        value: "{data}"
                  to:
                    - out1
            """.trimIndent()

        val config = ConfigLoader.loadConfig(yaml)
        assertEquals(LinkRole.producer, config.outputs.link.first().role)
        assertNotNull(config.deadLetter.pipeline.first().transform?.formatSteps)
    }
}

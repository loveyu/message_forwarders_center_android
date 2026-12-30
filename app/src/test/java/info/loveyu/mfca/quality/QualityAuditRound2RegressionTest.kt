package info.loveyu.mfca.quality

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OutputFormatStep
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.debug.DebugApiBackupHandlers
import info.loveyu.mfca.debug.hasRedactedUrlPlaceholder
import info.loveyu.mfca.debug.isRedactedUrlEcho
import info.loveyu.mfca.link.DEFAULT_MQTT_MAX_PACKET_BYTES
import info.loveyu.mfca.link.MAX_MQTT_MAX_PACKET_BYTES
import info.loveyu.mfca.link.MIN_MQTT_MAX_PACKET_BYTES
import info.loveyu.mfca.link.resolveMqttMaxPacketBytes
import info.loveyu.mfca.output.clipboard.ClipboardOutput
import info.loveyu.mfca.pipeline.core.RuleEngineCallHandler
import info.loveyu.mfca.pipeline.expression.ExpressionEngine
import info.loveyu.mfca.pipeline.expression.applyFormatSteps
import info.loveyu.mfca.plugin.PluginConfigStore
import info.loveyu.mfca.queue.MemoryQueue
import info.loveyu.mfca.queue.NonRetryableQueueException
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.script.ScriptEngine
import info.loveyu.mfca.script.ScriptExecutionContext
import info.loveyu.mfca.script.ScriptHostApi
import info.loveyu.mfca.service.TickWakeupHelper
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.shell.TermuxCommandExecutor
import info.loveyu.mfca.shell.TermuxPluginConfig
import info.loveyu.mfca.syncthing.SyncthingBackupManager
import info.loveyu.mfca.syncthing.SyncthingRuntimeProbe
import info.loveyu.mfca.util.parseStrictJsonOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖二次横向扩查（#1–#25）核心 P0/P1/P2 修复点的回归测试。 */
class QualityAuditRound2RegressionTest {

    @Test
    fun `isRedactedUrlEcho detects same-host echoes while hasRedactedUrlPlaceholder flags masked foreign urls`() {
        val saved = "https://example.com/config.yaml?token=secret123"
        assertTrue(isRedactedUrlEcho("https://example.com/config.yaml?token=***", saved))
        // 不同主机含脱敏占位符不应误判为已保存 URL 的回传，避免静默下载旧主机配置
        assertFalse(isRedactedUrlEcho("https://other.host/config.yaml?token=***", saved))
        assertTrue(hasRedactedUrlPlaceholder("https://other.host/config.yaml?token=***"))
        assertTrue(hasRedactedUrlPlaceholder("https://***@example.com/config.yaml"))
        assertTrue(hasRedactedUrlPlaceholder("https://user:***@example.com/config.yaml"))
        assertFalse(hasRedactedUrlPlaceholder("https://example.com/config.yaml?token=newSecret456"))
        assertFalse(isRedactedUrlEcho("https://example.com/config.yaml?token=newSecret456", saved))
        assertFalse(isRedactedUrlEcho("https://example.com/public.yaml", "https://example.com/public.yaml"))
        assertFalse(isRedactedUrlEcho("", saved))
    }

    @Test
    fun `applyFormatSteps does not mutate caller-owned initialJson`() {
        val sharedJson = org.json.JSONObject("""{"a":"keep","b":"remove"}""")
        val initialBytes = sharedJson.toString().toByteArray()
        val (outBytes, _) =
            ExpressionEngine().applyFormatSteps(
                steps =
                    listOf(
                        OutputFormatStep(target = "\$data", template = "", raw = mapOf("delete" to "b")),
                        OutputFormatStep(target = "\$data.c", template = "added"),
                    ),
                initialData = initialBytes,
                initialHeaders = emptyMap(),
                initialJson = sharedJson,
            )
        val outJson = org.json.JSONObject(String(outBytes))
        assertEquals("keep", outJson.getString("a"))
        assertFalse(outJson.has("b"))
        assertEquals("added", outJson.getString("c"))
        // 外部传入的共享 JSONObject 保持原样未被串污
        assertEquals("remove", sharedJson.getString("b"))
        assertFalse(sharedJson.has("c"))
    }

    @Test
    fun `resolveMqttMaxPacketBytes defaults to 1MB and clamps out-of-range values`() {
        assertEquals(DEFAULT_MQTT_MAX_PACKET_BYTES, resolveMqttMaxPacketBytes(null))
        assertEquals(MIN_MQTT_MAX_PACKET_BYTES, resolveMqttMaxPacketBytes("128"))
        assertEquals(MAX_MQTT_MAX_PACKET_BYTES, resolveMqttMaxPacketBytes("999999999"))
        assertEquals(2 * 1024 * 1024, resolveMqttMaxPacketBytes((2 * 1024 * 1024).toString()))
    }

    @Test
    fun `parseStrictJsonOrNull scans inner first token without copying and rejects loose strings`() {
        assertNotNull(parseStrictJsonOrNull("  { \n\t \"a\": 1 } "))
        assertNotNull(parseStrictJsonOrNull(" [ \n  1, 2 ] "))
        assertNull(parseStrictJsonOrNull("{ unquoted: 1 }"))
        assertNull(parseStrictJsonOrNull("[WARN] plain text"))
        assertNull(parseStrictJsonOrNull("""{"a":1} trailing"""))
    }

    @Test
    fun `clipboard output limit and termux command builder enforce binder safety and args forwarding`() {
        assertEquals(128 * 1024, ClipboardOutput.MAX_BINDER_CLIP_BYTES)

        val cfg = TermuxPluginConfig(packageName = "com.example.termux")
        val hugeStdin = "A".repeat(TermuxCommandExecutor.MAX_INLINE_STDIN_BYTES + 2048)
        val (_, argsWithEnv) =
            ShellCommandExecutor.buildTermuxCommand(
                cfg,
                ShellExecRequest(
                    command = "/data/data/com.example.termux/files/home/run.sh",
                    args = listOf("--flag", "val"),
                    env = mapOf("K" to "V"),
                    stdin = hugeStdin,
                    runtime = ShellRuntimeType.termux,
                ),
            )
        assertEquals("-c", argsWithEnv[0])
        assertTrue(argsWithEnv[1].contains("\"\$@\""))
        assertTrue(argsWithEnv[1].length < hugeStdin.length)
        assertEquals(listOf("--", "--flag", "val"), argsWithEnv.drop(2))
    }

    @Test
    fun `shell call does not expand untrusted message template into sh command`() {
        val config =
            ConfigLoader.loadConfig(
                """
                call:
                  - name: safeEcho
                    type: shell
                    runtime: local
                    command: printf '%s|%s' '{msg}' "${'$'}1"
                    args: ["{msg}"]
                    response: '{{"data": "{response.stdout}"}'
                """.trimIndent(),
            )
        val handler =
            RuleEngineCallHandler(
                callConfigs = ConcurrentHashMap(config.calls.associateBy { it.name }),
                callHttpClient = OkHttpClient(),
                expressionEngine = ExpressionEngine(),
                context = null,
            )

        val payload = """{"msg":"ok; echo PWNED"}""".toByteArray()
        val (newData, _) =
            handler.executeCallStepsSync(
                callSteps = listOf(mapOf("r" to "safeEcho(data)")),
                data = payload,
                headers = emptyMap(),
                context = emptyMap(),
                ruleName = "test",
            )
        // command 中的 {msg} 保持原样字面量不被展开，动态参数仅安全经 $1 传入
        assertEquals("{msg}|ok; echo PWNED", String(newData, Charsets.UTF_8))

        val env = ShellEnvironmentInspector.buildLocalEnv(context = null, includeDebugToken = false)
        assertFalse(env.containsKey("FG_DEBUG_TOKEN"))
    }

    @Test
    fun `syncthing isFileLockHeld fails closed when file is locked`() {
        val tempFile = Files.createTempFile("fg_lock_test", ".lock").toFile()
        try {
            RandomAccessFile(tempFile, "rw").use { raf ->
                val lock = raf.channel.tryLock()
                assertNotNull(lock)
                try {
                    // 同一进程持有文件锁时触发 OverlappingFileLockException，必须 Fail-Closed 返回 true
                    assertTrue(SyncthingRuntimeProbe.isFileLockHeld(tempFile))
                } finally {
                    lock?.release()
                }
            }
            assertFalse(SyncthingRuntimeProbe.isFileLockHeld(tempFile))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `memory queue ignores NonRetryableQueueException during stop race`() {
        val queue =
            MemoryQueue(
                name = "stop_race_q",
                config =
                    MemoryQueueConfig(
                        capacity = 4,
                        overflow = OverflowStrategy.dropNew,
                        workers = 1,
                        maxRetry = 1,
                        retryInterval = Duration("1s"),
                    ),
            )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        queue.setConsumer { _ ->
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            throw NonRetryableQueueException("Output not found during reload")
        }
        queue.start()
        assertTrue(queue.enqueue(QueueItem(data = "msg".toByteArray())))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        queue.stop()
        release.countDown()
        assertEquals(0, queue.size())
    }

    @Test
    fun `tick wakeup alarm degradation warning distinguishes exact alarm and battery whitelist states`() {
        val bothMissing = TickWakeupHelper.resolveAlarmDegradationWarning(false, false)
        val exactOnlyMissing = TickWakeupHelper.resolveAlarmDegradationWarning(false, true)
        val batteryOnlyMissing = TickWakeupHelper.resolveAlarmDegradationWarning(true, false)
        val ok = TickWakeupHelper.resolveAlarmDegradationWarning(true, true)

        assertTrue(bothMissing!!.contains("精确闹钟未授权") && bothMissing.contains("电池优化白名单"))
        assertTrue(exactOnlyMissing!!.contains("精确闹钟未授权") && !exactOnlyMissing.contains("电池优化白名单"))
        assertTrue(batteryOnlyMissing!!.contains("电池优化白名单"))
        assertNull(ok)
    }

    @Test
    fun `script engine enforces memory limit and host api sanitizes large sensitive logs`() {
        val engine = ScriptEngine()
        val res =
            engine.execute(
                script = "let s = 'x'.repeat(1024); for (let i = 0; i < 20; i++) { s = s + s; } s.length;",
                context = ScriptExecutionContext(scriptName = "oom_guard", timeoutMs = 5_000L),
            )
        assertFalse(res.ok)
        assertNotNull(res.error)

        val hugeSensitive = "Authorization: Bearer super_secret_token_12345 " + "a".repeat(8_000)
        val sanitized = ScriptHostApi.sanitizeLogMessage(hugeSensitive)
        assertFalse(sanitized.contains("super_secret_token_12345"))
        assertTrue(sanitized.length <= ScriptHostApi.MAX_HOST_LOG_CHARS + 32)
    }

    @Test
    fun `plugin config store rejects trailing json garbage and backup handlers block certs`() {
        val root = Files.createTempDirectory("fg_backup_certs").toFile()
        try {
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(root, "files/certs/client.key"))
            assertNull(DebugApiBackupHandlers.resolveSafeRestoreTarget(root, "files/certs"))
        } finally {
            root.deleteRecursively()
        }

        val parsed = PluginConfigStore.normalizeConfigToJson("""{"a":1}""")
        assertEquals("""{"a":1}""", parsed)
        var failed = false
        try {
            PluginConfigStore.normalizeConfigToJson("""{"a":1} trailing_garbage""")
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun `syncthing backup extractor accepts dot-slash prefixed zip entries`() {
        val workDir = Files.createTempDirectory("fg_st_dotslash").toFile()
        try {
            val zipFile = File(workDir, "backup.zip")
            val src = File(workDir, "config.xml").apply { writeText("<configuration/>") }
            ZipFile(zipFile).use { zf ->
                zf.addFile(src, ZipParameters().apply { fileNameInZip = "./config.xml" })
            }
            val staging = File(workDir, "staging").apply { mkdirs() }
            val prefix = staging.canonicalPath + File.separator
            ZipFile(zipFile).use { zf ->
                SyncthingBackupManager.extractEntriesBounded(zf, staging, prefix)
            }
            assertTrue(File(staging, "config.xml").isFile)
        } finally {
            workDir.deleteRecursively()
        }
    }
}

package info.loveyu.mfca.shell

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.CallType
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.output.internal.ShellOutput
import info.loveyu.mfca.pipeline.core.RuleEngineCallHandler
import info.loveyu.mfca.pipeline.expression.ExpressionEngine
import info.loveyu.mfca.queue.QueueItem
import java.util.concurrent.ConcurrentHashMap
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellIntegrationTest {
    @Test
    fun `local shell executes command with stdin and env safely`() {
        val result =
            ShellCommandExecutor.execute(
                context = null,
                request =
                    ShellExecRequest(
                        command = "printf '%s|%s|%s' \"\$FG_CUSTOM\" \"\$1\" \"\$(cat)\"",
                        runtime = ShellRuntimeType.local,
                        args = listOf("arg; echo injected"),
                        stdin = "hello; rm -rf /",
                        env = mapOf("FG_CUSTOM" to "safe'val"),
                    ),
            )

        assertTrue(result.ok)
        assertEquals(0, result.exitCode)
        assertEquals("safe'val|arg; echo injected|hello; rm -rf /", result.stdout)
    }

    @Test
    fun `local shell enforces timeout and kills slow command`() {
        val result =
            ShellCommandExecutor.execute(
                context = null,
                request =
                    ShellExecRequest(
                        command = "sleep 5",
                        runtime = ShellRuntimeType.local,
                        timeoutMs = 500L,
                    ),
            )

        assertFalse(result.ok)
        assertTrue(result.timedOut)
    }

    @Test
    fun `termux command builder escapes quotes and preserves plain paths`() {
        val cfg = TermuxPluginConfig(packageName = "com.example.termux")
        val (plainPath, plainArgs) =
            ShellCommandExecutor.buildTermuxCommand(
                cfg,
                ShellExecRequest(
                    command = "/data/data/com.example.termux/files/home/run.sh",
                    args = listOf("--mode", "fast"),
                    runtime = ShellRuntimeType.termux,
                ),
            )
        assertEquals("/data/data/com.example.termux/files/home/run.sh", plainPath)
        assertEquals(listOf("--mode", "fast"), plainArgs)

        val (shPath, shArgs) =
            ShellCommandExecutor.buildTermuxCommand(
                cfg,
                ShellExecRequest(
                    command = "cat",
                    stdin = "a'b",
                    env = mapOf("FG_DATA" to "x'y", "BAD-KEY" to "ignored"),
                    runtime = ShellRuntimeType.termux,
                ),
            )
        assertEquals("/data/data/com.example.termux/files/usr/bin/sh", shPath)
        assertEquals("-c", shArgs[0])
        assertTrue(shArgs[1].contains("export FG_DATA='x'\"'\"'y'"))
        assertFalse(shArgs[1].contains("BAD-KEY"))
        assertTrue(shArgs[1].contains("printf '%s' 'a'\"'\"'b' | ( cat )"))
    }

    @Test
    fun `yaml config parses shell call and shell internal output`() {
        val config =
            ConfigLoader.loadConfig(
                """
                call:
                  - name: runCheck
                    type: shell
                    runtime: termux
                    command: "python3 -V"
                    args: ["--flag"]
                    workingDir: "/tmp"
                    stdin: "{data}"
                    env:
                      MODE: "prod"
                    timeout: 8s
                    background: false
                outputs:
                  internal:
                    - name: shellOut
                      type: shell
                      options:
                        runtime: local
                        command: "cat"
                        timeout: "5s"
                        passDataAsStdin: true
                """.trimIndent(),
            )

        val call = config.calls.single()
        assertEquals(CallType.shell, call.type)
        assertEquals("termux", call.runtime)
        assertEquals("python3 -V", call.command)
        assertEquals(listOf("--flag"), call.args)
        assertEquals("/tmp", call.workingDir)
        assertEquals("prod", call.env["MODE"])
        assertEquals(8_000L, call.timeout.millis)
        assertFalse(call.background)

        val out = config.outputs.internal.single()
        assertEquals(InternalOutputType.shell, out.type)
        val spec = ShellOutput.parseOptions(out.options)
        assertEquals(ShellRuntimeType.local, spec.runtime)
        assertEquals("cat", spec.command)
        assertEquals(5_000L, spec.timeoutMs)
        assertTrue(spec.passDataAsStdin)

        val env =
            ShellOutput.buildMessageEnv(
                mapOf("CUSTOM" to "1"),
                QueueItem(
                    data = "payload".toByteArray(),
                    headers = mapOf("X-Test-Header" to "abc"),
                    metadata = mapOf("source" to "http_in", "rule" to "r1"),
                ),
            )
        assertEquals("payload", env["FG_DATA"])
        assertEquals("abc", env["FG_HEADER_X_TEST_HEADER"])
        assertEquals("1", env["CUSTOM"])
    }

    @Test
    fun `rule engine call handler executes local shell call and overrides data`() {
        val config =
            ConfigLoader.loadConfig(
                """
                call:
                  - name: upperShell
                    type: shell
                    runtime: local
                    command: "tr 'a-z' 'A-Z'"
                    response: '{{"data": "{response.stdout}"}'
                """.trimIndent(),
            )
        val callMap = ConcurrentHashMap(config.calls.associateBy { it.name })
        val handler =
            RuleEngineCallHandler(
                callConfigs = callMap,
                callHttpClient = OkHttpClient(),
                expressionEngine = ExpressionEngine(),
                context = null,
            )

        val (newData, _) =
            handler.executeCallStepsSync(
                callSteps = listOf(mapOf("res" to "upperShell(data)")),
                data = "hello flowgate".toByteArray(),
                headers = mapOf("content-type" to "text/plain"),
                context = emptyMap(),
                ruleName = "test_rule",
            )

        assertEquals("HELLO FLOWGATE", String(newData, Charsets.UTF_8))
    }

    @Test
    fun `cli plugin config and command manifest parsing work`() {
        val config =
            ConfigLoader.loadConfig(
                """
                plugin:
                  cliCore: "https://example.com/libcli_plugin.so"
                """.trimIndent(),
            )
        assertEquals("https://example.com/libcli_plugin.so", config.plugin.cliCore)

        val cmds =
            CliPluginManager.parseCommandsJson(
                """[{"name":"jq","summary":"JSON"},{"name":"../bad","summary":"blocked"},{"name":"sqlite3","summary":"DB"}]""",
            )
        assertEquals(listOf("jq", "sqlite3"), cmds.map { it.name })
    }
}

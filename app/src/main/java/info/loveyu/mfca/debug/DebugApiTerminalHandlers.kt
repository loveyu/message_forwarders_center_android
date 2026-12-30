package info.loveyu.mfca.debug

import android.content.Context
import android.util.Base64
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.shell.CliPluginManager
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellEnvironmentInspector
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.shell.TerminalSessionManager
import info.loveyu.mfca.shell.TermuxPluginConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API 终端与 Termux/专用包集成处理器。
 *
 * 与手机端 `TerminalActivity` 共享同一套 [TerminalSessionManager] 与 [ShellCommandExecutor]，
 * 支持多端共同观察/操作同一个 PTY 会话。
 */
internal class DebugApiTerminalHandlers(
    private val context: Context,
) {
    companion object {
        private const val MAX_WRITE_INPUT_BYTES = 64 * 1024
        private const val MAX_WRITE_BASE64_CHARS = 90 * 1024
    }
    fun handleGetEnv(): ApiResult {
        return ApiResult.ok(buildEnvJson())
    }

    fun handleUpdateConfig(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val current = TermuxPluginConfig.load(context)
        val updated =
            current.copy(
                defaultRuntime =
                    if (json.has("defaultRuntime")) {
                        ShellRuntimeType.parse(json.optString("defaultRuntime"), current.defaultRuntime)
                    } else {
                        current.defaultRuntime
                    },
                packageName =
                    if (json.has("packageName")) {
                        json.optString("packageName", "").trim().ifEmpty { TermuxPluginConfig.DEFAULT_PACKAGE }
                    } else {
                        current.packageName
                    },
                serviceClass =
                    if (json.has("serviceClass")) {
                        json.optString("serviceClass", "").trim()
                    } else {
                        current.serviceClass
                    },
                runCommandAction =
                    if (json.has("runCommandAction")) {
                        json.optString("runCommandAction", "").trim()
                            .ifEmpty { TermuxPluginConfig.DEFAULT_ACTION }
                    } else {
                        current.runCommandAction
                    },
                permission =
                    if (json.has("permission")) {
                        json.optString("permission", "").trim()
                            .ifEmpty { TermuxPluginConfig.DEFAULT_PERMISSION }
                    } else {
                        current.permission
                    },
                workDir =
                    if (json.has("workDir")) {
                        json.optString("workDir", "").trim()
                    } else {
                        current.workDir
                    },
            )
        TermuxPluginConfig.save(context, updated)
        return ApiResult.ok(buildEnvJson())
    }

    fun handleListSessions(): ApiResult {
        val list = TerminalSessionManager.listSessions()
        return ApiResult.ok(
            JSONObject().apply {
                put("count", list.size)
                put("sessions", JSONArray(list.map { it.toJsonObject() }))
            },
        )
    }

    fun handleCreateSession(body: String): ApiResult {
        val json = if (body.isBlank()) JSONObject() else parseJsonObjectOrNull(body)
            ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val title = json.optString("title", "").trim().takeIf { it.isNotEmpty() }
        val cwd = json.optString("cwd", "").trim().takeIf { it.isNotEmpty() }
        val shell = json.optString("shell", "").trim().takeIf { it.isNotEmpty() }
        val rows = json.optInt("rows", 28)
        val cols = json.optInt("cols", 100)

        return TerminalSessionManager.createSession(context, title, cwd, rows, cols, shell).fold(
            onSuccess = { session -> ApiResult.ok(session.toJsonObject()) },
            onFailure = { err ->
                ApiResult.error(Status.INTERNAL_ERROR, err.message ?: "创建终端会话失败")
            },
        )
    }

    fun handleReadOutput(query: Map<String, String>): ApiResult {
        val id = query["id"]?.trim().orEmpty()
        if (id.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 id")
        }
        val cursor = query["cursor"]?.toLongOrNull() ?: 0L
        val waitMs = (query["waitMs"]?.toLongOrNull() ?: 0L).coerceIn(0L, 12_000L)

        return TerminalSessionManager.readOutput(id, cursor, waitMs).fold(
            onSuccess = { chunk ->
                val dataBase64 =
                    if (chunk.data.isNotEmpty()) {
                        Base64.encodeToString(chunk.data, Base64.NO_WRAP)
                    } else {
                        ""
                    }
                ApiResult.ok(
                    JSONObject().apply {
                        put("id", id)
                        put("dataBase64", dataBase64)
                        put("startOffset", chunk.startOffset)
                        put("nextOffset", chunk.nextOffset)
                        put("truncated", chunk.truncated)
                        put("alive", chunk.alive)
                        if (chunk.exitCode != null) {
                            put("exitCode", chunk.exitCode)
                        } else {
                            put("exitCode", JSONObject.NULL)
                        }
                    },
                )
            },
            onFailure = { err ->
                ApiResult.error(Status.NOT_FOUND, err.message ?: "会话不存在")
            },
        )
    }

    fun handleWriteInput(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val id = json.optString("id", "").trim()
        if (id.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 id")
        }
        val bytes =
            when {
                json.has("dataBase64") && !json.isNull("dataBase64") -> {
                    val b64 = json.optString("dataBase64", "")
                    if (b64.length > MAX_WRITE_BASE64_CHARS) {
                        return ApiResult.error(Status.BAD_REQUEST, "写入内容超过单次 64KB 上限")
                    }
                    try {
                        Base64.decode(b64, Base64.DEFAULT)
                    } catch (_: Exception) {
                        return ApiResult.error(Status.BAD_REQUEST, "无效的 dataBase64")
                    }
                }
                json.has("data") && !json.isNull("data") ->
                    json.optString("data", "").toByteArray(Charsets.UTF_8)
                else -> return ApiResult.error(Status.BAD_REQUEST, "缺少参数 data 或 dataBase64")
            }
        if (bytes.size > MAX_WRITE_INPUT_BYTES) {
            return ApiResult.error(Status.BAD_REQUEST, "写入内容超过单次 64KB 上限")
        }

        return TerminalSessionManager.write(id, bytes).fold(
            onSuccess = { written ->
                ApiResult.ok(
                    JSONObject().apply {
                        put("id", id)
                        put("written", written)
                    },
                )
            },
            onFailure = { err ->
                ApiResult.error(Status.BAD_REQUEST, err.message ?: "写入失败")
            },
        )
    }

    fun handleResizeSession(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val id = json.optString("id", "").trim()
        val rows = json.optInt("rows", -1)
        val cols = json.optInt("cols", -1)
        if (id.isEmpty() || rows <= 0 || cols <= 0) {
            return ApiResult.error(Status.BAD_REQUEST, "需要有效的 id、rows 和 cols")
        }
        return TerminalSessionManager.resize(id, rows, cols).fold(
            onSuccess = { session -> ApiResult.ok(session.toJsonObject()) },
            onFailure = { err ->
                ApiResult.error(Status.BAD_REQUEST, err.message ?: "调整尺寸失败")
            },
        )
    }

    fun handleCloseSession(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val id = json.optString("id", "").trim()
        if (id.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 id")
        }
        val closed = TerminalSessionManager.closeSession(id)
        return ApiResult.ok(
            JSONObject().apply {
                put("id", id)
                put("closed", closed)
            },
        )
    }

    fun handleExecCommand(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val command = json.optString("command", "").trim()
        if (command.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 command")
        }
        val defaultRuntime = TermuxPluginConfig.load(context).defaultRuntime
        val runtime = ShellRuntimeType.parse(json.optString("runtime", ""), defaultRuntime)
        val args = mutableListOf<String>()
        val argsArr = json.optJSONArray("args")
        if (argsArr != null) {
            for (i in 0 until argsArr.length()) {
                args.add(argsArr.optString(i, ""))
            }
        }
        val env = linkedMapOf<String, String>()
        val envObj = json.optJSONObject("env")
        if (envObj != null) {
            val keys = envObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                env[k] = envObj.optString(k, "")
            }
        }
        val stdin = if (json.has("stdin") && !json.isNull("stdin")) json.optString("stdin") else null
        val workingDir = json.optString("workingDir", "").trim().takeIf { it.isNotEmpty() }
        val timeoutMs = json.optLong("timeoutMs", ShellExecRequest.DEFAULT_TIMEOUT_MS)
        val background = json.optBoolean("background", true)

        val result =
            ShellCommandExecutor.execute(
                context,
                ShellExecRequest(
                    command = command,
                    runtime = runtime,
                    args = args,
                    stdin = stdin,
                    env = env,
                    workingDir = workingDir,
                    timeoutMs = timeoutMs,
                    background = background,
                ),
            )
        return ApiResult.ok(result.toJsonObject())
    }

    fun handleInstallCliPlugin(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")
        val source =
            json.optString("source", "").trim().ifEmpty {
                ForwardService.currentConfig?.plugin?.cliCore?.trim().orEmpty()
            }
        if (source.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少参数 source（HTTPS URL 或本地 .so 路径，且主配置未设置 plugin.cliCore）")
        }
        val proxy =
            json.optString("proxy", "").trim().takeIf { it.isNotEmpty() }
                ?: ForwardService.currentConfig?.plugin?.downloadProxy?.trim()?.takeIf { it.isNotEmpty() }
        return CliPluginManager.installAndStart(context, source, proxy).fold(
            onSuccess = { ApiResult.ok(buildEnvJson()) },
            onFailure = { err ->
                ApiResult.error(Status.INTERNAL_ERROR, err.message ?: "安装 CLI 插件失败")
            },
        )
    }

    private fun buildEnvJson(): JSONObject {
        val status = ShellEnvironmentInspector.inspect(context)
        val cliStatus = CliPluginManager.ensureStarted(context)
        val cfg = status.config
        return JSONObject().apply {
            put("localShellPath", status.localShellPath)
            put("localShellAvailable", status.localShellAvailable)
            put("interactiveShellPath", status.interactiveShellPath)
            put("zshAvailable", status.zshAvailable)
            put("ptyAvailable", status.ptyAvailable)
            if (!status.ptyError.isNullOrBlank()) put("ptyError", status.ptyError)
            put("activeSessionCount", TerminalSessionManager.listSessions().count { it.alive })
            put("cliPlugin", cliStatus.toJsonObject())
            put(
                "termux",
                JSONObject().apply {
                    put("defaultRuntime", cfg.defaultRuntime.name)
                    put("packageName", cfg.packageName)
                    put("serviceClass", cfg.serviceClass)
                    put("resolvedServiceClass", cfg.resolvedServiceClass())
                    put("runCommandAction", cfg.runCommandAction)
                    put("permission", cfg.permission)
                    put("workDir", cfg.workDir)
                    put("resolvedWorkDir", cfg.resolvedWorkDir())
                    put("installed", status.termuxInstalled)
                    if (!status.termuxVersionName.isNullOrBlank()) {
                        put("versionName", status.termuxVersionName)
                    }
                    put("permissionGranted", status.termuxPermissionGranted)
                    if (!status.termuxDiagnostic.isNullOrBlank()) {
                        put("diagnostic", status.termuxDiagnostic)
                    }
                },
            )
        }
    }
}

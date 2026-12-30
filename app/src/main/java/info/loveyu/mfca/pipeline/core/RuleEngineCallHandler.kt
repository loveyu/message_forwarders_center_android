package info.loveyu.mfca.pipeline.core

import android.content.Context
import info.loveyu.mfca.config.models.CallConfig
import info.loveyu.mfca.config.models.CallType
import info.loveyu.mfca.output.internal.ShellOutput
import info.loveyu.mfca.pipeline.expression.*
import info.loveyu.mfca.shell.ShellCommandExecutor
import info.loveyu.mfca.shell.ShellExecRequest
import info.loveyu.mfca.shell.ShellRuntimeType
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class RuleEngineCallHandler(
    private val callConfigs: ConcurrentHashMap<String, CallConfig>,
    private val callHttpClient: OkHttpClient,
    private val expressionEngine: ExpressionEngine,
    private val context: Context? = null,
    private val callTag: Any? = null,
) {
    /** 检查 call 步骤列表是否引用了本地 shell 类型调用（用于 dryRun 写副作用隔离）。 */
    fun hasShellCall(callSteps: List<Map<String, String>>): Boolean =
        callSteps.any { step ->
            step.values.any { callExpr ->
                val callName = FUNC_CALL_REGEX.find(callExpr.trim())?.groupValues?.getOrNull(1)
                callName != null && callConfigs[callName]?.type == CallType.shell
            }
        }

    suspend fun executeCallSteps(
        callSteps: List<Map<String, String>>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        ruleName: String
    ): Pair<ByteArray, Map<String, String>> {
        var currentData = data
        var currentHeaders = headers
        val callVars = mutableMapOf<String, Any?>()

        for (step in callSteps) {
            for ((varName, callExpr) in step) {
                try {
                    val result =
                        executeCallExpression(callExpr, currentData, currentHeaders, context, callVars, ruleName)
                    callVars[varName] = result
                    val resultMap = toMap(result)
                    if (resultMap != null) {
                        if (resultMap.containsKey("data")) {
                            currentData = anyValueToString(resultMap["data"]).toByteArray()
                        }
                        if (resultMap.containsKey("headers")) {
                            val newHeaders = resultMap["headers"]
                            if (newHeaders is Map<*, *>) {
                                currentHeaders =
                                    newHeaders.entries
                                        .mapNotNull { e ->
                                            val k = e.key?.toString() ?: return@mapNotNull null
                                            val v = e.value?.toString() ?: return@mapNotNull null
                                            k to v
                                        }
                                        .toMap()
                            }
                        }
                    }
                    LogManager.logDebug("RULE", "Rule [$ruleName] call [$varName = $callExpr] -> OK")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val safeErr = SensitiveRedactor.redactText(e.message ?: e.javaClass.simpleName)
                    LogManager.logWarn("RULE", "Rule [$ruleName] call [$varName = $callExpr] failed: $safeErr")
                    callVars[varName] = null
                }
            }
        }
        return currentData to currentHeaders
    }

    fun executeCallStepsSync(
        callSteps: List<Map<String, String>>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        ruleName: String
    ): Pair<ByteArray, Map<String, String>> {
        var currentData = data
        var currentHeaders = headers
        val callVars = mutableMapOf<String, Any?>()

        for (step in callSteps) {
            for ((varName, callExpr) in step) {
                try {
                    val result =
                        executeCallExpressionSync(callExpr, currentData, currentHeaders, context, callVars, ruleName)
                    callVars[varName] = result
                    val resultMap = toMap(result)
                    if (resultMap != null) {
                        if (resultMap.containsKey("data")) {
                            currentData = anyValueToString(resultMap["data"]).toByteArray()
                        }
                        if (resultMap.containsKey("headers")) {
                            val newHeaders = resultMap["headers"]
                            if (newHeaders is Map<*, *>) {
                                currentHeaders =
                                    newHeaders.entries
                                        .mapNotNull { e ->
                                            val k = e.key?.toString() ?: return@mapNotNull null
                                            val v = e.value?.toString() ?: return@mapNotNull null
                                            k to v
                                        }
                                        .toMap()
                            }
                        }
                    }
                    LogManager.logDebug("RULE", "Rule [$ruleName] call [$varName = $callExpr] -> OK")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val safeErr = SensitiveRedactor.redactText(e.message ?: e.javaClass.simpleName)
                    LogManager.logWarn("RULE", "Rule [$ruleName] call [$varName = $callExpr] failed: $safeErr")
                    callVars[varName] = null
                }
            }
        }
        return currentData to currentHeaders
    }

    private suspend fun executeCallExpression(
        callExpr: String,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>,
        ruleName: String
    ): Any? {
        val match = FUNC_CALL_REGEX.find(callExpr.trim())
            ?: throw IllegalArgumentException("Invalid call expression: $callExpr")
        val callName = match.groupValues[1]
        val argsStr = match.groupValues[2]
        val argNames = parseFunctionArgs(argsStr).map { it.trim() }
        val resolvedArgs = resolveCallArgs(argNames, data, headers, callVars)

        val callConfig = callConfigs[callName]
            ?: throw IllegalArgumentException("Unknown call resource: $callName")

        return withContext(Dispatchers.IO) {
            executeCall(callConfig, resolvedArgs, data, headers, context, callVars, ruleName)
        }
    }

    private fun executeCallExpressionSync(
        callExpr: String,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>,
        ruleName: String
    ): Any? {
        val match = FUNC_CALL_REGEX.find(callExpr.trim())
            ?: throw IllegalArgumentException("Invalid call expression: $callExpr")
        val callName = match.groupValues[1]
        val argsStr = match.groupValues[2]
        val argNames = parseFunctionArgs(argsStr).map { it.trim() }
        val resolvedArgs = resolveCallArgs(argNames, data, headers, callVars)

        val callConfig = callConfigs[callName]
            ?: throw IllegalArgumentException("Unknown call resource: $callName")

        return executeCallSync(callConfig, resolvedArgs, data, headers, context, callVars, ruleName)
    }

    private suspend fun executeCall(
        config: CallConfig,
        args: List<Any?>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>,
        ruleName: String
    ): Any? {
        val maxAttempts = (config.retry?.maxAttempts ?: 1).coerceAtLeast(1)
        var lastException: Exception? = null
        repeat(maxAttempts) { attempt ->
            try {
                return dispatchCall(config, args, data, headers, context, callVars)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = e
                if (attempt < maxAttempts - 1) {
                    val interval = (config.retry?.interval?.millis ?: 1000L).coerceAtLeast(100L)
                    LogManager.logDebug("RULE", "Rule [$ruleName] call [${config.name}] retry ${attempt + 1}/$maxAttempts after ${interval}ms")
                    delay(interval)
                }
            }
        }
        throw lastException ?: IllegalStateException("Call [${config.name}] failed after $maxAttempts attempts")
    }

    private fun executeCallSync(
        config: CallConfig,
        args: List<Any?>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>,
        ruleName: String
    ): Any? {
        val maxAttempts = (config.retry?.maxAttempts ?: 1).coerceAtLeast(1)
        var lastException: Exception? = null
        repeat(maxAttempts) { attempt ->
            try {
                return dispatchCall(config, args, data, headers, context, callVars)
            } catch (e: Exception) {
                lastException = e
                if (attempt < maxAttempts - 1) {
                    val interval = (config.retry?.interval?.millis ?: 1000L).coerceAtLeast(100L)
                    Thread.sleep(interval)
                }
            }
        }
        throw lastException ?: IllegalStateException("Call [${config.name}] failed after $maxAttempts attempts")
    }

    private fun dispatchCall(
        config: CallConfig,
        args: List<Any?>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>,
    ): Any? {
        return when (config.type) {
            CallType.http -> doHttpCall(config, args, data, headers, context, callVars)
            CallType.shell -> doShellCall(config, args, data, headers, context, callVars)
        }
    }

    private fun doShellCall(
        config: CallConfig,
        args: List<Any?>,
        data: ByteArray,
        headers: Map<String, String>,
        ruleContext: Map<String, String>,
        callVars: Map<String, Any?>,
    ): Any? {
        val rawCommand = config.command?.trim().orEmpty()
        if (rawCommand.isEmpty()) {
            throw IllegalArgumentException("Shell call [${config.name}] 缺少 command")
        }
        // command 仅作为静态字面量执行，绝不把不可信消息字段经模板展开拼入 sh -c 防止命令注入；动态参数请走 args / env / stdin
        val evaluatedCommand = rawCommand
        val evaluatedArgs =
            config.args.map { argTpl ->
                expressionEngine.evaluateFormatTemplateWithExtras(
                    argTpl,
                    data,
                    headers,
                    ruleContext,
                    args,
                    callVars,
                )
            }
        val evaluatedStdin =
            if (config.stdin != null) {
                expressionEngine.evaluateFormatTemplateWithExtras(
                    config.stdin,
                    data,
                    headers,
                    ruleContext,
                    args,
                    callVars,
                )
            } else {
                String(data, Charsets.UTF_8)
            }
        val env = linkedMapOf<String, String>()
        val rawText = String(data, Charsets.UTF_8)
        env["FG_DATA"] =
            if (rawText.length > ShellOutput.MAX_ENV_DATA_CHARS) {
                rawText.take(ShellOutput.MAX_ENV_DATA_CHARS)
            } else {
                rawText
            }
        headers.forEach { (k, v) ->
            val normalized = k.uppercase().replace(Regex("[^A-Z0-9_]"), "_").trim('_')
            if (normalized.isNotEmpty()) {
                env["FG_HEADER_$normalized"] =
                    if (v.length > ShellOutput.MAX_ENV_HEADER_CHARS) {
                        v.take(ShellOutput.MAX_ENV_HEADER_CHARS)
                    } else {
                        v
                    }
            }
        }
        config.env.forEach { (k, vTpl) ->
            env[k] =
                expressionEngine.evaluateFormatTemplateWithExtras(
                    vTpl,
                    data,
                    headers,
                    ruleContext,
                    args,
                    callVars,
                )
        }
        val request =
            ShellExecRequest(
                command = evaluatedCommand,
                runtime = ShellRuntimeType.parse(config.runtime),
                args = evaluatedArgs,
                stdin = evaluatedStdin,
                env = env,
                workingDir = config.workingDir,
                timeoutMs = config.timeout.millis,
                background = config.background,
            )
        val result = ShellCommandExecutor.execute(this.context, request)
        if (LogManager.isDebugEnabled()) {
            LogManager.logDebug(
                "RULE",
                "Shell call [${config.name}] (${result.runtime}) exit=${result.exitCode} duration=${result.durationMs}ms",
            )
        }
        if (result.timedOut || result.error != null) {
            throw java.io.IOException(result.error ?: "Shell call [${config.name}] failed")
        }
        val responseJson = result.toJsonObject().toString()
        val responseHeaders =
            mapOf(
                "exit-code" to result.exitCode.toString(),
                "runtime" to result.runtime,
            )
        return evaluateResponseTemplate(
            config.response,
            responseJson,
            responseHeaders,
            result.exitCode,
            data,
            headers,
            ruleContext,
            args,
            callVars,
        )
    }

    private fun doHttpCall(
        config: CallConfig,
        args: List<Any?>,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        callVars: Map<String, Any?>
    ): Any? {
        val timeoutMillis = config.timeout.millis

        val client = callHttpClient.newBuilder()
            .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .build()

        val url = expressionEngine.evaluateFormatTemplateWithExtras(
            config.url, data, headers, context, args, callVars
        )

        val requestHeaders = config.headers.mapValues { (_, v) ->
            expressionEngine.evaluateFormatTemplateWithExtras(v, data, headers, context, args, callVars)
        }

        val bodyStr = if (config.body != null) {
            expressionEngine.evaluateFormatTemplateWithExtras(config.body, data, headers, context, args, callVars)
        } else {
            String(data)
        }
        val contentType =
            requestHeaders.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                ?.value
                ?: "application/octet-stream"
        val mediaType = contentType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val requestBody = bodyStr.toRequestBody(mediaType)

        val method = config.method.uppercase()
        val requestBuilder = Request.Builder().url(url).apply { if (callTag != null) tag(callTag) }
        requestHeaders.forEach { (k, v) -> requestBuilder.header(k, v) }
        requestBuilder.method(method, if (method == "GET" || method == "HEAD") null else requestBody)

        client.newCall(requestBuilder.build()).execute().use { response ->
            val responseCode = response.code
            val maxBodyBytes = 4L * 1024L * 1024L // 4MB 上限防 OOM
            val responseBody =
                response.body?.let { body ->
                    val contentLength = body.contentLength()
                    if (contentLength > maxBodyBytes) {
                        throw java.io.IOException("Call response too large: $contentLength bytes (max $maxBodyBytes)")
                    }
                    val baos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            total += n
                            if (total > maxBodyBytes) {
                                throw java.io.IOException("Call response exceeded $maxBodyBytes bytes")
                            }
                            baos.write(buf, 0, n)
                        }
                    }
                    baos.toByteArray().toString(Charsets.UTF_8)
                } ?: ""
            val responseHeaders =
                response.headers.names().associate { name ->
                    name to (response.headers[name] ?: "")
                }
            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug(
                    "RULE",
                    "Call [${config.name}] ${config.method} ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(url)} -> $responseCode, bodyLen=${responseBody.length}"
                )
            }
            if (responseCode >= 500 || responseCode == 408 || responseCode == 429) {
                throw java.io.IOException("Call [${config.name}] HTTP $responseCode")
            }
            return evaluateResponseTemplate(config.response, responseBody, responseHeaders, responseCode, data, headers, context, args, callVars)
        }
    }

    private fun evaluateResponseTemplate(
        template: String?,
        responseBody: String,
        responseHeaders: Map<String, String>,
        responseCode: Int,
        data: ByteArray,
        headers: Map<String, String>,
        context: Map<String, String>,
        args: List<Any?>,
        callVars: Map<String, Any?>
    ): Any? {
        if (template == null) {
            return tryParseJson(responseBody) ?: responseBody
        }
        val extendedContext =
            context + mapOf(
                "responseCode" to responseCode.toString(),
                "response" to responseBody,
            )
        val extendedCallVars = callVars + mapOf("response" to (tryParseJson(responseBody) ?: responseBody))
        val responseHeaders2 = headers + responseHeaders.mapKeys { "response.${it.key}" }
        return expressionEngine.evaluateFormatTemplateWithExtras(
            template, data, responseHeaders2, extendedContext, args, extendedCallVars
        )?.let { tryParseJson(it) ?: it }
    }
}

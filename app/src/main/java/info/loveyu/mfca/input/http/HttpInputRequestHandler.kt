package info.loveyu.mfca.input.http

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.models.HttpInputParsedConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * HTTP 输入请求体有界读取与插件前后置分发处理。
 */
internal object HttpInputRequestHandler {
    private const val MAX_REQUEST_BODY_BYTES = 4L * 1024L * 1024L // 4MB 上限防 OOM
    // 全局在途请求体总预算 32MB，防止 32 并发 4MB 请求同时打满堆内存 OOM
    private val inFlightBodyBudgetKb = Semaphore(32 * 1024)
    private const val BODY_BUDGET_WAIT_MS = 5_000L

    fun handleRequest(
        session: NanoHTTPD.IHTTPSession,
        uri: String,
        sourceName: String,
        parsedConfig: HttpInputParsedConfig,
        messageListener: ((InputMessage) -> Unit)?,
        pluginDispatcher: InputPluginDispatcher? = null,
    ): NanoHTTPD.Response {
        try {
            val transferEncoding = session.headers["transfer-encoding"]?.lowercase()
            if (transferEncoding?.contains("chunked") == true) {
                return HttpInput.closeResponse(
                    NanoHTTPD.Response.Status.LENGTH_REQUIRED,
                    "Chunked transfer encoding requires Content-Length",
                )
            }
            val rawLength = session.headers["content-length"]
            val contentLength =
                if (rawLength != null) {
                    rawLength.toLongOrNull() ?: return HttpInput.closeResponse(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "Invalid Content-Length",
                    )
                } else {
                    0L
                }
            if (contentLength < 0L) {
                return HttpInput.closeResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid Content-Length")
            }
            if (contentLength > MAX_REQUEST_BODY_BYTES) {
                return HttpInput.closeResponse(
                    NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE,
                    "Payload exceeds $MAX_REQUEST_BODY_BYTES bytes",
                )
            }
            val budgetPermits = if (contentLength > 0L) ((contentLength + 1023L) / 1024L).toInt() else 0
            if (budgetPermits > 0 && !inFlightBodyBudgetKb.tryAcquire(budgetPermits, BODY_BUDGET_WAIT_MS, TimeUnit.MILLISECONDS)) {
                LogManager.logWarn("HTTP", "In-flight body memory budget exhausted for $sourceName (${contentLength}B)")
                return HttpInput.closeResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                    "Server busy: in-flight payload memory limit reached",
                )
            }
            val body: ByteArray =
                try {
                    if (contentLength > 0L) {
                        readExactBody(session.inputStream, contentLength.toInt())
                    } else {
                        ByteArray(0)
                    }
                } finally {
                    if (budgetPermits > 0) {
                        inFlightBodyBudgetKb.release(budgetPermits)
                    }
                }

            val headersMap = mutableMapOf<String, String>()
            session.headers.forEach { (key, value) ->
                headersMap[key] = value
            }
            headersMap["X-Matched-Path"] = uri

            val queryParams = session.parameters
            if (!queryParams.isNullOrEmpty()) {
                session.queryParameterString?.let { queryStr ->
                    headersMap["queryRaw"] = queryStr
                }
                val queryJson = JSONObject()
                queryParams.forEach { (key, values) ->
                    if (!key.isNullOrEmpty()) {
                        queryJson.put(key, values?.lastOrNull() ?: "")
                    }
                }
                headersMap["X-Query-Params"] = queryJson.toString()
            }

            val message =
                InputMessage(
                    source = sourceName,
                    data = body,
                    headers = headersMap,
                )

            // ★ Input front plugin
            val processedMessage =
                if (pluginDispatcher != null) {
                    pluginDispatcher.interceptFront(message)
                } else {
                    message
                }

            if (processedMessage == null) {
                LogManager.logDebug("HTTP", "Message dropped by input plugin for $sourceName path=$uri")
            } else if (messageListener != null) {
                messageListener.invoke(processedMessage)
            } else {
                LogManager.logWarn("HTTP", "No message listener for $sourceName, message dropped (path=$uri)")
            }
            LogManager.logDebug("HTTP", "Message received from $sourceName path=$uri (${body.size} bytes)")

            val defaultResponse =
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    NanoHTTPD.MIME_PLAINTEXT,
                    "OK",
                )

            // ★ Input rear plugin
            val rearResult =
                pluginDispatcher?.interceptRear(
                    sourceName = sourceName,
                    uri = uri,
                    method = session.method.name,
                    statusCode = NanoHTTPD.Response.Status.OK.requestStatus,
                    responseBody = "OK",
                    responseHeaders = emptyMap(),
                )
            if (rearResult != null) {
                val status: NanoHTTPD.Response.IStatus =
                    NanoHTTPD.Response.Status.lookup(rearResult.statusCode)
                        ?: object : NanoHTTPD.Response.IStatus {
                            override fun getDescription(): String = "${rearResult.statusCode}"
                            override fun getRequestStatus(): Int = rearResult.statusCode
                        }
                val resp =
                    NanoHTTPD.newFixedLengthResponse(
                        status,
                        rearResult.responseHeaders["content-type"] ?: NanoHTTPD.MIME_PLAINTEXT,
                        rearResult.responseBody,
                    )
                rearResult.responseHeaders.forEach { (k, v) ->
                    if (!k.equals("content-type", ignoreCase = true)) {
                        resp.addHeader(k, v)
                    }
                }
                return resp
            }
            return defaultResponse
        } catch (e: java.io.EOFException) {
            LogManager.logWarn("HTTP", "Incomplete body from $sourceName: ${e.message}")
            return HttpInput.closeResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Incomplete request body")
        } catch (e: Exception) {
            LogManager.logError("HTTP", "Error processing request from $sourceName: ${e.message}")
            return HttpInput.closeResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Internal Error")
        }
    }

    private fun readExactBody(input: java.io.InputStream, expectedLength: Int): ByteArray {
        val result = ByteArray(expectedLength)
        var offset = 0
        while (offset < expectedLength) {
            val n = input.read(result, offset, expectedLength - offset)
            if (n == -1) {
                throw java.io.EOFException("Unexpected EOF: read $offset of $expectedLength bytes")
            }
            offset += n
        }
        return result
    }
}

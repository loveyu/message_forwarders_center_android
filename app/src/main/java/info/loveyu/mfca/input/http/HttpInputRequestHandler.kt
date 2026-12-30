package info.loveyu.mfca.input.http

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.config.models.HttpInputParsedConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

/**
 * HTTP 输入请求体有界读取与插件前后置分发处理。
 */
internal object HttpInputRequestHandler {
    private const val MAX_REQUEST_BODY_BYTES = 4L * 1024L * 1024L // 4MB 上限防 OOM
    private const val STREAM_BUFFER_BYTES = 8192
    private const val MAX_INITIAL_CAPACITY_BYTES = 65_536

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
            val body: ByteArray =
                if (contentLength > 0L) {
                    readExactBody(session.inputStream, contentLength.toInt())
                } else {
                    ByteArray(0)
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
        val out = java.io.ByteArrayOutputStream(expectedLength.coerceAtMost(MAX_INITIAL_CAPACITY_BYTES))
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = expectedLength
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n == -1) {
                throw java.io.EOFException("Unexpected EOF: read ${expectedLength - remaining} of $expectedLength bytes")
            }
            out.write(buffer, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }
}

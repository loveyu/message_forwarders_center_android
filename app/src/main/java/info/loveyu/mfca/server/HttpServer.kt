package info.loveyu.mfca.server

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.BuildConfig
import info.loveyu.mfca.constants.ApiConstants
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

class HttpServer(
    private val port: Int,
    private val onMessageReceived: (String) -> Unit
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "HttpServer"
        private const val MAX_BODY_BYTES = 4L * 1024L * 1024L
        private const val STREAM_BUFFER_BYTES = 8192
        private const val MAX_INITIAL_CAPACITY_BYTES = 65_536
    }

    @Throws(IOException::class)
    fun startServer() {
        setAsyncRunner(info.loveyu.mfca.util.http.BoundedNanoHttpdRunner("legacy-http-$port"))
        start(SOCKET_READ_TIMEOUT, false)
        LogManager.log(LogLevel.INFO, TAG, "HTTP server started on port $port")
    }

    fun stopServer() {
        stop()
        LogManager.log(LogLevel.INFO, TAG, "HTTP server stopped")
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        return when {
            uri == ApiConstants.ENDPOINT_HEALTH && method == Method.GET -> {
                newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    """{"status":"ok"}"""
                )
            }

            uri == ApiConstants.ENDPOINT_VERSION && method == Method.GET -> {
                newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    """{"version":"${BuildConfig.VERSION_NAME}"}"""
                )
            }

            uri == ApiConstants.ENDPOINT_MESSAGE && method == Method.POST -> {
                handlePostMessage(session)
            }

            else -> {
                errorJsonResponse(Response.Status.NOT_FOUND, "not found")
            }
        }
    }

    private fun handlePostMessage(session: IHTTPSession): Response {
        return try {
            val transferEncoding = session.headers["transfer-encoding"]?.lowercase()
            if (transferEncoding?.contains("chunked") == true) {
                return errorJsonResponse(
                    Response.Status.LENGTH_REQUIRED,
                    "chunked transfer encoding requires Content-Length"
                )
            }
            val rawLength = session.headers["content-length"]
            val contentLength =
                if (rawLength != null) {
                    rawLength.toLongOrNull() ?: return errorJsonResponse(
                        Response.Status.BAD_REQUEST,
                        "invalid content-length"
                    )
                } else {
                    0L
                }
            if (contentLength < 0L) {
                return errorJsonResponse(Response.Status.BAD_REQUEST, "invalid content-length")
            }
            if (contentLength > MAX_BODY_BYTES) {
                return errorJsonResponse(Response.Status.PAYLOAD_TOO_LARGE, "payload too large")
            }
            if (contentLength == 0L) {
                return errorJsonResponse(Response.Status.BAD_REQUEST, "empty body")
            }

            val body = String(readExactBody(session.inputStream, contentLength.toInt()), Charsets.UTF_8)
            if (body.isEmpty()) {
                errorJsonResponse(Response.Status.BAD_REQUEST, "empty body")
            } else {
                onMessageReceived(body)
                LogManager.log(LogLevel.DEBUG, TAG, "Received message: ${body.take(200)}")
                newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    """{"status":"received"}"""
                )
            }
        } catch (e: EOFException) {
            LogManager.log(LogLevel.WARN, TAG, "Incomplete POST body: ${e.message}")
            errorJsonResponse(Response.Status.BAD_REQUEST, "incomplete request body")
        } catch (e: Exception) {
            LogManager.log(LogLevel.ERROR, TAG, "Error handling POST message", e)
            errorJsonResponse(Response.Status.INTERNAL_ERROR, e.message ?: "internal error")
        }
    }

    private fun errorJsonResponse(status: Response.IStatus, error: String): Response {
        val json = JSONObject().put("error", error).toString()
        return newFixedLengthResponse(status, "application/json", json).apply {
            addHeader("Connection", "close")
        }
    }

    private fun readExactBody(input: InputStream, expectedLength: Int): ByteArray {
        val out = ByteArrayOutputStream(expectedLength.coerceAtMost(MAX_INITIAL_CAPACITY_BYTES))
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = expectedLength
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n == -1) {
                throw EOFException("Unexpected EOF: read ${expectedLength - remaining} of $expectedLength bytes")
            }
            out.write(buffer, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }
}

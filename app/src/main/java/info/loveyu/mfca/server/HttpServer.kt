package info.loveyu.mfca.server

import fi.iki.elonen.NanoHTTPD
import info.loveyu.mfca.BuildConfig
import info.loveyu.mfca.constants.ApiConstants
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager
import java.io.IOException

class HttpServer(
    private val port: Int,
    private val onMessageReceived: (String) -> Unit
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "HttpServer"
        private const val MAX_BODY_BYTES = 4L * 1024L * 1024L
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
                newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", """{"error":"not found"}""")
            }
        }
    }

    private fun handlePostMessage(session: IHTTPSession): Response {
        return try {
            val contentLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
            if (contentLength > MAX_BODY_BYTES) {
                return newFixedLengthResponse(
                    Response.Status.PAYLOAD_TOO_LARGE,
                    "application/json",
                    """{"error":"payload too large"}"""
                )
            }
            val files = HashMap<String, String>()
            session.parseBody(files)
            val body = files["postData"] ?: ""

            if (body.isEmpty()) {
                newFixedLengthResponse(
                    Response.Status.BAD_REQUEST,
                    "application/json",
                    """{"error":"empty body"}"""
                )
            } else {
                onMessageReceived(body)
                LogManager.log(LogLevel.DEBUG, TAG, "Received message: ${body.take(200)}")
                newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    """{"status":"received"}"""
                )
            }
        } catch (e: Exception) {
            LogManager.log(LogLevel.ERROR, TAG, "Error handling POST message", e)
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "application/json",
                """{"error":"${e.message}"}"""
            )
        }
    }
}

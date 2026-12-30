package info.loveyu.mfca.output

import info.loveyu.mfca.config.models.HttpOutputConfig
import info.loveyu.mfca.output.http.HttpOutput
import info.loveyu.mfca.queue.QueueItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpOutputTest {

    @Test
    fun `prepareRequest filters out non-configured headers`() {
        val output =
            HttpOutput(
                name = "gps_logger_output",
                config = HttpOutputConfig(name = "gps_logger_output", url = "https://example.com")
            )

        val prepared =
            output.prepareRequest(
                QueueItem(
                    data = "payload".toByteArray(),
                    headers =
                        linkedMapOf(
                            "content-type" to "application/json",
                            "Content-Length" to "999",
                            "remote-addr" to "127.0.0.1",
                            "X-Matched-Path" to "/api",
                            "X-Trace-Id" to "trace-1"
                        )
                )
            )

        assertEquals("POST", prepared.method)
        assertEquals("payload", String(prepared.body))
        // content-type extracted separately
        assertEquals("application/json", prepared.contentType)
        assertNull(prepared.headers["content-type"])
        // content-length stripped
        assertFalse(prepared.headers.containsKey("Content-Length"))
        // unconfigured input headers must be filtered out
        assertFalse(prepared.headers.containsKey("remote-addr"))
        assertFalse(prepared.headers.containsKey("X-Matched-Path"))
        assertFalse(prepared.headers.containsKey("X-Trace-Id"))
    }

    @Test
    fun `prepareRequest forwards headers declared in output config`() {
        val output =
            HttpOutput(
                name = "out",
                config =
                    HttpOutputConfig(
                        name = "out",
                        url = "https://example.com",
                        headers = mapOf("X-Token" to "secret", "X-Source" to "{source}")
                    )
            )

        // item.headers would contain formatted values after applyOutputFormat
        val prepared =
            output.prepareRequest(
                QueueItem(
                    data = "body".toByteArray(),
                    headers =
                        linkedMapOf(
                            "content-type" to "text/plain",
                            "remote-addr" to "10.0.0.1",
                            "X-Token" to "secret",         // set by format step
                            "X-Source" to "mqtt_in"        // set by format step
                        )
                )
            )

        assertEquals("text/plain", prepared.contentType)
        assertEquals("secret", prepared.headers["X-Token"])
        assertEquals("mqtt_in", prepared.headers["X-Source"])
        // unconfigured headers still filtered
        assertFalse(prepared.headers.containsKey("remote-addr"))
    }

    @Test
    fun `prepareRequest defaults content-type when absent`() {
        val output =
            HttpOutput(
                name = "out",
                config = HttpOutputConfig(name = "out", url = "https://example.com")
            )
        val prepared =
            output.prepareRequest(QueueItem(data = byteArrayOf(), headers = emptyMap()))

        assertEquals("application/octet-stream", prepared.contentType)
        assertTrue(prepared.headers.isEmpty())
    }

    @Test
    fun `prepareRequest renders url template from json data`() {
        val output =
            HttpOutput(
                name = "tower_out",
                config =
                    HttpOutputConfig(
                        name = "tower_out",
                        url = "https://t2.example.com/api/tower?device={data.device}",
                    ),
            )
        val prepared =
            output.prepareRequest(
                QueueItem(data = """{"device":"xiaomi-k50","tower":"nr:1"}""".toByteArray()),
            )
        assertEquals("https://t2.example.com/api/tower?device=xiaomi-k50", prepared.url)
    }

    @Test
    fun `verifyResponseSuccess evaluates successExpr against response json`() {
        val output =
            HttpOutput(
                name = "t2_out",
                config =
                    HttpOutputConfig(
                        name = "t2_out",
                        url = "https://t2.example.com/api",
                        successExpr = "data.code == 0",
                    ),
            )
        assertTrue(output.verifyResponseSuccess("data.code == 0", """{"code":0,"msg":"ok"}""".toByteArray()))
        assertFalse(output.verifyResponseSuccess("data.code == 0", """{"code":500,"msg":"err"}""".toByteArray()))
    }

    @Test
    fun `isRetryableHttpStatus rejects deterministic 4xx and retries 408 429 5xx`() {
        assertFalse(HttpOutput.isRetryableHttpStatus(400))
        assertFalse(HttpOutput.isRetryableHttpStatus(401))
        assertFalse(HttpOutput.isRetryableHttpStatus(403))
        assertFalse(HttpOutput.isRetryableHttpStatus(404))
        assertFalse(HttpOutput.isRetryableHttpStatus(422))

        assertTrue(HttpOutput.isRetryableHttpStatus(408))
        assertTrue(HttpOutput.isRetryableHttpStatus(429))
        assertTrue(HttpOutput.isRetryableHttpStatus(500))
        assertTrue(HttpOutput.isRetryableHttpStatus(502))
        assertTrue(HttpOutput.isRetryableHttpStatus(503))
    }

    @Test
    fun `formatHttpError includes normalized truncated response preview`() {
        assertEquals("HTTP 403", HttpOutput.formatHttpError(403, "   \n  "))
        assertEquals(
            "HTTP 403: access denied by waf",
            HttpOutput.formatHttpError(403, "  access\n  denied\tby waf  "),
        )
        val longBody = "x".repeat(260)
        val formatted = HttpOutput.formatHttpError(500, longBody)
        assertEquals("HTTP 500: " + "x".repeat(200), formatted)
    }

    @Test
    fun `isRetryableException classifies deterministic errors and computeRetryDelayMs bounds backoff`() {
        assertFalse(HttpOutput.isRetryableException(IllegalArgumentException("bad url")))
        assertFalse(HttpOutput.isRetryableException(java.net.MalformedURLException("bad")))
        assertFalse(HttpOutput.isRetryableException(javax.net.ssl.SSLPeerUnverifiedException("cert")))
        assertTrue(HttpOutput.isRetryableException(java.net.SocketTimeoutException("timeout")))

        assertEquals(1_000L, HttpOutput.computeRetryDelayMs(1_000L, 1))
        assertEquals(2_000L, HttpOutput.computeRetryDelayMs(1_000L, 2))
        assertEquals(4_000L, HttpOutput.computeRetryDelayMs(1_000L, 3))
        assertEquals(8_000L, HttpOutput.computeRetryDelayMs(1_000L, 4))
        assertEquals(8_000L, HttpOutput.computeRetryDelayMs(1_000L, 10))
        assertEquals(30_000L, HttpOutput.computeRetryDelayMs(10_000L, 4))
    }

    @Test
    fun `SystemCallContactHelper shutdown must not shut down shared HttpOutput dispatcher`() {
        val helper = info.loveyu.mfca.input.system.SystemCallContactHelper(android.content.ContextWrapper(null))
        helper.shutdown()
        val sharedClient = HttpOutput.newSharedClientBuilder().build()
        assertFalse(
            "热重载调用 SystemCallContactHelper.shutdown() 不得销毁全局共享 OkHttp Dispatcher",
            sharedClient.dispatcher.executorService.isShutdown,
        )
    }
}

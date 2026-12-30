package info.loveyu.mfca.input

import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.input.http.HttpInput
import info.loveyu.mfca.input.http.HttpVirtualInput
import info.loveyu.mfca.input.http.SharedHttpInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpInputTest {
    @Test
    fun `shared http prefers explicit path before catch all`() {
        val sharedInput = SharedHttpInput(LinkConfig(id = "http_server", dsn = "http://0.0.0.0:31774"))
        val catchAll = HttpVirtualInput(HttpInputConfig(name = "automate_notify", dsn = "?bearerToken=mcft-ABC"))
        val exactPath = HttpVirtualInput(
            HttpInputConfig(
                name = "fcitx5_clipboard",
                dsn = "?queryTokenKey=apikey&queryTokenValue=ABC&methods=POST",
                paths = listOf("/fcitx5/clipboard")
            )
        )

        sharedInput.addVirtualInput(catchAll)
        sharedInput.addVirtualInput(exactPath)

        val matches = sharedInput.findMatchingVirtualInputs("/fcitx5/clipboard")

        assertEquals(listOf(exactPath), matches)
    }

    @Test
    fun `shared http falls back to catch all when no explicit path matches`() {
        val sharedInput = SharedHttpInput(LinkConfig(id = "http_server", dsn = "http://0.0.0.0:31774"))
        val catchAll = HttpVirtualInput(HttpInputConfig(name = "automate_notify", dsn = "?bearerToken=mcft-ABC"))
        val exactPath = HttpVirtualInput(
            HttpInputConfig(
                name = "phone_notify",
                dsn = "?bearerToken=mcft-ABC",
                paths = listOf("/phone/notify")
            )
        )

        sharedInput.addVirtualInput(catchAll)
        sharedInput.addVirtualInput(exactPath)

        val matches = sharedInput.findMatchingVirtualInputs("/another/path")

        assertEquals(listOf(catchAll), matches)
    }

    @Test
    fun `query parameters are matched exactly`() {
        val queryParams = HttpInput.parseQueryParameters("apikey=ABC123&other=value")

        assertTrue(queryParams["apikey"] == "ABC123")
        assertFalse(queryParams["apikey"] == "ABC")
    }

    @Test
    fun `handleRequest rejects oversized payload with 413 and reads chunked stream completely`() {
        val parsed = info.loveyu.mfca.config.models.HttpInputParsedConfig(listen = "127.0.0.1", port = 8080)
        val oversizedSession =
            fakeSession(
                headers = mapOf("content-length" to "104857600"),
                stream = java.io.ByteArrayInputStream(ByteArray(0)),
            )
        val oversizedResp = HttpInput.handleRequest(oversizedSession, "/hook", "in1", parsed, null)
        assertEquals(fi.iki.elonen.NanoHTTPD.Response.Status.PAYLOAD_TOO_LARGE, oversizedResp.status)
        assertEquals("close", oversizedResp.getHeader("Connection"))

        // 模拟每次只返回 3 字节的 TCP 分片输入流，确保循环读满完整请求体
        val fullPayload = "hello-fragmented-tcp-payload-1234567890".toByteArray(Charsets.UTF_8)
        val fragmentedStream =
            object : java.io.InputStream() {
                private var pos = 0

                override fun read(): Int = if (pos < fullPayload.size) fullPayload[pos++].toInt() and 0xFF else -1

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= fullPayload.size) return -1
                    val chunk = minOf(len, 3, fullPayload.size - pos)
                    System.arraycopy(fullPayload, pos, b, off, chunk)
                    pos += chunk
                    return chunk
                }
            }
        var received: ByteArray? = null
        val okSession =
            fakeSession(
                headers = mapOf("content-length" to fullPayload.size.toString()),
                stream = fragmentedStream,
            )
        val okResp = HttpInput.handleRequest(okSession, "/hook", "in1", parsed, { msg -> received = msg.data })
        assertEquals(fi.iki.elonen.NanoHTTPD.Response.Status.OK, okResp.status)
        assertEquals(String(fullPayload), String(received!!))
    }

    @Test
    fun `handleRequest rejects premature EOF with 400 and Connection close`() {
        val parsed = info.loveyu.mfca.config.models.HttpInputParsedConfig(listen = "127.0.0.1", port = 8080)
        var delivered = false
        val truncatedSession =
            fakeSession(
                headers = mapOf("content-length" to "32"),
                stream = java.io.ByteArrayInputStream("short".toByteArray(Charsets.UTF_8)),
            )
        val resp = HttpInput.handleRequest(truncatedSession, "/hook", "in1", parsed, { delivered = true })
        assertEquals(fi.iki.elonen.NanoHTTPD.Response.Status.BAD_REQUEST, resp.status)
        assertEquals("close", resp.getHeader("Connection"))
        assertFalse(delivered)
    }

    @Test
    fun `virtual input with invalid DSN fails closed with 503`() {
        val virtualInput =
            HttpVirtualInput(
                HttpInputConfig(
                    name = "broken_auth",
                    dsn = "ftp://invalid?bearerToken=secret",
                    paths = listOf("/hook"),
                ),
            )
        var delivered = false
        virtualInput.setOnMessageListener { delivered = true }

        assertTrue(virtualInput.hasFatalError())
        assertFalse(virtualInput.isRunning())
        val resp =
            virtualInput.matchAndHandle(
                fakeSession(
                    headers = emptyMap(),
                    stream = java.io.ByteArrayInputStream(ByteArray(0)),
                ),
            )
        assertEquals(fi.iki.elonen.NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, resp?.status)
        assertEquals("close", resp?.getHeader("Connection"))
        assertFalse(delivered)
    }

    private fun fakeSession(
        headers: Map<String, String>,
        stream: java.io.InputStream,
    ): fi.iki.elonen.NanoHTTPD.IHTTPSession =
        object : fi.iki.elonen.NanoHTTPD.IHTTPSession {
            override fun execute() = Unit

            override fun getCookies(): fi.iki.elonen.NanoHTTPD.CookieHandler? = null

            override fun getHeaders(): Map<String, String> = headers

            override fun getInputStream(): java.io.InputStream = stream

            override fun getMethod(): fi.iki.elonen.NanoHTTPD.Method = fi.iki.elonen.NanoHTTPD.Method.POST

            @Deprecated("Deprecated in NanoHTTPD")
            override fun getParms(): Map<String, String> = emptyMap()

            override fun getParameters(): Map<String, List<String>> = emptyMap()

            override fun getQueryParameterString(): String? = null

            override fun getUri(): String = "/hook"

            override fun parseBody(files: MutableMap<String, String>?) = Unit

            override fun getRemoteIpAddress(): String = "127.0.0.1"

            override fun getRemoteHostName(): String = "localhost"
        }
}

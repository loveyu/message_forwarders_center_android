package info.loveyu.mfca.tools

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetProxyAndDnsTest {

    @Test
    fun directModeBuildsClientWithExplicitNoProxy() {
        val client = NetProxyResolver.buildOkHttpClient(proxy = null)
        assertEquals(Proxy.NO_PROXY, client.proxy)
    }

    @Test
    fun socks5RejectsOversizedCredentialsAndHost() {
        val longStr = "a".repeat(256)

        val badUserProxy = ResolvedProxy("socks5", "127.0.0.1", 1080, username = longStr, password = "ok")
        assertThrowsIOException {
            NetProxyResolver.connectTcp("example.com", 80, badUserProxy, 1_000)
        }

        val badPassProxy = ResolvedProxy("socks5", "127.0.0.1", 1080, username = "ok", password = longStr)
        assertThrowsIOException {
            NetProxyResolver.connectTcp("example.com", 80, badPassProxy, 1_000)
        }

        val okProxy = ResolvedProxy("socks5", "127.0.0.1", 1080, username = "u", password = "p")
        assertThrowsIOException {
            NetProxyResolver.connectTcp(longStr, 80, okProxy, 1_000)
        }
    }

    @Test
    fun socks5AtypDomainEofThrowsEofException() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val serverThread =
                Thread {
                    runCatching {
                        server.accept().use { client ->
                            val inp = DataInputStream(client.getInputStream())
                            val out = client.getOutputStream()
                            // 完整读取客户端问候 [0x05, 0x01, 0x00]
                            val greeting = ByteArray(3)
                            inp.readFully(greeting)
                            out.write(byteArrayOf(0x05, 0x00))
                            out.flush()
                            // 完整读取目标连接请求（5B 头 + 11B 域名 + 2B 端口），避免关闭时残留未读字节触发 TCP RST
                            val reqHeader = ByteArray(5)
                            inp.readFully(reqHeader)
                            val domainLen = reqHeader[4].toInt() and 0xFF
                            val reqTail = ByteArray(domainLen + 2)
                            inp.readFully(reqTail)
                            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x03))
                            out.flush()
                            client.shutdownOutput()
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }

            var caught: Throwable? = null
            try {
                NetProxyResolver.connectTcp(
                    host = "example.com",
                    port = 80,
                    proxy = ResolvedProxy("socks5", "127.0.0.1", server.localPort),
                    timeoutMs = 3_000,
                )
            } catch (t: Throwable) {
                caught = t
            }
            serverThread.join(2_000)
            assertTrue("Expected EOFException, got $caught", caught is EOFException)
        }
    }

    @Test
    fun socks5AuthSocketCloseInterruptsInFlightConnect() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val accepted = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val serverThread =
                Thread {
                    runCatching {
                        server.accept().use {
                            accepted.countDown()
                            releaseServer.await(5, TimeUnit.SECONDS)
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }

            val client =
                NetProxyResolver.buildOkHttpClient(
                    proxy = ResolvedProxy("socks5", "127.0.0.1", server.localPort, username = "u", password = "p"),
                    timeoutMs = 10_000L,
                )
            val sock = client.socketFactory.createSocket()
            val connectError = AtomicReference<Throwable?>()
            val done = CountDownLatch(1)
            Thread {
                try {
                    sock.connect(InetSocketAddress.createUnresolved("example.com", 80), 10_000)
                } catch (t: Throwable) {
                    connectError.set(t)
                } finally {
                    done.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }

            try {
                assertTrue(accepted.await(2, TimeUnit.SECONDS))
                sock.close()
                assertTrue("Expected close() to unblock in-flight SOCKS5 connect", done.await(2, TimeUnit.SECONDS))
                assertTrue(connectError.get() is IOException)
                assertTrue(sock.isClosed)
            } finally {
                releaseServer.countDown()
                serverThread.join(2_000)
            }
        }
    }

    @Test
    fun dnsParseResponseHandlesTruncatedRdataWithoutCrashing() {
        val fullPacket = buildSingleAResponse(txId = 0x1234, ipBytes = byteArrayOf(1, 2, 3, 4))
        // 截断最后 2 字节，使 rdLength=4 超出包尾
        val truncatedPacket = fullPacket.copyOf(fullPacket.size - 2)

        val (status, records) = NetDnsTool.parseDnsResponse(truncatedPacket, expectedTxId = 0x1234)
        assertEquals("NOERROR", status)
        assertTrue(records.isEmpty())
    }

    @Test
    fun dnsParseResponseAndQueryUdpValidateTxId() {
        val validPacket = buildSingleAResponse(txId = 0x1234, ipBytes = byteArrayOf(1, 2, 3, 4))
        val (status, records) = NetDnsTool.parseDnsResponse(validPacket, expectedTxId = 0x1234)
        assertEquals("NOERROR", status)
        assertEquals(1, records.size)
        assertEquals("1.2.3.4", records.first().data)

        assertThrowsIOException {
            NetDnsTool.parseDnsResponse(validPacket, expectedTxId = 0x5678)
        }

        // 通过本地 UDP mock 验证 queryUdp 对不匹配 txId 返回失败
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { mockServer ->
            mockServer.soTimeout = 3_000
            val serverThread =
                Thread {
                    runCatching {
                        val buf = ByteArray(512)
                        val req = DatagramPacket(buf, buf.size)
                        mockServer.receive(req)
                        val reqTxId = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                        val wrongTxId = reqTxId xor 0xFFFF
                        val resp = buildSingleAResponse(txId = wrongTxId, ipBytes = byteArrayOf(1, 2, 3, 4))
                        mockServer.send(DatagramPacket(resp, resp.size, req.address, req.port))
                    }
                }.apply {
                    isDaemon = true
                    start()
                }

            val result =
                NetDnsTool.query(
                    domain = "example.com",
                    recordType = "A",
                    mode = DnsQueryMode.UDP,
                    server = "127.0.0.1:${mockServer.localPort}",
                    proxyConfig = NetProxyConfig(),
                    timeoutMs = 2_000,
                )
            serverThread.join(2_000)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
        }
    }

    private fun buildSingleAResponse(txId: Int, ipBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: txId, flags=0x8180, QDCOUNT=1, ANCOUNT=1, NSCOUNT=0, ARCOUNT=0
        out.write((txId shr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x81)
        out.write(0x80)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x01)
        repeat(4) { out.write(0x00) }
        // Question: example.com, QTYPE=A(1), QCLASS=IN(1)
        out.write(7)
        out.write("example".toByteArray(Charsets.US_ASCII))
        out.write(3)
        out.write("com".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x01)
        // Answer: pointer 0xC00C, TYPE=A(1), CLASS=IN(1), TTL=60, RDLENGTH=4, RDATA
        out.write(0xC0)
        out.write(0x0C)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x3C)
        out.write(0x00)
        out.write(0x04)
        out.write(ipBytes)
        return out.toByteArray()
    }

    private fun assertThrowsIOException(block: () -> Unit) {
        var caught: Throwable? = null
        try {
            block()
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("Expected IOException, got $caught", caught is IOException)
    }
}

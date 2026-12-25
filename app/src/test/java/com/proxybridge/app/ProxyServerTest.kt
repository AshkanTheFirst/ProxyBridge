package com.proxybridge.app

import com.proxybridge.app.proxy.HttpProxyServer
import com.proxybridge.app.proxy.ProxyStats
import com.proxybridge.app.proxy.Socks5ProxyServer
import com.proxybridge.app.proxy.UpstreamConfig
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class ProxyServerTest {

    private lateinit var stats: ProxyStats
    private lateinit var httpProxy: HttpProxyServer
    private lateinit var socksProxy: Socks5ProxyServer
    private lateinit var echoServer: ServerSocket
    private lateinit var mockHttpServer: ServerSocket
    private val serverPool = Executors.newCachedThreadPool()

    @Volatile
    private var running = true

    @Before
    fun setUp() {
        running = true
        stats = ProxyStats()
        httpProxy = HttpProxyServer(
            port = 0,
            pacHostProvider = { "192.168.43.1" },
            stats = stats,
            bindAddress = "127.0.0.1"
        )
        socksProxy = Socks5ProxyServer(
            port = 0,
            stats = stats,
            bindAddress = "127.0.0.1"
        )
        httpProxy.start()
        socksProxy.start()

        echoServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverPool.execute {
            while (running) {
                try {
                    val s = echoServer.accept()
                    serverPool.execute {
                        s.use { sock ->
                            val input = sock.getInputStream()
                            val output = sock.getOutputStream()
                            val buf = ByteArray(1024)
                            while (true) {
                                val r = input.read(buf)
                                if (r == -1) break
                                output.write(buf, 0, r)
                                output.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        mockHttpServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverPool.execute {
            while (running) {
                try {
                    val s = mockHttpServer.accept()
                    serverPool.execute {
                        s.use { sock ->
                            val input = sock.getInputStream()
                            val output = sock.getOutputStream()
                            readUntilDoubleCrlf(input)
                            val body = "HELLO_FROM_UPSTREAM".toByteArray(StandardCharsets.UTF_8)
                            val resp = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            output.write(resp.toByteArray(StandardCharsets.ISO_8859_1))
                            output.write(body)
                            output.flush()
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    @After
    fun tearDown() {
        running = false
        httpProxy.stop()
        socksProxy.stop()
        try { echoServer.close() } catch (_: Exception) {}
        try { mockHttpServer.close() } catch (_: Exception) {}
        serverPool.shutdownNow()
    }

    @Test
    fun pacEndpointReturnsValidAutoconfig() {
        Socket("127.0.0.1", httpProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            out.write("GET /proxy.pac HTTP/1.1\r\nHost: 192.168.43.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()

            val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            assertTrue("Expected 200 OK, got: $response", response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("application/x-ns-proxy-autoconfig"))
            assertTrue(response.contains("FindProxyForURL"))
            assertTrue(response.contains("PROXY 192.168.43.1:${httpProxy.actualPort}; DIRECT"))
        }
    }

    @Test
    fun statusPageReturnsHtml() {
        Socket("127.0.0.1", httpProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            out.write("GET / HTTP/1.1\r\nHost: 192.168.43.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()

            val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("text/html"))
            assertTrue(response.contains("ProxyBridge"))
        }
    }

    @Test
    fun plainHttpForwardingRelaysResponse() {
        val targetUrl = "http://127.0.0.1:${mockHttpServer.localPort}/test"
        Socket("127.0.0.1", httpProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            out.write(
                "GET $targetUrl HTTP/1.1\r\nHost: 127.0.0.1:${mockHttpServer.localPort}\r\nProxy-Connection: keep-alive\r\n\r\n"
                    .toByteArray()
            )
            out.flush()

            val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            assertTrue("Expected 200 OK, got: $response", response.startsWith("HTTP/1.1 200 OK"))
            assertTrue("Expected body, got: $response", response.endsWith("HELLO_FROM_UPSTREAM"))
        }
    }

    @Test
    fun httpsConnectTunnelRelaysBidirectionalData() {
        Socket("127.0.0.1", httpProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            val connectReq = "CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${echoServer.localPort}\r\n\r\n"
            out.write(connectReq.toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()

            val header = readUntilDoubleCrlf(input)
            assertTrue("Expected 200 Connection Established, got: $header", header.startsWith("HTTP/1.1 200 Connection Established"))

            val payload = "TLS_TUNNEL_PING_12345".toByteArray(StandardCharsets.UTF_8)
            out.write(payload)
            out.flush()

            val echoed = ByteArray(payload.size)
            DataInputStream(input).readFully(echoed)
            assertArrayEquals(payload, echoed)
        }
    }

    @Test
    fun socks5ConnectIpv4RelaysBidirectionalData() {
        Socket("127.0.0.1", socksProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())

            // Greeting: VER=5, NMETHODS=1, METHOD=0 (no auth)
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()

            val greetingReply = ByteArray(2)
            input.readFully(greetingReply)
            assertArrayEquals(byteArrayOf(0x05, 0x00), greetingReply)

            // CONNECT 127.0.0.1:<echoPort>
            val port = echoServer.localPort
            out.write(
                byteArrayOf(
                    0x05, 0x01, 0x00, 0x01,
                    127, 0, 0, 1,
                    ((port shr 8) and 0xFF).toByte(),
                    (port and 0xFF).toByte()
                )
            )
            out.flush()

            val reqReply = ByteArray(10)
            input.readFully(reqReply)
            assertEquals(0x05.toByte(), reqReply[0])
            assertEquals(0x00.toByte(), reqReply[1])

            val payload = "SOCKS5_IPV4_OK".toByteArray(StandardCharsets.UTF_8)
            out.write(payload)
            out.flush()

            val echoed = ByteArray(payload.size)
            input.readFully(echoed)
            assertArrayEquals(payload, echoed)
        }
    }

    @Test
    fun socks5ConnectDomainRelaysBidirectionalData() {
        Socket("127.0.0.1", socksProxy.actualPort).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())

            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greetingReply = ByteArray(2)
            input.readFully(greetingReply)
            assertArrayEquals(byteArrayOf(0x05, 0x00), greetingReply)

            val domainBytes = "localhost".toByteArray(StandardCharsets.UTF_8)
            val port = echoServer.localPort
            val req = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x05, 0x01, 0x00, 0x03, domainBytes.size.toByte()))
                write(domainBytes)
                write(byteArrayOf(((port shr 8) and 0xFF).toByte(), (port and 0xFF).toByte()))
            }.toByteArray()
            out.write(req)
            out.flush()

            val reqReply = ByteArray(10)
            input.readFully(reqReply)
            assertEquals(0x05.toByte(), reqReply[0])
            assertEquals(0x00.toByte(), reqReply[1])

            val payload = "SOCKS5_DOMAIN_OK".toByteArray(StandardCharsets.UTF_8)
            out.write(payload)
            out.flush()

            val echoed = ByteArray(payload.size)
            input.readFully(echoed)
            assertArrayEquals(payload, echoed)
        }
    }

    @Test
    fun httpProxyBridgesHttpAndConnectThroughUpstreamSocks5() {
        val bridgeStats = ProxyStats()
        val bridgeProxy = HttpProxyServer(
            port = 0,
            pacHostProvider = { "192.168.43.1" },
            stats = bridgeStats,
            bindAddress = "127.0.0.1",
            upstreamConfig = UpstreamConfig(
                enabled = true,
                host = "127.0.0.1",
                port = socksProxy.actualPort
            )
        )
        bridgeProxy.start()
        try {
            // 1. Plain HTTP forwarding via upstream SOCKS5
            val targetUrl = "http://127.0.0.1:${mockHttpServer.localPort}/bridged"
            Socket("127.0.0.1", bridgeProxy.actualPort).use { socket ->
                socket.soTimeout = 5000
                val out = socket.getOutputStream()
                out.write("GET $targetUrl HTTP/1.1\r\nHost: 127.0.0.1:${mockHttpServer.localPort}\r\n\r\n".toByteArray())
                out.flush()

                val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue("Expected 200 OK, got: $response", response.startsWith("HTTP/1.1 200 OK"))
                assertTrue("Expected body, got: $response", response.endsWith("HELLO_FROM_UPSTREAM"))
            }

            // 2. HTTPS CONNECT tunnel via upstream SOCKS5
            Socket("127.0.0.1", bridgeProxy.actualPort).use { socket ->
                socket.soTimeout = 5000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()

                out.write("CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${echoServer.localPort}\r\n\r\n".toByteArray())
                out.flush()

                val header = readUntilDoubleCrlf(input)
                assertTrue("Expected 200 Connection Established, got: $header", header.startsWith("HTTP/1.1 200 Connection Established"))

                val payload = "UPSTREAM_BRIDGE_TLS_OK".toByteArray(StandardCharsets.UTF_8)
                out.write(payload)
                out.flush()

                val echoed = ByteArray(payload.size)
                DataInputStream(input).readFully(echoed)
                assertArrayEquals(payload, echoed)
            }
        } finally {
            bridgeProxy.stop()
        }
    }

    private fun readUntilDoubleCrlf(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toString(StandardCharsets.ISO_8859_1.name())
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1.name())
    }
}

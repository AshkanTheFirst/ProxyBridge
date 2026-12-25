package com.proxybridge.app.proxy

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Socks5ProxyServer(
    private val port: Int,
    private val stats: ProxyStats,
    private val bindAddress: String = "0.0.0.0",
    private val upstreamConfig: UpstreamConfig = UpstreamConfig(),
    private val onLog: ((String) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null

    @Volatile
    var actualPort: Int = port
        private set

    fun isRunning(): Boolean = running.get()

    @Throws(IOException::class)
    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), 128)
            serverSocket = socket
            actualPort = socket.localPort

            val pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "ProxyBridge-SOCKS5-Worker").apply { isDaemon = true }
            }
            executor = pool

            acceptThread = Thread({
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleClient(client, pool) }
                    } catch (_: IOException) {
                        if (running.get()) {
                            // Continue accepting unless closed.
                        }
                    }
                }
            }, "ProxyBridge-SOCKS5-Accept").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            closeServer()
            throw e
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeServer()
        executor?.shutdownNow()
        executor = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun closeServer() {
        try {
            serverSocket?.close()
        } catch (_: IOException) {
            // Ignore.
        }
        serverSocket = null
    }

    private fun handleClient(client: Socket, pool: ExecutorService) {
        stats.totalConnections.incrementAndGet()
        stats.activeConnections.incrementAndGet()
        var remote: Socket? = null
        try {
            client.soTimeout = 30_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()

            // 1. Greeting: VER (0x05), NMETHODS, METHODS[]
            val ver = input.readUnsignedByte()
            if (ver != 0x05) return
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)

            if (!methods.contains(0x00.toByte())) {
                output.write(byteArrayOf(0x05, 0xFF.toByte()))
                output.flush()
                return
            }
            // No authentication required.
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            // 2. Request: VER (0x05), CMD, RSV, ATYP, DST.ADDR, DST.PORT
            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()

            if (reqVer != 0x05) {
                sendReply(output, 0x01)
                return
            }
            if (cmd != 0x01) {
                // Only CONNECT supported.
                sendReply(output, 0x07)
                return
            }

            val targetHost = when (atyp) {
                0x01 -> {
                    val addr = ByteArray(4)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                0x03 -> {
                    val len = input.readUnsignedByte()
                    val domain = ByteArray(len)
                    input.readFully(domain)
                    String(domain, StandardCharsets.UTF_8)
                }
                0x04 -> {
                    val addr = ByteArray(16)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                else -> {
                    sendReply(output, 0x08) // Address type not supported.
                    return
                }
            }
            val targetPort = input.readUnsignedShort()

            // 3. Connect upstream (either directly or bridged via local VPN SOCKS5 port).
            remote = try {
                UpstreamConnector.connect(targetHost, targetPort, upstreamConfig, CONNECT_TIMEOUT_MS)
            } catch (e: UnknownHostException) {
                onLog?.invoke("SOCKS5 DNS fail $targetHost:$targetPort: ${e.message}")
                sendReply(output, 0x04) // Host unreachable.
                return
            } catch (e: NoRouteToHostException) {
                onLog?.invoke("SOCKS5 route fail $targetHost:$targetPort: ${e.message}")
                sendReply(output, 0x04)
                return
            } catch (e: ConnectException) {
                onLog?.invoke("SOCKS5 refused $targetHost:$targetPort: ${e.message}")
                sendReply(output, 0x05) // Connection refused.
                return
            } catch (e: IOException) {
                onLog?.invoke("SOCKS5 connect fail $targetHost:$targetPort: ${e.message}")
                sendReply(output, 0x01) // General failure.
                return
            }

            onLog?.invoke("SOCKS5 CONNECT $targetHost:$targetPort (upstream=${upstreamConfig.enabled})")

            val boundBytes = remote.localAddress?.address
            val boundPort = remote.localPort
            if (boundBytes != null && boundBytes.size == 4) {
                sendReply(output, 0x00, boundBytes, boundPort)
            } else {
                sendReply(output, 0x00, byteArrayOf(0, 0, 0, 0), boundPort)
            }

            // 4. Relay TCP bytes bidirectionally.
            StreamRelay.relay(client, remote, pool, stats)
        } catch (_: EOFException) {
            // Client disconnected during handshake.
        } catch (_: IOException) {
            // Ignore network errors.
        } finally {
            StreamRelay.closeQuietly(remote)
            StreamRelay.closeQuietly(client)
            stats.activeConnections.decrementAndGet()
        }
    }

    private fun sendReply(
        output: OutputStream,
        rep: Int,
        boundIpv4: ByteArray = byteArrayOf(0, 0, 0, 0),
        boundPort: Int = 0
    ) {
        val reply = ByteArray(10)
        reply[0] = 0x05
        reply[1] = rep.toByte()
        reply[2] = 0x00
        reply[3] = 0x01 // IPv4
        System.arraycopy(boundIpv4, 0, reply, 4, 4)
        reply[8] = ((boundPort shr 8) and 0xFF).toByte()
        reply[9] = (boundPort and 0xFF).toByte()
        output.write(reply)
        output.flush()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
    }
}

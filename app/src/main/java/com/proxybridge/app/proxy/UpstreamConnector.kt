package com.proxybridge.app.proxy

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

data class UpstreamConfig(
    val enabled: Boolean = false,
    val host: String = "127.0.0.1",
    val port: Int = 10810
)

data class DetectedVpnPort(
    val port: Int,
    val label: String
)

object UpstreamConnector {
    private val KNOWN_VPN_PORTS = listOf(
        10810 to "Arman VPN / Xray",
        10808 to "v2rayNG",
        10809 to "v2rayNG Mixed",
        2334 to "Hiddify",
        12334 to "Hiddify Mixed",
        2080 to "NekoBox",
        7890 to "Clash",
        10800 to "Local SOCKS5"
    )

    @Throws(IOException::class)
    fun connect(
        targetHost: String,
        targetPort: Int,
        upstream: UpstreamConfig,
        timeoutMs: Int = 15_000
    ): Socket {
        if (!upstream.enabled) {
            return Socket().apply {
                connect(InetSocketAddress(targetHost, targetPort), timeoutMs)
            }
        }

        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(upstream.host, upstream.port), timeoutMs)
            socket.soTimeout = timeoutMs
            performSocks5Connect(socket, targetHost, targetPort)
            return socket
        } catch (e: IOException) {
            StreamRelay.closeQuietly(socket)
            throw e
        } catch (e: Exception) {
            StreamRelay.closeQuietly(socket)
            throw IOException("Upstream SOCKS5 error: ${e.message}", e)
        }
    }

    @Throws(IOException::class)
    private fun performSocks5Connect(socket: Socket, targetHost: String, targetPort: Int) {
        val output = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        // 1. Greeting: VER=0x05, NMETHODS=1, METHOD=0x00 (No auth)
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()

        val ver = input.readUnsignedByte()
        val method = input.readUnsignedByte()
        if (ver != 0x05 || method != 0x00) {
            throw IOException("Upstream SOCKS5 greeting rejected: ver=$ver method=$method")
        }

        // 2. Request: VER=0x05, CMD=0x01 (CONNECT), RSV=0x00, ATYP=0x03 (DOMAINNAME)
        val hostBytes = targetHost.toByteArray(StandardCharsets.UTF_8)
        if (hostBytes.size > 255) {
            throw IOException("Target hostname too long for SOCKS5: $targetHost")
        }
        val req = ByteArray(7 + hostBytes.size)
        req[0] = 0x05
        req[1] = 0x01
        req[2] = 0x00
        req[3] = 0x03
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = ((targetPort shr 8) and 0xFF).toByte()
        req[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
        output.write(req)
        output.flush()

        // 3. Reply: VER, REP, RSV, ATYP, BND.ADDR, BND.PORT
        val replyVer = input.readUnsignedByte()
        val rep = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val atyp = input.readUnsignedByte()

        if (replyVer != 0x05) {
            throw IOException("Invalid SOCKS5 reply version: $replyVer")
        }
        if (rep != 0x00) {
            throw IOException("Upstream SOCKS5 CONNECT failed with code 0x${rep.toString(16)}")
        }

        val addrLen = when (atyp) {
            0x01 -> 4
            0x03 -> input.readUnsignedByte()
            0x04 -> 16
            else -> throw IOException("Unsupported SOCKS5 reply ATYP: $atyp")
        }
        val discard = ByteArray(addrLen + 2)
        input.readFully(discard)
    }

    fun scanLocalVpnPorts(excludePorts: Set<Int> = emptySet()): List<DetectedVpnPort> {
        val found = mutableListOf<DetectedVpnPort>()
        for ((port, label) in KNOWN_VPN_PORTS) {
            if (port in excludePorts) continue
            if (isSocks5PortOpen("127.0.0.1", port)) {
                found.add(DetectedVpnPort(port, label))
            }
        }
        return found
    }

    private fun isSocks5PortOpen(host: String, port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 200)
                socket.soTimeout = 250
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val reply = ByteArray(2)
                val first = input.read()
                val second = input.read()
                first == 0x05 && second == 0x00
            }
        } catch (_: Exception) {
            false
        }
    }
}

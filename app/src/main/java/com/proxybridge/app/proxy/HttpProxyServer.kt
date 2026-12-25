package com.proxybridge.app.proxy

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HttpProxyServer(
    private val port: Int,
    private val pacHostProvider: () -> String,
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
                Thread(runnable, "ProxyBridge-HTTP-Worker").apply { isDaemon = true }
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
            }, "ProxyBridge-HTTP-Accept").apply {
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
            val input = client.getInputStream()
            val output = client.getOutputStream()

            val headerData = readHttpHeader(input) ?: return
            val headerText = String(headerData.headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val requestParts = lines[0].trim().split(" ")
            if (requestParts.size < 2) {
                sendSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request")
                return
            }

            val method = requestParts[0].uppercase(Locale.US)
            val target = requestParts[1]
            val version = if (requestParts.size >= 3) requestParts[2] else "HTTP/1.1"
            val headers = lines.drop(1).filter { it.isNotEmpty() }

            if (method == "CONNECT") {
                remote = handleConnect(target, client, output, pool, headerData.trailingBytes)
            } else if (target.startsWith("/")) {
                handleLocalEndpoint(target, output)
            } else {
                remote = handleHttpForward(method, target, version, headers, headerData.trailingBytes, client, output, pool)
            }
        } catch (_: Exception) {
            // Ignore malformed or reset client connections.
        } finally {
            StreamRelay.closeQuietly(remote)
            StreamRelay.closeQuietly(client)
            stats.activeConnections.decrementAndGet()
        }
    }

    private fun handleConnect(
        target: String,
        client: Socket,
        output: OutputStream,
        pool: ExecutorService,
        trailingBytes: ByteArray
    ): Socket? {
        val hostPort = parseHostPort(target, 443)
        if (hostPort == null) {
            sendSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid CONNECT target")
            return null
        }

        val remote = try {
            UpstreamConnector.connect(hostPort.first, hostPort.second, upstreamConfig, CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            onLog?.invoke("HTTP CONNECT fail ${hostPort.first}:${hostPort.second}: ${e.message}")
            sendSimpleResponse(
                output,
                502,
                "Bad Gateway",
                "text/plain; charset=utf-8",
                "Failed to connect to ${hostPort.first}:${hostPort.second}"
            )
            return null
        }

        onLog?.invoke("HTTP CONNECT ${hostPort.first}:${hostPort.second} (upstream=${upstreamConfig.enabled})")

        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()

        if (trailingBytes.isNotEmpty()) {
            val remoteOut = remote.getOutputStream()
            remoteOut.write(trailingBytes)
            remoteOut.flush()
        }

        StreamRelay.relay(client, remote, pool, stats, trailingBytes.size.toLong())
        return remote
    }

    private fun handleLocalEndpoint(path: String, output: OutputStream) {
        val cleanPath = path.substringBefore('?').lowercase(Locale.US)
        val hostIp = pacHostProvider().ifBlank { "192.168.43.1" }
        val pacUrl = "http://$hostIp:$actualPort/proxy.pac"

        when (cleanPath) {
            "/proxy.pac", "/wpad.dat" -> {
                val pacScript = buildPacScript(hostIp, actualPort)
                sendSimpleResponse(
                    output = output,
                    statusCode = 200,
                    reason = "OK",
                    contentType = "application/x-ns-proxy-autoconfig",
                    body = pacScript,
                    extraHeaders = listOf("Cache-Control: no-cache, no-store, must-revalidate")
                )
            }
            "/", "/index.html", "/status" -> {
                val html = buildStatusHtml(hostIp, actualPort, pacUrl)
                sendSimpleResponse(
                    output = output,
                    statusCode = 200,
                    reason = "OK",
                    contentType = "text/html; charset=utf-8",
                    body = html
                )
            }
            else -> {
                sendSimpleResponse(
                    output = output,
                    statusCode = 404,
                    reason = "Not Found",
                    contentType = "text/plain; charset=utf-8",
                    body = "ProxyBridge: endpoint not found. Use /proxy.pac or /"
                )
            }
        }
    }

    private fun handleHttpForward(
        method: String,
        target: String,
        version: String,
        headers: List<String>,
        trailingBytes: ByteArray,
        client: Socket,
        output: OutputStream,
        pool: ExecutorService
    ): Socket? {
        val uri = try {
            URI(target)
        } catch (_: Exception) {
            sendSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid URL")
            return null
        }

        val host = uri.host
        if (host.isNullOrBlank()) {
            sendSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Missing host")
            return null
        }
        val targetPort = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
        val rawPath = buildString {
            val path = uri.rawPath
            append(if (path.isNullOrEmpty()) "/" else path)
            val query = uri.rawQuery
            if (!query.isNullOrEmpty()) {
                append('?').append(query)
            }
        }

        val remote = try {
            UpstreamConnector.connect(host, targetPort, upstreamConfig, CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            onLog?.invoke("HTTP forward fail $host:$targetPort: ${e.message}")
            sendSimpleResponse(
                output,
                502,
                "Bad Gateway",
                "text/plain; charset=utf-8",
                "Failed to connect to $host:$targetPort"
            )
            return null
        }

        onLog?.invoke("HTTP $method $host:$targetPort (upstream=${upstreamConfig.enabled})")

        val forwardBuilder = StringBuilder()
        val outgoingVersion = if (version.startsWith("HTTP/1.")) version else "HTTP/1.1"
        forwardBuilder.append("$method $rawPath $outgoingVersion\r\n")

        var hasHost = false
        for (line in headers) {
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val name = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            val lower = name.lowercase(Locale.US)
            if (lower == "proxy-connection" || lower == "connection" || lower == "keep-alive") {
                continue
            }
            if (lower == "host") {
                hasHost = true
            }
            forwardBuilder.append("$name: $value\r\n")
        }

        if (!hasHost) {
            val hostHeader = if (targetPort == 80) host else "$host:$targetPort"
            forwardBuilder.append("Host: $hostHeader\r\n")
        }
        forwardBuilder.append("Connection: close\r\n\r\n")

        val headerBytes = forwardBuilder.toString().toByteArray(StandardCharsets.ISO_8859_1)
        val remoteOut = remote.getOutputStream()
        remoteOut.write(headerBytes)
        if (trailingBytes.isNotEmpty()) {
            remoteOut.write(trailingBytes)
        }
        remoteOut.flush()

        StreamRelay.relay(client, remote, pool, stats, (headerBytes.size + trailingBytes.size).toLong())
        return remote
    }

    private fun buildPacScript(hostIp: String, httpPort: Int): String {
        return """
            function FindProxyForURL(url, host) {
                if (isPlainHostName(host) ||
                    host === "localhost" ||
                    shExpMatch(host, "*.local") ||
                    isInNet(host, "10.0.0.0", "255.0.0.0") ||
                    isInNet(host, "127.0.0.0", "255.0.0.0") ||
                    isInNet(host, "172.16.0.0", "255.240.0.0") ||
                    isInNet(host, "192.168.0.0", "255.255.0.0")) {
                    return "DIRECT";
                }
                return "PROXY $hostIp:$httpPort; DIRECT";
            }
        """.trimIndent() + "\n"
    }

    private fun buildStatusHtml(hostIp: String, httpPort: Int, pacUrl: String): String {
        return """
            <!DOCTYPE html>
            <html lang="fa" dir="rtl">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>ProxyBridge</title>
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .card { max-width: 480px; margin: 0 auto; background: #1e293b; border-radius: 16px; padding: 20px; border: 1px solid #334155; }
                h1 { margin: 0 0 8px; font-size: 22px; color: #38bdf8; }
                .ok { display: inline-block; padding: 4px 10px; border-radius: 999px; background: #065f46; color: #a7f3d0; font-size: 13px; margin-bottom: 16px; }
                .row { background: #0f172a; padding: 10px 12px; border-radius: 10px; margin: 8px 0; direction: ltr; font-family: monospace; word-break: break-all; }
                .label { font-size: 13px; color: #94a3b8; margin-top: 12px; }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>ProxyBridge</h1>
                <div class="ok">اتصال به سرور پروکسی برقرار است ✓</div>
                <div class="label">آدرس پروکسی دستی (HTTP/HTTPS):</div>
                <div class="row">$hostIp:$httpPort</div>
                <div class="label">آدرس تنظیم خودکار آیفون (PAC):</div>
                <div class="row">$pacUrl</div>
                <p style="font-size:13px;color:#cbd5e1;line-height:1.7;">
                  در آیفون: Settings → Wi-Fi → (i) → Configure Proxy → Automatic و لینک PAC بالا را وارد کنید.
                </p>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun sendSimpleResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: List<String> = emptyList()
    ) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            for (h in extraHeaders) {
                append(h).append("\r\n")
            }
            append("\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)
        output.write(headers)
        output.write(bodyBytes)
        output.flush()
    }

    private data class HeaderReadResult(
        val headerBytes: ByteArray,
        val trailingBytes: ByteArray
    )

    private fun readHttpHeader(input: InputStream): HeaderReadResult? {
        val buffer = ByteArray(4096)
        val collected = ByteArrayOutputStream()
        while (collected.size() < MAX_HEADER_BYTES) {
            val read = input.read(buffer)
            if (read == -1) break
            collected.write(buffer, 0, read)
            val allBytes = collected.toByteArray()
            val endIndex = findHeaderEnd(allBytes)
            if (endIndex >= 0) {
                val headerBytes = allBytes.copyOfRange(0, endIndex)
                val bodyStart = endIndex + 4
                val trailingBytes = if (bodyStart < allBytes.size) {
                    allBytes.copyOfRange(bodyStart, allBytes.size)
                } else {
                    ByteArray(0)
                }
                return HeaderReadResult(headerBytes, trailingBytes)
            }
        }
        return null
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun parseHostPort(target: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket <= 1) return null
            val host = trimmed.substring(1, closeBracket)
            val port = if (closeBracket + 1 < trimmed.length && trimmed[closeBracket + 1] == ':') {
                trimmed.substring(closeBracket + 2).toIntOrNull() ?: return null
            } else {
                defaultPort
            }
            return host to port
        }
        val colonIdx = trimmed.lastIndexOf(':')
        return if (colonIdx > 0) {
            val host = trimmed.substring(0, colonIdx)
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            host to port
        } else {
            trimmed to defaultPort
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_BYTES = 64 * 1024
    }
}

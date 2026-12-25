package com.proxybridge.app.proxy

import java.io.IOException
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong

object StreamRelay {
    private const val BUFFER_SIZE = 16 * 1024
    private const val SO_TIMEOUT_MS = 120_000

    fun configureSocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = SO_TIMEOUT_MS
        } catch (_: Exception) {
            // Best-effort tuning.
        }
    }

    fun relay(
        client: Socket,
        remote: Socket,
        executor: ExecutorService,
        stats: ProxyStats,
        initialBytesFromClient: Long = 0L
    ) {
        configureSocket(client)
        configureSocket(remote)
        if (initialBytesFromClient > 0L) {
            stats.bytesSent.addAndGet(initialBytesFromClient)
        }

        val downstreamFuture = executor.submit {
            pump(remote, client, stats.bytesReceived)
        }
        try {
            pump(client, remote, stats.bytesSent)
        } finally {
            try {
                downstreamFuture.get()
            } catch (_: Exception) {
                // Connection closed or executor shutting down.
            }
            closeQuietly(client)
            closeQuietly(remote)
        }
    }

    private fun pump(source: Socket, target: Socket, counter: AtomicLong) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            val input = source.getInputStream()
            val output = target.getOutputStream()
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
                counter.addAndGet(read.toLong())
            }
            try {
                target.shutdownOutput()
            } catch (_: IOException) {
                // Already closed.
            }
        } catch (_: IOException) {
            // Normal teardown on reset/timeout/close.
        }
    }

    fun closeQuietly(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: IOException) {
            // Ignore.
        }
    }
}

package com.mwalczak.player.cast

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Serves recordings to the TV on the local network: `GET /recording/<token>.ts` (or .mp4), with byte
 * ranges so the TV can seek. Only files shared with [share] are served, under a random token.
 * Kept free of Android types so it is unit-testable.
 */
class RecordingFileServer {
    private val shared = ConcurrentHashMap<String, File>()
    @Volatile private var socket: ServerSocket? = null

    /** The port it listens on (0 when not running). */
    val port: Int get() = socket?.localPort ?: 0

    /** Serves [file] (starting the server if needed); returns its path. */
    @Synchronized
    fun share(file: File): String {
        if (socket == null) {
            val server = ServerSocket(0)
            socket = server
            Thread({ accept(server) }, "recording-server").apply { isDaemon = true }.start()
        }
        val path = "/recording/${UUID.randomUUID()}.${file.extension.ifBlank { "ts" }}"
        shared[path] = file
        return path
    }

    /** Stops serving everything. */
    @Synchronized
    fun stop() {
        shared.clear()
        runCatching { socket?.close() }
        socket = null
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: SocketException) {
                break
            } catch (e: IOException) {
                continue
            }
            // The player opens a few connections at once (seeking), each on its own.
            Thread({ client.use(::respond) }, "recording-client").apply { isDaemon = true }.start()
        }
    }

    private fun respond(client: Socket) {
        runCatching {
            client.soTimeout = 30_000
            val request = MiniHttp.readRequest(client.getInputStream())
            val out = client.getOutputStream()
            val file = shared[request.path]
            if (file == null || !file.exists() || (request.method != "GET" && request.method != "HEAD")) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            // A recording still going on grows: what's there now.
            val length = file.length()
            val range = MiniHttp.parseRange(request.headers["range"], length)
            val first = range?.first ?: 0
            val last = range?.last ?: (length - 1)
            val count = (last - first + 1).coerceAtLeast(0)
            val head = buildString {
                append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append(if (file.name.endsWith(".mp4", ignoreCase = true)) "Content-Type: video/mp4\r\n" else "Content-Type: video/mp2t\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $count\r\n")
                if (range != null) append("Content-Range: bytes $first-$last/$length\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (request.method == "GET") copy(file, first, count, out)
            out.flush()
        }
    }

    private fun copy(file: File, from: Long, count: Long, out: OutputStream) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(from)
            val buffer = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buffer, 0, n)
                left -= n
            }
        }
    }
}

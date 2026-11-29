package com.mwalczak.player.cast

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Just enough HTTP/1.1 for the phone -> TV remote: one request per connection,
 * a Content-Length body, JSON responses. Kept free of Android types so it is unit-testable.
 */
object MiniHttp {

    /** [headers] have lower-case names. */
    data class Request(val method: String, val path: String, val body: String, val headers: Map<String, String> = emptyMap())

    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    fun readRequest(input: InputStream): Request {
        val requestLine = readLine(input) ?: throw IOException("empty request")
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IOException("bad request line")
        var contentLength = 0
        var headerBytes = 0
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) throw IOException("headers too large")
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
            }
        }
        if (contentLength !in 0..MAX_BODY_BYTES) throw IOException("body too large")
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) throw IOException("truncated body")
            read += n
        }
        return Request(parts[0].uppercase(), parts[1].substringBefore('?'), String(body, Charsets.UTF_8), headers)
    }

    fun writeJson(output: OutputStream, code: Int, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    /**
     * The bytes a `Range: bytes=…` header asks for in a file of [length] bytes ("0-499", "500-",
     * "-500"); null for the whole file (no header, or one that can't be served).
     */
    fun parseRange(header: String?, length: Long): LongRange? {
        val spec = header?.trim()?.takeIf { it.startsWith("bytes=") }?.removePrefix("bytes=")?.substringBefore(',')?.trim() ?: return null
        if (length <= 0) return null
        val dash = spec.indexOf('-').takeIf { it >= 0 } ?: return null
        val from = spec.substring(0, dash).trim()
        val to = spec.substring(dash + 1).trim()
        val range = when {
            from.isEmpty() -> to.toLongOrNull()?.takeIf { it > 0 }?.let { maxOf(0, length - it) until length }
            else -> {
                val start = from.toLongOrNull() ?: return null
                val end = if (to.isEmpty()) length - 1 else (to.toLongOrNull() ?: return null).coerceAtMost(length - 1)
                start..end
            }
        } ?: return null
        return range.takeIf { it.first in 0 until length && it.last >= it.first }
    }

    /** Reads a CRLF (or LF) terminated line; null at end of stream. */
    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) throw IOException("line too long")
        }
        return buf.toString(Charsets.US_ASCII.name())
    }
}

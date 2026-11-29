package com.mwalczak.player.data.recordings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** How a recording went: [bytes] in the file, and what went wrong ([error]), if anything. */
data class RecordOutcome(val bytes: Long, val error: String?, val gaps: Int) {
    /** What to tell about it: why nothing was recorded, or that parts may be missing. */
    val message: String?
        get() = when {
            bytes == 0L -> error ?: "Nothing was recorded"
            error != null && error.startsWith(STORAGE_FULL) -> error
            gaps > 0 -> "The connection dropped $gaps× – parts may be missing"
            else -> null
        }

    companion object {
        const val STORAGE_FULL = "The storage is full"
    }
}

/**
 * Saves a live MPEG-TS stream as it comes into a file (a .ts file plays as it is), reconnecting
 * when the connection drops, until [record]'s end time.
 */
class Recorder(
    private val http: OkHttpClient,
    private val reconnectDelayMs: Long = 3_000,
    /** Recording stops when less than this is free, so the phone isn't filled up. */
    private val minFreeBytes: Long = 300L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun record(url: String, file: File, untilMillis: Long, onProgress: (Long) -> Unit): RecordOutcome = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        var error: String? = null
        var gaps = 0
        var received = false
        var lastReport = 0L
        FileOutputStream(file, true).use { out ->
            while (isActive && clock() < untilMillis) {
                if ((file.parentFile?.usableSpace ?: Long.MAX_VALUE) < minFreeBytes) {
                    error = RecordOutcome.STORAGE_FULL + " – recording stopped"
                    break
                }
                val call = http.newCall(Request.Builder().url(url).build())
                try {
                    coroutineScope {
                        // Ends the connection at the end time, or as soon as the recording is stopped.
                        val watchdog = launch {
                            try {
                                delay(untilMillis - clock())
                            } finally {
                                call.cancel()
                            }
                        }
                        try {
                            call.execute().use { response ->
                                if (!response.isSuccessful) {
                                    error = "The server refused the stream (HTTP ${response.code}) – is another device watching?"
                                    return@use
                                }
                                if (received) gaps++
                                error = null
                                val input = response.body?.byteStream() ?: return@use
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    received = true
                                    val now = clock()
                                    if (now >= untilMillis || !isActive) break
                                    if (now - lastReport >= 2_000) {
                                        lastReport = now
                                        onProgress(file.length())
                                    }
                                }
                            }
                        } finally {
                            watchdog.cancel()
                        }
                    }
                } catch (e: IOException) {
                    if (isActive && clock() < untilMillis) error = "The connection was lost (${e.message ?: e.javaClass.simpleName})"
                }
                if (isActive && clock() < untilMillis) delay(reconnectDelayMs)
            }
            out.flush()
        }
        onProgress(file.length())
        RecordOutcome(file.length(), error, gaps)
    }
}

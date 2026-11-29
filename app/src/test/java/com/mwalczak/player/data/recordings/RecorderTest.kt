package com.mwalczak.player.data.recordings

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecorderTest {
    @get:Rule val folder = TemporaryFolder()

    /** A live stream that never ends, a bit at a time. */
    private class Live : ResponseBody() {
        override fun contentType(): MediaType = "video/mp2t".toMediaType()
        override fun contentLength() = -1L
        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                Thread.sleep(5)
                sink.write(ByteArray(188))
                return 188
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
    }

    private fun server(respond: (Int) -> Response.Builder): OkHttpClient {
        var calls = 0
        return OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            respond(calls++).request(chain.request()).protocol(Protocol.HTTP_1_1).message("").build()
        }).build()
    }

    @Test
    fun `records until the end time, reconnecting when the stream drops`() = runBlocking {
        // The first connection drops after 1000 bytes; the second goes on.
        val http = server { call ->
            Response.Builder().code(200).body(if (call == 0) ByteArray(1_000).toResponseBody() else Live())
        }
        val file = folder.newFile("show.ts")
        val outcome = Recorder(http, reconnectDelayMs = 50, minFreeBytes = 0).record("http://tv/1.ts", file, System.currentTimeMillis() + 600) {}
        assertTrue(outcome.bytes > 1_000)
        assertEquals(file.length(), outcome.bytes)
        assertEquals(1, outcome.gaps)
        assertTrue(outcome.message!!.contains("dropped"))
    }

    @Test
    fun `a refused stream records nothing and says why`() = runBlocking {
        val http = server { Response.Builder().code(403).body("".toResponseBody()) }
        val outcome = Recorder(http, reconnectDelayMs = 50, minFreeBytes = 0).record("http://tv/1.ts", folder.newFile("x.ts"), System.currentTimeMillis() + 300) {}
        assertEquals(0L, outcome.bytes)
        assertTrue(outcome.message!!.contains("refused"))
    }

    @Test
    fun `stopping keeps what was recorded`() = runBlocking {
        val http = server { Response.Builder().code(200).body(Live()) }
        val file = folder.newFile("stop.ts")
        val job = async { Recorder(http, minFreeBytes = 0).record("http://tv/1.ts", file, System.currentTimeMillis() + 60_000) {} }
        delay(300)
        job.cancel()
        runCatching { job.await() }
        assertTrue(file.length() > 0)
    }

    @Test
    fun `a full phone stops it`() = runBlocking {
        val http = server { Response.Builder().code(200).body(Live()) }
        val outcome = Recorder(http, minFreeBytes = Long.MAX_VALUE).record("http://tv/1.ts", folder.newFile("full.ts"), System.currentTimeMillis() + 60_000) {}
        assertTrue(outcome.message!!.startsWith(RecordOutcome.STORAGE_FULL))
        assertNull(RecordOutcome(10, null, 0).message)
    }
}

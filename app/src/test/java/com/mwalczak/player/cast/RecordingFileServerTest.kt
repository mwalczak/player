package com.mwalczak.player.cast

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingFileServerTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = RecordingFileServer()
    private val http = OkHttpClient()

    @After
    fun tearDown() = server.stop()

    @Test
    fun `ranges the player asks for when seeking`() {
        assertNull(MiniHttp.parseRange(null, 1000))
        assertEquals(0L..999L, MiniHttp.parseRange("bytes=0-", 1000))
        assertEquals(100L..199L, MiniHttp.parseRange("bytes=100-199", 1000))
        assertEquals(900L..999L, MiniHttp.parseRange("bytes=900-5000", 1000))
        assertEquals(500L..999L, MiniHttp.parseRange("bytes=-500", 1000))
        assertNull(MiniHttp.parseRange("bytes=2000-", 1000))
        assertNull(MiniHttp.parseRange("items=0-1", 1000))
        assertNull(MiniHttp.parseRange("bytes=5-1", 1000))
    }

    @Test
    fun `serves a shared recording whole or in parts, nothing else`() {
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val file = folder.newFile("show.ts").apply { writeBytes(bytes) }
        val path = server.share(file)
        val base = "http://127.0.0.1:${server.port}"

        http.newCall(Request.Builder().url(base + path).build()).execute().use {
            assertEquals(200, it.code)
            assertEquals("video/mp2t", it.header("Content-Type"))
            assertEquals("bytes", it.header("Accept-Ranges"))
            assertArrayEquals(bytes, it.body!!.bytes())
        }
        http.newCall(Request.Builder().url(base + path).header("Range", "bytes=1000-1999").build()).execute().use {
            assertEquals(206, it.code)
            assertEquals("bytes 1000-1999/300000", it.header("Content-Range"))
            assertArrayEquals(bytes.copyOfRange(1000, 2000), it.body!!.bytes())
        }
        // A path that wasn't shared (or a guessed one) gets nothing.
        http.newCall(Request.Builder().url("$base/recording/other.ts").build()).execute().use { assertEquals(404, it.code) }

        // Still recording: later requests see what was added since.
        file.appendBytes(ByteArray(1_000))
        http.newCall(Request.Builder().url(base + path).head().build()).execute().use {
            assertEquals("301000", it.header("Content-Length"))
        }
    }

    @Test
    fun `a recording request names where the phone serves it`() {
        val request = RemoteRequest("recording", title = "News", port = 4242, path = "/recording/x.ts", positionMs = 60_000, growing = true)
        val decoded = remoteJson.decodeFromString(RemoteRequest.serializer(), remoteJson.encodeToString(RemoteRequest.serializer(), request))
        assertEquals(request, decoded)
        val status = RemoteStatus("TV", signedIn = false, recording = "News", recordingPath = "/recording/x.ts", positionMs = 61_000, durationMs = 3_600_000)
        assertEquals(status, remoteJson.decodeFromString(RemoteStatus.serializer(), remoteJson.encodeToString(RemoteStatus.serializer(), status)))
    }
}

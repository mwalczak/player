package com.mwalczak.player.data.recordings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.mwalczak.player.data.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RecordingExportTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun recorded(state: RecordingState = RecordingState.DONE): Recording {
        val dir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)!!.resolve("Recordings").apply { mkdirs() }
        val file = File(dir, "2026-11-29 2000 News – TVN24.ts").apply { writeBytes(ByteArray(4_096) { it.toByte() }) }
        return Recording(Channel(1, "TVN24"), "News", 1_700_000_000, 1_700_003_600, state = state, file = file.absolutePath, bytes = file.length())
    }

    @Test
    fun `a finished recording is shared through the file provider`() {
        val chooser = RecordingExport.shareIntent(context, recorded())!!
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("video/mp2t", send.type)
        val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.files", uri.authority)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("2026-11-29 2000 News – TVN24.ts", RecordingExport.fileName(recorded()))
    }

    @Test
    fun `one still recording or gone can't be shared`() {
        assertNull(RecordingExport.shareIntent(context, recorded(RecordingState.RECORDING)))
        assertNull(RecordingExport.shareIntent(context, recorded().copy(file = "/nowhere.ts")))
    }

    @Test
    fun `saving to a folder copies the whole file`() = runBlocking {
        val recording = recorded()
        val target = File(context.cacheDir, "copy.ts")
        val copied = RecordingExport.copyTo(context, recording, Uri.fromFile(target))
        assertTrue(copied.isSuccess)
        assertArrayEquals(File(recording.file!!).readBytes(), target.readBytes())
    }

    @Test
    fun `a converted MP4 takes the place of the ts, and is shared as MP4`() {
        val store = RecordingStore(context, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO))
        val now = System.currentTimeMillis() / 1000
        val recording = Recording(Channel(1, "TVN24"), "News", now + 3_600, now + 7_200)
        store.schedule(recording)
        val ts = File(store.directory, "news.ts").apply { writeBytes(ByteArray(2_000)) }
        store.began(recording.id, ts, 1)
        store.ended(recording.id, null)

        val part = File(store.directory, "news.converting.mp4").apply { writeBytes(ByteArray(1_500)) }
        val converted = store.converted(recording.id, ts, part)
        assertTrue(converted.isMp4)
        assertEquals(1_500L, converted.bytes)
        assertTrue(!ts.exists() && !part.exists() && File(converted.file!!).exists())

        // (Shared through the file provider like any recording; only one test may use it, it caches its folder.)
        assertEquals("video/mp4", RecordingExport.mimeOf(File(converted.file!!)))
        assertEquals("news.mp4", RecordingExport.fileName(converted))
    }
}

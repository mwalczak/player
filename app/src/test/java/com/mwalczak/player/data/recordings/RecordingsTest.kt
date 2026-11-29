package com.mwalczak.player.data.recordings

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mwalczak.player.data.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tvn = Channel(1, "TVN")
    private val tvp = Channel(2, "TVP1")
    private val now = System.currentTimeMillis() / 1000

    @After
    fun tearDown() = scope.cancel()

    private fun show(channel: Channel, start: Long, stop: Long, title: String = "Show") = Recording(channel, title, start, stop)

    @Test
    fun `margins before and after, but shows next to each other aren't cut`() {
        val alone = show(tvn, 10_000, 12_000)
        assertEquals(10_000 - Recording.EARLY_SEC to 12_000 + Recording.LATE_SEC, windowOf(alone, listOf(alone)))

        // Back to back on two channels: the first keeps its last minute, the second starts when it ends.
        val first = show(tvn, 10_000, 12_000)
        val second = show(tvp, 12_000, 14_000)
        val all = listOf(first, second)
        assertEquals(10_000 - Recording.EARLY_SEC to 12_000L, windowOf(first, all))
        assertEquals(12_000L to 14_000 + Recording.LATE_SEC, windowOf(second, all))

        // Far apart: full margins for both.
        val later = show(tvp, 20_000, 21_000)
        assertEquals(12_000 + Recording.LATE_SEC, windowOf(first, listOf(first, later)).second)
        // One that's done doesn't count.
        assertEquals(12_000 + Recording.LATE_SEC, windowOf(first, listOf(first, second.copy(state = RecordingState.DONE))).second)
    }

    @Test
    fun `one at a time, scheduled on the alarm clock, kept after a restart`() {
        val store = RecordingStore(context, scope)
        val evening = show(tvn, now + 3_600, now + 7_200, "Evening news")
        assertTrue(store.schedule(evening).isSuccess)
        val alarm = shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm
        assertNotNull(alarm)
        assertEquals((now + 3_600 - Recording.EARLY_SEC) * 1000, alarm!!.triggerAtTime)

        // Overlapping another channel: refused, saying with what.
        val clash = store.schedule(show(tvp, now + 5_000, now + 9_000, "Film"))
        assertTrue(clash.exceptionOrNull()!!.message!!.contains("Evening news"))
        assertEquals(1, store.recordings.value.size)

        // Still there when the app starts again.
        waitFor { File(context.filesDir, "recordings.json").let { it.exists() && "Evening news" in it.readText() } }
        val again = RecordingStore(context, scope)
        assertEquals(listOf("Evening news"), again.recordings.value.map { it.title })

        again.cancel(evening.id)
        assertTrue(again.recordings.value.isEmpty())
    }

    @Test
    fun `one that's on starts recording at once`() {
        val store = RecordingStore(context, scope)
        assertTrue(store.schedule(show(tvn, now - 600, now + 600)).isSuccess)
        val started = shadowOf(context as Application).nextStartedService
        assertEquals(RecordingService::class.java.name, started.component!!.className)
    }

    @Test
    fun `while it records watching waits, unless the account has more streams`() {
        val store = RecordingStore(context, scope)
        val recording = show(tvn, now + 3_600, now + 7_200)
        store.schedule(recording)
        val file = File(store.directory, "test.ts")

        store.began(recording.id, file, streamsOnAccount = 1)
        assertEquals(RecordingState.RECORDING, store.get(recording.id)!!.state)
        assertEquals(recording.id, store.active.value?.id)
        assertTrue(store.blocksWatching.value)

        file.writeBytes(ByteArray(2_000))
        store.progress(recording.id, 2_000)
        store.ended(recording.id, null)
        assertNull(store.active.value)
        assertFalse(store.blocksWatching.value)
        val done = store.get(recording.id)!!
        assertEquals(RecordingState.DONE, done.state)
        assertEquals(2_000L, done.bytes)

        val other = show(tvp, now + 10_000, now + 11_000)
        store.schedule(other)
        store.began(other.id, File(store.directory, "other.ts"), streamsOnAccount = 2)
        assertFalse(store.blocksWatching.value)
        store.ended(other.id, "The server refused the stream")
        assertEquals(RecordingState.FAILED, store.get(other.id)!!.state)

        store.delete(recording.id)
        assertNull(store.get(recording.id))
        waitFor { !file.exists() }
    }

    @Test
    fun `stopped by the app closing mid-show, it carries on when the app is back`() {
        val store = RecordingStore(context, scope)
        val recording = show(tvn, now + 3_600, now + 7_200)
        store.schedule(recording)
        store.began(recording.id, File(store.directory, "a.ts"), 1)
        waitFor { File(context.filesDir, "recordings.json").readText().contains("RECORDING") }

        val restarted = RecordingStore(context, scope)
        assertEquals(RecordingState.SCHEDULED, restarted.get(recording.id)!!.state)
        assertNull(restarted.active.value)
    }

    @Test
    fun `file names are safe`() {
        val name = RecordingService.fileName(show(Channel(3, "HBO: HD"), 1_700_000_000, 1_700_003_600, "Who? / What"))
        assertFalse(name.contains('/') || name.contains(':') || name.contains('?'))
        assertTrue(name.endsWith(".ts"))
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 3_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            Thread.sleep(20)
        }
    }
}

package com.mwalczak.player.player

import android.os.Looper
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.mwalczak.player.PlaybackQueue
import com.mwalczak.player.PlayerApp
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.Credentials
import com.mwalczak.player.data.recordings.Recording
import com.mwalczak.player.ui.player.PlaybackStatus
import com.mwalczak.player.ui.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingBlocksWatchingTest {

    @Test
    fun `with one stream on the account nothing plays while a recording runs`() {
        val app = ApplicationProvider.getApplicationContext<PlayerApp>()
        val recordings = app.container.recordings
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val channels = listOf(Channel(1, "TVN"), Channel(2, "TVP1"))
        val controller = PlayerController(app, app.container, Credentials("http://127.0.0.1:9", "u", "p"), PlaybackQueue("Test", channels, 0), scope)
        controller.start()
        assertNotEquals(Player.STATE_IDLE, controller.player.playbackState)

        // A recording starts: the player lets go of the stream and says why.
        val now = System.currentTimeMillis() / 1000
        val show = Recording(Channel(5, "Polsat"), "Evening news", now + 3_600, now + 7_200)
        recordings.schedule(show)
        recordings.began(show.id, File(recordings.directory, "news.ts"), streamsOnAccount = 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Player.STATE_IDLE, controller.player.playbackState)
        val status = controller.state.value.status
        assertTrue(status is PlaybackStatus.Failed && "Evening news" in status.message)

        // Zapping doesn't start anything either.
        controller.next()
        assertEquals(Player.STATE_IDLE, controller.player.playbackState)
        assertEquals("TVP1", controller.state.value.playing.name)

        // It ends: the channel comes back.
        recordings.ended(show.id, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(Player.STATE_IDLE, controller.player.playbackState)
        assertEquals(PlaybackStatus.Loading, controller.state.value.status)

        controller.release()
        scope.cancel()
    }
}

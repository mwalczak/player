package com.mwalczak.player.ui.recordings

import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import com.mwalczak.player.AppContainer
import com.mwalczak.player.data.recordings.RecordingState
import kotlinx.coroutines.delay
import java.io.File

/**
 * Plays a recording from this device (no connection needed), with the usual controls to pause and
 * seek. One that's still recording plays from its start and keeps going as more comes in.
 */
@OptIn(UnstableApi::class)
@Composable
fun RecordingPlayerScreen(container: AppContainer, id: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val recording = remember(id) { container.recordings.get(id) }
    val file = recording?.file?.let(::File)?.takeIf { it.exists() }
    if (recording == null || file == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("This recording isn't on the device any more.", color = Color.White)
        }
        LaunchedEffect(Unit) { delay(2_000); onExit() }
        return
    }
    val active by container.recordings.active.collectAsStateWithLifecycle()
    val stillRecording = active?.id == id

    val player = remember(id) {
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setTsSubtitleFormats(emptyList())
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context), extractors))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
            .apply {
                setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMimeType(MimeTypes.VIDEO_MP2T).build())
                // Back where it was left, unless that was the very end.
                val resume = recording.positionMs.takeIf { recording.state != RecordingState.DONE || it < recording.recordedSeconds * 1000 - 30_000 } ?: 0
                if (resume > 0) seekTo(resume)
                prepare()
                playWhenReady = true
            }
    }

    // Still recording: at the end of what's there so far, open the file again to play on.
    LaunchedEffect(player, stillRecording) {
        if (!stillRecording) return@LaunchedEffect
        while (true) {
            delay(1_000)
            if (player.playbackState == Player.STATE_ENDED) {
                val at = player.currentPosition
                delay(2_000)
                player.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMimeType(MimeTypes.VIDEO_MP2T).build(), at)
                player.prepare()
            }
        }
    }

    DisposableEffect(player) {
        onDispose {
            container.recordings.savePosition(id, player.currentPosition)
            player.release()
        }
    }
    // In the background it pauses, like any video.
    val inFront by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    LaunchedEffect(inFront) {
        if (!inFront.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) player.pause()
    }
    Landscape()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = true
                    keepScreenOn = true
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    this.player = player
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** Landscape with the system bars hidden while it plays; restored after. */
@Composable
private fun Landscape() {
    val view = LocalView.current
    val activity = LocalActivity.current ?: return
    DisposableEffect(Unit) {
        val insets = WindowCompat.getInsetsController(activity.window, view)
        val previous = activity.requestedOrientation
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            insets.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = previous
        }
    }
}

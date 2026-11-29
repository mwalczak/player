package com.mwalczak.player.ui.recordings

import android.content.pm.ActivityInfo
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import com.mwalczak.player.cast.NowRecording
import com.mwalczak.player.cast.RemoteCommand
import com.mwalczak.player.data.recordings.RecordingState
import com.mwalczak.player.ui.common.CastButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** A recording of this device, from where it was left. */
@Composable
fun RecordingPlayerScreen(container: AppContainer, id: String, onExit: () -> Unit) {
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
    // Back where it was left, unless that was the very end.
    val resume = remember(id) {
        recording.positionMs.takeIf { recording.state != RecordingState.DONE || it < recording.recordedSeconds * 1000 - 30_000 } ?: 0
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    RecordingPlayer(
        container,
        Uri.fromFile(file),
        startMs = resume,
        growing = active?.id == id,
        onExit = onExit,
        onClose = { position -> container.recordings.savePosition(id, position) },
        // Hand it over to the TV, from where it is now.
        castButton = { position ->
            CastButton(container, tint = Color.White) { device ->
                scope.launch {
                    container.castRecording(device, id, position())
                        .onSuccess {
                            Toast.makeText(context, "▶ ${recording.title} on ${device.name}", Toast.LENGTH_SHORT).show()
                            onExit()
                        }
                        .onFailure { Toast.makeText(context, "${device.name}: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        },
    )
}

/** A phone's recording sent to this device (the TV), played from the phone over the network. */
@Composable
fun RemoteRecordingScreen(container: AppContainer, onExit: () -> Unit) {
    val recording = remember { container.pendingRecording }
    if (recording == null) {
        LaunchedEffect(Unit) { onExit() }
        return
    }
    DisposableEffect(Unit) { onDispose { container.remote.nowRecording.value = null } }
    RecordingPlayer(
        container,
        Uri.parse(recording.url),
        startMs = recording.positionMs,
        growing = recording.growing,
        onExit = onExit,
        onClose = {},
        onProgress = { position, duration, paused ->
            container.remote.nowRecording.value = NowRecording(recording.title, recording.path, position, duration, paused)
        },
        remoteControlled = true,
    )
}

/**
 * Plays a recorded .ts (a file, or a phone serving one) with the usual controls to pause and seek.
 * One that's still [growing] plays on as more comes in.
 */
@OptIn(UnstableApi::class)
@Composable
private fun RecordingPlayer(
    container: AppContainer,
    uri: Uri,
    startMs: Long,
    growing: Boolean,
    onExit: () -> Unit,
    onClose: (positionMs: Long) -> Unit,
    onProgress: ((positionMs: Long, durationMs: Long, paused: Boolean) -> Unit)? = null,
    /** Pause, seek and stop from a phone. */
    remoteControlled: Boolean = false,
    castButton: (@Composable (position: () -> Long) -> Unit)? = null,
) {
    val context = LocalContext.current
    // A recording as recorded (.ts) or converted (.mp4).
    val mime = if (uri.path.orEmpty().endsWith(".mp4", ignoreCase = true)) MimeTypes.VIDEO_MP4 else MimeTypes.VIDEO_MP2T
    fun item() = MediaItem.Builder().setUri(uri).setMimeType(mime).build()
    val player = remember(uri) {
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setTsSubtitleFormats(emptyList())
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context), extractors))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
            .apply {
                setMediaItem(item(), startMs.coerceAtLeast(0))
                prepare()
                playWhenReady = true
            }
    }

    // Still recording: at the end of what's there so far, open it again to play on (until
    // nothing more comes).
    LaunchedEffect(player, growing) {
        if (!growing) return@LaunchedEffect
        var lastEnd = -1L
        while (true) {
            delay(1_000)
            if (player.playbackState != Player.STATE_ENDED) continue
            val at = player.currentPosition
            if (lastEnd >= 0 && at - lastEnd < 1_000) break
            lastEnd = at
            delay(4_000)
            player.setMediaItem(item(), at)
            player.prepare()
        }
    }

    // Where it is, for the phone's remote.
    if (onProgress != null) {
        LaunchedEffect(player) {
            while (true) {
                onProgress(player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET } ?: -1, !player.playWhenReady)
                delay(1_000)
            }
        }
    }
    if (remoteControlled) {
        LaunchedEffect(player) {
            container.remote.commands.collect { command ->
                when (command) {
                    RemoteCommand.Pause -> player.pause()
                    RemoteCommand.Resume -> player.play()
                    is RemoteCommand.SeekBy -> player.seekTo((player.currentPosition + command.deltaMs).coerceAtLeast(0))
                    is RemoteCommand.SeekTo -> player.seekTo(command.positionMs)
                    RemoteCommand.Stop -> onExit()
                    else -> Unit
                }
            }
        }
    }

    DisposableEffect(player) {
        onDispose {
            onClose(player.currentPosition)
            player.release()
        }
    }
    // In the background it pauses, like any video.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    LaunchedEffect(lifecycle) {
        if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) player.pause()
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
        if (castButton != null) {
            Box(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp)) { castButton { player.currentPosition } }
        }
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

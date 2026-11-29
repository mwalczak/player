package com.mwalczak.player.ui.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import java.util.Locale
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.mwalczak.player.AppContainer
import com.mwalczak.player.PlaybackQueue
import com.mwalczak.player.USER_AGENT
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.ChannelMatcher
import com.mwalczak.player.data.Credentials
import com.mwalczak.player.data.EpgEntry
import com.mwalczak.player.data.epg.fromNow
import com.mwalczak.player.data.PlaybackSettings
import com.mwalczak.player.data.ServerUrls
import com.mwalczak.player.data.StreamFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface PlaybackStatus {
    data object Loading : PlaybackStatus
    data object Playing : PlaybackStatus
    data class Failed(val message: String) : PlaybackStatus
}

data class PlayerUiState(
    val queueTitle: String,
    val channels: List<Channel>,
    /** Position in [channels] the user selected. */
    val index: Int,
    /** What is actually on screen: the selected channel or, after a failover, an alternate feed of it. */
    val playing: Channel,
    val status: PlaybackStatus = PlaybackStatus.Loading,
    val notice: String? = null,
    val epg: List<EpgEntry> = emptyList(),
    /** The channel watched before the current one, for the "last channel" button. */
    val previousIndex: Int? = null,
    /** Autoplay going through the list; null when off. */
    val autoplay: Autoplay? = null,
    /** Sound tracks of the stream on screen (a choice only when there are 2+). */
    val audioTracks: List<TrackChoice> = emptyList(),
    /** Its subtitles; none selected = off. */
    val subtitleTracks: List<TrackChoice> = emptyList(),
)

/** One sound or subtitle track of the stream on screen. [key] is "group:track" in the player's current tracks. */
data class TrackChoice(val key: String, val label: String, val language: String?, val selected: Boolean)

/** "Polish · 5.1 · Dolby", "English", "Track 2": what a track is called in the audio / subtitle lists. */
fun describeTrack(format: Format, position: Int): String {
    val language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
        ?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).takeIf { name -> name.isNotBlank() } ?: it }
    val label = format.label?.takeIf { it.isNotBlank() && !it.equals(language, ignoreCase = true) }
    val channels = when (format.channelCount) {
        1 -> "mono"
        2 -> "stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> null
    }
    val codec = when (format.sampleMimeType) {
        MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
        else -> null
    }
    return listOfNotNull(language ?: label ?: "Track $position", label.takeIf { language != null }, channels, codec)
        .joinToString(" · ")
}

/** Autoplay: the next channel comes on when [secondsLeft] reaches zero (unless [paused]). */
data class Autoplay(val secondsLeft: Int, val paused: Boolean = false) {
    /**
     * One second later: the new countdown, or null when it's time for the next channel. The clock
     * runs while a channel is on (or has failed), not while it's loading; a channel that doesn't
     * work isn't worth the full wait.
     */
    fun tick(status: PlaybackStatus): Autoplay? {
        if (paused || status is PlaybackStatus.Loading) return this
        val left = if (status is PlaybackStatus.Failed) minOf(secondsLeft, 3) - 1 else secondsLeft - 1
        return if (left <= 0) null else copy(secondsLeft = left)
    }
}

/**
 * Owns the ExoPlayer instance and the zapping / failover logic:
 * a failing channel is retried once, then (depending on settings) replaced by another feed of the
 * same channel from the catalog, then by the next channel in the list being watched.
 */
@OptIn(UnstableApi::class)
class PlayerController(
    context: Context,
    private val container: AppContainer,
    private val creds: Credentials,
    queue: PlaybackQueue,
    private val scope: CoroutineScope,
    /** False for the small preview while browsing: it shouldn't fill "Recently watched". */
    private val recordRecent: Boolean = true,
) {
    var settings: PlaybackSettings = PlaybackSettings()

    /** How long autoplay stays on each channel. */
    var autoplaySeconds: Int = DEFAULT_AUTOPLAY_SECONDS

    private val silence = SilenceMeter()

    val player: ExoPlayer = buildPlayer(context)

    private val _state = MutableStateFlow(
        PlayerUiState(
            queue.title,
            queue.channels,
            queue.startIndex,
            queue.channels[queue.startIndex],
            // Coming back to the player: "last channel" starts as the channel watched before,
            // if it is in the list being watched.
            previousIndex = container.library.library.value.recent
                .firstOrNull { it.streamId != queue.channels[queue.startIndex].streamId }
                ?.let { prev -> queue.channels.indexOfFirst { it.streamId == prev.streamId } }
                ?.takeIf { it >= 0 },
        ),
    )
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val failed = mutableSetOf<Int>()
    private val retried = mutableSetOf<Int>()
    private var hops = 0
    private var stallJob: Job? = null
    private var retryJob: Job? = null
    private var limitJob: Job? = null
    private var epgJob: Job? = null
    private var noticeJob: Job? = null
    private var autoplayJob: Job? = null
    private var silenceJob: Job? = null
    /** Channels skipped in a row for having no sound; stops the hunt when none in the list has any. */
    private var silentSkips = 0

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> armStallWatchdog()
                Player.STATE_READY -> onPlaying()
                Player.STATE_ENDED -> onFailure("the stream ended")
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onTracksChanged(tracks: Tracks) = publishTracks(tracks)

        override fun onPlayerError(error: PlaybackException) {
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            onFailure(describe(error), refused = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        }
    }

    /** A recording holds the account's only stream: nothing plays until it ends. */
    private var blockedByRecording = false
    private val blockJob: Job

    init {
        player.addListener(listener)
        synchronized(container.players) { container.players += this }
        blockJob = scope.launch { container.recordings.blocksWatching.collect(::onRecordingBlock) }
    }

    private fun onRecordingBlock(blocked: Boolean) {
        if (blocked) {
            if (player.mediaItemCount == 0) return // not started yet: play() says so when it does
            stallJob?.cancel()
            retryJob?.cancel()
            limitJob?.cancel()
            silenceJob?.cancel()
            player.stop()
            blockedByRecording = true
            _state.update { it.copy(status = PlaybackStatus.Failed(recordingMessage())) }
        } else if (blockedByRecording) {
            // The recording is over: the channel comes back (when the app is in front).
            blockedByRecording = false
            play(_state.value.playing, notice = null)
        }
    }

    private fun recordingMessage(): String {
        val recording = container.recordings.active.value
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        val what = recording?.let {
            "Recording “${it.title}” on ${it.channel.name} until ${time.format(java.util.Date(container.recordings.windowOf(it).second * 1000))}. "
        } ?: "A recording is going on. "
        return what + "Your account allows one stream at a time, so watching waits until it ends."
    }

    /** The app is in the background: nothing may play (or start playing) until it's back. */
    @Volatile private var inBackground = false

    /** The app went to the background: stop the stream (sound and connection), keep the channel. */
    fun toBackground() {
        inBackground = true
        stallJob?.cancel()
        retryJob?.cancel()
        silenceJob?.cancel()
        player.stop()
    }

    /** Back in front: the live picture of the same channel again. */
    fun toForeground() {
        if (!inBackground) return
        inBackground = false
        if (player.mediaItemCount == 0 || _state.value.status is PlaybackStatus.Failed) return
        player.seekToDefaultPosition()
        player.prepare()
        player.playWhenReady = true
    }

    fun start() = select(_state.value.index)

    fun next() = select(_state.value.index + 1)

    fun previous() = select(_state.value.index - 1)

    /** Plays another feed of the channel (picked by hand), staying at the same place in the list. */
    fun playFeed(channel: Channel) {
        failed.clear()
        retried.clear()
        hops = 0
        silentSkips = 0
        play(channel, notice = null)
    }

    /** Starts the stream on screen again, e.g. when it froze. */
    fun reload() = playFeed(_state.value.playing)

    /**
     * The languages picked before (sound; subtitles, null = off), used for every channel that
     * has them.
     */
    fun preferLanguages(audio: String?, subtitles: String?) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(audio)
            .setPreferredTextLanguage(subtitles)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitles == null)
            .build()
    }

    /** Plays [choice] (a sound or subtitle track of the stream on screen). */
    fun selectTrack(choice: TrackChoice) {
        val (g, i) = choice.key.split(':').map { it.toInt() }
        val group = player.currentTracks.groups.getOrNull(g) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
            .build()
    }

    fun subtitlesOff() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    private fun publishTracks(tracks: Tracks) {
        val audio = mutableListOf<TrackChoice>()
        val subtitles = mutableListOf<TrackChoice>()
        tracks.groups.forEachIndexed { g, group ->
            val into = when (group.type) {
                C.TRACK_TYPE_AUDIO -> audio
                C.TRACK_TYPE_TEXT -> subtitles
                else -> return@forEachIndexed
            }
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                into += TrackChoice("$g:$i", describeTrack(format, into.size + 1), format.language, group.isTrackSelected(i))
            }
        }
        _state.update { it.copy(audioTracks = audio, subtitleTracks = subtitles) }
    }

    /** Turns autoplay on: from now on the next channel comes on every [autoplaySeconds]. */
    fun startAutoplay() {
        _state.update { it.copy(autoplay = Autoplay(autoplaySeconds)) }
        autoplayJob?.cancel()
        autoplayJob = scope.launch {
            while (true) {
                delay(1_000)
                val autoplay = _state.value.autoplay ?: break
                if (inBackground || blockedByRecording) continue
                val ticked = autoplay.tick(_state.value.status)
                if (ticked == null) next() else _state.update { it.copy(autoplay = ticked) }
            }
        }
    }

    fun stopAutoplay() {
        autoplayJob?.cancel()
        _state.update { it.copy(autoplay = null) }
    }

    /** ▶ on a remote: turns autoplay on, or resumes it. */
    fun playAutoplay() {
        if (_state.value.autoplay == null) startAutoplay()
        else _state.update { it.copy(autoplay = it.autoplay?.copy(paused = false)) }
    }

    /** ⏸ on a remote: pauses autoplay (nothing when it is off). */
    fun pauseAutoplay() {
        _state.update { it.copy(autoplay = it.autoplay?.copy(paused = true)) }
    }

    /** Pauses or resumes autoplay; turns it on when it is off. */
    fun toggleAutoplay() {
        if (_state.value.autoplay == null) startAutoplay()
        else _state.update { it.copy(autoplay = it.autoplay?.let { a -> a.copy(paused = !a.paused) }) }
    }

    /** Jumps back to the channel watched before this one (and pressing again comes back). */
    fun last() {
        _state.value.previousIndex?.let(::select)
    }

    /** User-initiated channel change: resets all failover bookkeeping. */
    fun select(index: Int) {
        val channels = _state.value.channels
        val wrapped = ((index % channels.size) + channels.size) % channels.size
        failed.clear()
        retried.clear()
        hops = 0
        silentSkips = 0
        _state.update {
            it.copy(
                index = wrapped,
                previousIndex = if (wrapped != it.index) it.index else it.previousIndex,
                // Every channel change (automatic or by hand) gets the full autoplay time.
                autoplay = it.autoplay?.copy(secondsLeft = autoplaySeconds),
            )
        }
        play(channels[wrapped], notice = null)
    }

    /** Re-tunes to the live edge, e.g. when returning from the background. */
    fun release() {
        blockJob.cancel()
        autoplayJob?.cancel()
        silenceJob?.cancel()
        stallJob?.cancel()
        retryJob?.cancel()
        limitJob?.cancel()
        epgJob?.cancel()
        noticeJob?.cancel()
        synchronized(container.players) { container.players -= this }
        player.removeListener(listener)
        player.release()
        if (recordRecent) container.playerStoppedAtMillis = System.currentTimeMillis()
    }

    private fun play(channel: Channel, notice: String?) {
        stallJob?.cancel()
        retryJob?.cancel()
        limitJob?.cancel()
        silenceJob?.cancel()
        silence.reset()
        // A track picked by hand belongs to that stream; the remembered languages carry on.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides().build()
        _state.update { it.copy(playing = channel, status = PlaybackStatus.Loading, epg = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList()) }
        if (recordRecent) container.lastPlayedStreamId = channel.streamId
        showNotice(notice)

        val format = settings.format
        val item = MediaItem.Builder()
            .setUri(ServerUrls.liveStream(creds, channel.streamId, format))
            .setMimeType(if (format == StreamFormat.HLS) MimeTypes.APPLICATION_M3U8 else MimeTypes.VIDEO_MP2T)
            .setMediaId(channel.streamId.toString())
            .build()
        player.setMediaItem(item)
        if (container.recordings.blocksWatching.value) {
            // Its turn comes when the recording ends.
            player.stop()
            blockedByRecording = true
            _state.update { it.copy(status = PlaybackStatus.Failed(recordingMessage())) }
            loadEpg(channel)
            return
        }
        blockedByRecording = false
        // In the background (autoplay, failover) only the channel changes; it starts on return.
        if (!inBackground) {
            player.prepare()
            player.playWhenReady = true
        }
        loadEpg(channel)
    }

    private fun onPlaying() {
        stallJob?.cancel()
        if (_state.value.status != PlaybackStatus.Playing) watchForSilence()
        val current = _state.value
        if (recordRecent && current.status != PlaybackStatus.Playing) {
            container.library.addRecent(current.playing)
            container.tvHome.watched(current.playing)
        }
        failed.clear()
        retried.clear()
        hops = 0
        _state.update { it.copy(status = PlaybackStatus.Playing) }
    }

    /**
     * A channel that is "on" but shows a still "temporarily unavailable" screen has no sound (or
     * no sound track at all): after a few seconds of that, treat it as off and move on.
     */
    private fun watchForSilence() {
        silenceJob?.cancel()
        if (!settings.skipSilent || !recordRecent) return
        val channel = _state.value.playing.streamId
        silenceJob = scope.launch {
            var playingFor = 0L
            while (_state.value.playing.streamId == channel) {
                delay(500)
                if (!player.isPlaying) continue
                playingFor += 500
                if (playingFor < SILENT_MS) continue
                val noSoundTrack = player.currentTracks.groups.none { it.type == C.TRACK_TYPE_AUDIO }
                if (noSoundTrack || silence.silentFor(SILENT_MS)) {
                    onSilent()
                    return@launch
                }
                // Sound for a while: whatever was skipped before doesn't count any more.
                if (playingFor >= 3 * SILENT_MS) silentSkips = 0
            }
        }
    }

    private fun onSilent() {
        if (++silentSkips > _state.value.channels.size.coerceAtMost(MAX_HOPS)) {
            fail("No channel here has sound right now – they all look off.")
            return
        }
        failOver("there's no sound – it looks off")
    }

    private fun armStallWatchdog() {
        if (stallJob?.isActive == true) return
        stallJob = scope.launch {
            delay(settings.stallTimeoutSec * 1000L)
            if (player.playbackState == Player.STATE_BUFFERING) onFailure("it kept buffering")
        }
    }

    private fun onFailure(reason: String, refused: Boolean = false) {
        stallJob?.cancel()
        if (retryJob?.isActive == true || limitJob?.isActive == true) return
        val s = _state.value
        val current = s.playing

        // 1. One quick retry of the same stream: servers often drop a connection or two.
        if (retried.add(current.streamId)) {
            retryJob = scope.launch {
                delay(1_000)
                if (inBackground) return@launch
                player.stop()
                player.seekToDefaultPosition()
                player.prepare()
                player.playWhenReady = true
            }
            return
        }

        // 2. Refused by the server: if every connection on the account is taken, someone else is
        //    watching. Say so instead of hopping through channels that would all be refused too.
        if (refused) {
            limitJob = scope.launch {
                val usage = connectionUsage()
                if (usage != null && usage.second > 0 && usage.first >= usage.second) {
                    fail(
                        "Stopped: all ${usage.second} stream${if (usage.second == 1) "" else "s"} on your account " +
                            "${if (usage.second == 1) "is" else "are"} in use – someone else started watching. " +
                            "Retry takes it back (their stream will likely stop).",
                    )
                } else {
                    failOver(reason)
                }
            }
            return
        }
        failOver(reason)
    }

    /** Active and maximum connections of the account, or null if the server didn't answer quickly. */
    suspend fun connectionUsage(): Pair<Int, Int>? = withTimeoutOrNull(5_000) {
        runCatching { container.xtream.authenticate(creds) }.getOrNull()
            ?.let { (it.activeConnections ?: 0) to (it.maxConnections ?: 0) }
    }

    private fun failOver(reason: String) {
        val s = _state.value
        val current = s.playing
        failed += current.streamId
        val wanted = s.channels[s.index]
        if (++hops > MAX_HOPS) {
            fail("Nothing played after $MAX_HOPS attempts. Check your connection.")
            return
        }

        // 3. Another feed of the channel the user asked for.
        if (settings.tryAlternates) {
            val catalog = container.catalog.catalog?.channels.orEmpty()
            val alternate = ChannelMatcher.alternatesFor(wanted, catalog).firstOrNull { it.streamId !in failed }
            if (alternate != null) {
                play(alternate, "${wanted.name} is off – playing ${alternate.name}")
                return
            }
        }

        // 4. The next channel in the list.
        if (settings.nextInList && s.channels.size > 1) {
            val nextIndex = (1 until s.channels.size)
                .map { (s.index + it) % s.channels.size }
                .firstOrNull { s.channels[it].streamId !in failed }
            if (nextIndex != null) {
                val next = s.channels[nextIndex]
                _state.update { it.copy(index = nextIndex) }
                play(next, "${wanted.name} is off – switched to ${next.name}")
                return
            }
        }

        fail("${wanted.name} is not available right now: $reason.")
    }

    private fun fail(message: String) {
        player.stop()
        _state.update { it.copy(status = PlaybackStatus.Failed(message)) }
    }

    private fun showNotice(notice: String?) {
        noticeJob?.cancel()
        _state.update { it.copy(notice = notice) }
        if (notice != null) {
            noticeJob = scope.launch {
                delay(6_000)
                _state.update { it.copy(notice = null) }
            }
        }
    }

    private fun loadEpg(channel: Channel) {
        epgJob?.cancel()
        epgJob = scope.launch {
            val now = System.currentTimeMillis() / 1000
            // The guide (external XMLTV + provider fill) first; ask the provider directly otherwise.
            val guide = container.epg.programmesFor(channel.streamId).fromNow(now)
            val entries = if (guide.isNotEmpty()) {
                guide.map { EpgEntry(it.title, it.desc, it.start, it.stop) }
            } else {
                runCatching { container.xtream.shortEpg(creds, channel.streamId, limit = 12) }
                    .getOrDefault(emptyList())
                    .filter { it.endEpochSec > now }
            }
            if (_state.value.playing.streamId == channel.streamId) _state.update { it.copy(epg = entries) }
        }
    }

    private fun describe(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "the server refused the stream (too many connections or channel offline)"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "network connection failed"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "the stream data is broken"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "this device cannot decode the stream"
        else -> error.errorCodeName.lowercase().replace('_', ' ')
    }

    private fun buildPlayer(context: Context): ExoPlayer {
        val dataSource = OkHttpDataSource.Factory(container.httpClient).setUserAgent(USER_AGENT)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            // No made-up "CC1" track on every stream: only captions the stream declares (and DVB subtitles).
            .setTsSubtitleFormats(emptyList())
        val loadControl = DefaultLoadControl.Builder()
            // Start playing quickly after a zap; live streams don't benefit from a huge buffer.
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .build()
        // The decoded sound also goes past the silence meter (unchanged) on its way out.
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(TeeAudioProcessor(silence)))
                    .build()
        }
        return ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource, extractors))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
    }

    private companion object {
        const val MAX_HOPS = 8
        /** How long a channel may be silent before it counts as off. */
        const val SILENT_MS = 5_000L
    }
}

const val DEFAULT_AUTOPLAY_SECONDS = 60

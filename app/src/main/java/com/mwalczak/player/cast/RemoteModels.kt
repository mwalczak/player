package com.mwalczak.player.cast

import com.mwalczak.player.PlaybackQueue
import com.mwalczak.player.data.Channel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Another Bunny Player found on the local network (typically the TV). */
data class RemoteDevice(val name: String, val host: String, val port: Int) {
    val baseUrl: String
        get() = "http://${if (host.contains(':')) "[${host.replace("%", "%25")}]" else host}:$port"
}

/**
 * Body of `POST /command`. [type] is one of play, next, previous, last, stop, reload, feed
 * (channels[0]), login; for a phone's recording: recording (title, [port], [path], [positionMs],
 * [growing]), pause, resume, seekby ([positionMs] forward, or back when negative), seek (to [positionMs]).
 */
@Serializable
data class RemoteRequest(
    val type: String,
    val title: String? = null,
    val channels: List<Channel> = emptyList(),
    val index: Int = 0,
    val server: String? = null,
    val username: String? = null,
    val password: String? = null,
    /** With "play": start with autoplay on. */
    val autoplay: Boolean = false,
    /** "recording": where the sender serves it (the address is the one the request came from). */
    val port: Int = 0,
    val path: String? = null,
    val positionMs: Long = 0,
    /** Still being recorded: more of it keeps coming. */
    val growing: Boolean = false,
)

/** What a receiver reports from `GET /status` and after every command. */
@Serializable
data class RemoteStatus(
    val device: String,
    val signedIn: Boolean,
    val playing: String? = null,
    val title: String? = null,
    val index: Int = -1,
    val count: Int = 0,
    /** Stream id of the channel on screen; -1 when nothing plays (or an older version). */
    val streamId: Int = -1,
    val error: String? = null,
    /** A phone's recording on screen (its title and path), with where it is. */
    val recording: String? = null,
    val recordingPath: String? = null,
    val positionMs: Long = -1,
    val durationMs: Long = -1,
    val paused: Boolean = false,
)

/** Commands for the UI of the receiving app, emitted on the main thread. */
sealed interface RemoteCommand {
    data class Play(val queue: PlaybackQueue) : RemoteCommand
    data object Next : RemoteCommand
    data object Previous : RemoteCommand
    data object Last : RemoteCommand
    data object Stop : RemoteCommand
    /** Start the stream on screen again. */
    data object Reload : RemoteCommand
    /** Play another feed of the channel on screen. */
    data class Feed(val channel: Channel) : RemoteCommand
    /** Play a recording a phone serves at [url]. */
    data class PlayRecording(val url: String, val path: String, val title: String, val positionMs: Long, val growing: Boolean) : RemoteCommand
    data object Pause : RemoteCommand
    data object Resume : RemoteCommand
    data class SeekBy(val deltaMs: Long) : RemoteCommand
    data class SeekTo(val positionMs: Long) : RemoteCommand
}

/** A phone's recording playing here, published for remote status requests. */
data class NowRecording(val title: String, val path: String, val positionMs: Long, val durationMs: Long, val paused: Boolean)

/** What the local player is showing, published for remote status requests. */
data class NowPlaying(val channel: String, val title: String, val index: Int, val count: Int, val streamId: Int)

internal val remoteJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }

/** Whether [channel] is what this status says is on screen (by name for older versions without ids). */
fun RemoteStatus.isPlaying(channel: Channel): Boolean =
    playing != null && if (streamId >= 0) streamId == channel.streamId else playing == channel.name

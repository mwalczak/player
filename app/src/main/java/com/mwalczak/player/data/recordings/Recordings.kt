package com.mwalczak.player.data.recordings

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.mwalczak.player.PlayerApp
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.FIRST_PROFILE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class RecordingState { SCHEDULED, RECORDING, DONE, FAILED }

/** A conversion to MP4 under way: [percent] done, and whether it's encoding anew (the slow way). */
data class Conversion(val percent: Int, val reencoding: Boolean)

/** A show recorded (or to be recorded) to a file on this device, to watch later, also offline. */
@Serializable
data class Recording(
    val channel: Channel,
    val title: String,
    /** The show's start and end, in seconds since the epoch. */
    val start: Long,
    val stop: Long,
    /** Whose login records it. */
    val profileId: String = FIRST_PROFILE,
    val state: RecordingState = RecordingState.SCHEDULED,
    val file: String? = null,
    val bytes: Long = 0,
    /** What was actually recorded (seconds since the epoch). */
    val recordedFrom: Long? = null,
    val recordedUntil: Long? = null,
    val error: String? = null,
    /** Where watching it stopped last time. */
    val positionMs: Long = 0,
) {
    val id: String get() = "${channel.streamId}@$start"

    /** Still to come or going on: it holds the account's stream at that time. */
    val pending: Boolean get() = state == RecordingState.SCHEDULED || state == RecordingState.RECORDING

    /** Converted to MP4 (plays everywhere); otherwise the .ts as recorded. */
    val isMp4: Boolean get() = file?.endsWith(".mp4", ignoreCase = true) == true

    val recordedSeconds: Long get() = if (recordedFrom != null && recordedUntil != null) recordedUntil - recordedFrom else 0

    companion object {
        /** Guide times are rarely exact: start a little early… */
        const val EARLY_SEC = 2 * 60L
        /** …and go on a little after the end. */
        const val LATE_SEC = 5 * 60L
    }
}

/** When [recording] really runs (seconds): with its margins, but never overlapping the shows next to it. */
internal fun windowOf(recording: Recording, all: List<Recording>): Pair<Long, Long> {
    val others = all.filter { it.pending && it.id != recording.id }
    fun beginOf(r: Recording): Long {
        // Not before the end of a show recorded just before it (that one keeps its last minutes).
        val previousEnd = others.filter { it.id != r.id && it.stop <= r.start && it.stop > r.start - Recording.EARLY_SEC }.maxOfOrNull { it.stop }
        return maxOf(r.start - Recording.EARLY_SEC, previousEnd ?: Long.MIN_VALUE)
    }
    val begin = beginOf(recording)
    val nextBegin = others.filter { it.start >= recording.stop }.minOfOrNull { beginOf(it) }
    val end = minOf(recording.stop + Recording.LATE_SEC, nextBegin ?: Long.MAX_VALUE).coerceAtLeast(recording.stop)
    return begin to end
}

/** The pending recording [recording] can't go with: the account has one stream, so one at a time. */
internal fun conflictWith(recording: Recording, all: List<Recording>): Recording? =
    all.firstOrNull { it.pending && it.id != recording.id && it.start < recording.stop && recording.start < it.stop }

/**
 * Recordings on this device: scheduled with exact alarms (also after a reboot) and recorded by
 * [RecordingService]. While one runs, watching waits when the account has a single stream.
 */
class RecordingStore(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val file = File(app.filesDir, "recordings.json")
    private val serializer = ListSerializer(Recording.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    private val _recordings = MutableStateFlow(recover(read()))
    val recordings: StateFlow<List<Recording>> = _recordings.asStateFlow()

    /** Streams the account may use at once (known once a recording has started; 1 until then). */
    private val streams = MutableStateFlow(1)

    private val _active = MutableStateFlow<Recording?>(null)
    /** The recording going on now, if any. */
    val active: StateFlow<Recording?> = _active.asStateFlow()

    private val _blocks = MutableStateFlow(false)
    /** True while a recording holds the account's only stream: nothing else may play. */
    val blocksWatching: StateFlow<Boolean> = _blocks.asStateFlow()

    private fun setActive(recording: Recording?) {
        _active.value = recording
        _blocks.value = recording != null && streams.value <= 1
    }

    val directory: File
        get() = (app.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: app.filesDir).resolve("Recordings").apply { mkdirs() }

    fun get(id: String): Recording? = _recordings.value.firstOrNull { it.id == id }

    fun find(streamId: Int, start: Long): Recording? = get("$streamId@$start")

    fun windowOf(recording: Recording): Pair<Long, Long> = windowOf(recording, _recordings.value)

    /**
     * Records [recording] when it's on (now, if it already is). Fails when it overlaps another
     * recording, with that one's title.
     */
    fun schedule(recording: Recording): Result<Recording> {
        conflictWith(recording, _recordings.value)?.let {
            return Result.failure(IllegalStateException("It overlaps “${it.title}” on ${it.channel.name}, which is already being recorded – one at a time on your account."))
        }
        val scheduled = recording.copy(state = RecordingState.SCHEDULED, error = null)
        val now = System.currentTimeMillis() / 1000
        if (windowOf(scheduled, _recordings.value + scheduled).second <= now) return Result.failure(IllegalStateException("It's already over."))
        change { list -> list.filterNot { it.id == scheduled.id } + scheduled }
        val (begin, _) = windowOf(scheduled)
        if (begin <= now) start(scheduled.id) else alarm(scheduled)
        return Result.success(scheduled)
    }

    /** Stops a recording going on (what's recorded stays) or drops a scheduled one. */
    fun cancel(id: String) {
        val recording = get(id) ?: return
        when (recording.state) {
            RecordingState.RECORDING -> runCatching { app.startService(RecordingService.stopIntent(app)) }
            RecordingState.SCHEDULED -> {
                unalarm(recording)
                change { list -> list.filterNot { it.id == id } }
            }
            else -> Unit
        }
    }

    /** Stops the recording going on, if any. */
    fun stopActive() {
        _active.value?.let { cancel(it.id) }
    }

    /** Removes a finished recording and its file. */
    fun delete(id: String) {
        val recording = get(id) ?: return
        if (recording.state == RecordingState.RECORDING) return
        if (recording.state == RecordingState.SCHEDULED) unalarm(recording)
        recording.file?.let { scope.launch(Dispatchers.IO) { File(it).delete() } }
        change { list -> list.filterNot { it.id == id } }
    }

    private val _converting = MutableStateFlow<Map<String, Conversion>>(emptyMap())
    /** Recordings being converted to MP4, with how far along. */
    val converting: StateFlow<Map<String, Conversion>> = _converting.asStateFlow()

    private val _conversionErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Why the last conversion of a recording didn't work (until it's tried again). */
    val conversionErrors: StateFlow<Map<String, String>> = _conversionErrors.asStateFlow()

    /**
     * Turns a finished recording into an MP4 (for sharing; it plays here and on the TV just the
     * same): copying picture and sound into it first, encoding them anew when that doesn't work.
     * The .ts is replaced once the MP4 is done, so it takes no extra space afterwards.
     */
    suspend fun convertToMp4(id: String): Result<Recording> {
        val recording = get(id) ?: return Result.failure(IllegalStateException("It isn't on the phone any more"))
        if (recording.isMp4) return Result.success(recording)
        val ts = RecordingExport.fileOf(recording) ?: return Result.failure(IllegalStateException("Only a finished recording can be converted"))
        if (id in _converting.value) return Result.failure(IllegalStateException("It's being converted already"))
        if ((ts.parentFile?.usableSpace ?: 0) < ts.length() + (200L shl 20)) {
            return Result.failure(IllegalStateException("Not enough space: it needs about ${formatSize(ts.length())} free for a while"))
        }
        _conversionErrors.update { it - id }
        _converting.update { it + (id to Conversion(0, reencoding = false)) }
        // Keeps the app going while it converts (re-encoding an hour takes a while), with progress.
        ConvertService.start(app)
        return try {
            val part = File(ts.parentFile, ts.nameWithoutExtension + ".converting.mp4")
            val tracks = Mp4Converter.describeTracks(app, ts)
            val video = Mp4Converter.videoOf(tracks)
            // The sound this phone can decode (often AC3 rather than the first track, MP2).
            val sound = Mp4Converter.soundToKeep(tracks).getOrElse { error ->
                _conversionErrors.update { it + (id to "MP4 didn't work: ${error.message}") }
                return Result.failure(error)
            }
            // Picture copied, sound copied or made AAC: copes with what TV recordings hold.
            val quick = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()[Job]
                runCatching {
                    TsToMp4(sound).convert(ts, part, onProgress = { p -> _converting.update { it + (id to Conversion(p, false)) } }, cancelled = { job?.isActive == false })
                    part
                }.onFailure { part.delete() }
            }
            val result = if (quick.isSuccess) {
                quick
            } else {
                _converting.update { it + (id to Conversion(0, reencoding = true)) }
                Mp4Converter.convert(app, ts, part, reencode = true, video, sound) { p -> _converting.update { it + (id to Conversion(p, true)) } }
                    .recoverCatching { slow ->
                        throw IllegalStateException(
                            "${slow.message}. Copying first: ${quick.exceptionOrNull()?.message}. Tracks: ${Mp4Converter.label(tracks).ifBlank { "unknown" }}",
                        )
                    }
            }
            result.map { converted(id, ts, it) }
                .onFailure { error -> _conversionErrors.update { it + (id to "MP4 didn't work: ${error.message}") } }
        } finally {
            _converting.update { it - id }
        }
    }

    /** The MP4 ([part]) is done: it takes the place of the .ts. */
    internal fun converted(id: String, ts: File, part: File): Recording {
        val mp4 = File(ts.parentFile, ts.nameWithoutExtension + ".mp4")
        mp4.delete()
        check(part.renameTo(mp4)) { "Couldn't save the MP4" }
        ts.delete()
        update(id) { it.copy(file = mp4.absolutePath, bytes = mp4.length()) }
        return get(id)!!
    }

    fun savePosition(id: String, positionMs: Long) = update(id) { it.copy(positionMs = positionMs) }

    /** Puts every scheduled recording on the alarm clock (on start and after a reboot). */
    fun reschedule() {
        val now = System.currentTimeMillis() / 1000
        _recordings.value.filter { it.state == RecordingState.SCHEDULED }.forEach { r ->
            val (begin, end) = windowOf(r)
            when {
                end <= now -> update(r.id) {
                    if (it.bytes > 0) it.copy(state = RecordingState.DONE)
                    else it.copy(state = RecordingState.FAILED, error = "Missed – the phone was off or the app was stopped")
                }
                begin <= now -> start(r.id)
                else -> alarm(r)
            }
        }
    }

    private val startFailures = HashMap<String, Int>()

    /** Its time has come (alarm): the service records it. */
    fun start(id: String) {
        val recording = get(id)?.takeIf { it.state == RecordingState.SCHEDULED } ?: return
        runCatching { ContextCompat.startForegroundService(app, RecordingService.startIntent(app, id)) }
            .onSuccess { startFailures.remove(id) }
            .onFailure { error ->
                // Not allowed from the background right now (the app was started by something
                // else): an exact alarm in a moment is. Given up on if that doesn't work either.
                val failures = (startFailures[id] ?: 0) + 1
                startFailures[id] = failures
                if (failures <= 2) {
                    alarm(recording)
                } else {
                    update(id) { it.copy(state = RecordingState.FAILED, error = "Android didn't let it start (${error.javaClass.simpleName})") }
                    RecordingNotifications.finished(app, get(id) ?: recording)
                }
            }
    }

    // --- Called by RecordingService ---

    internal fun began(id: String, file: File, streamsOnAccount: Int?) {
        if (streamsOnAccount != null && streamsOnAccount > 0) streams.value = streamsOnAccount
        val now = System.currentTimeMillis() / 1000
        update(id) {
            it.copy(
                state = RecordingState.RECORDING,
                file = file.absolutePath,
                recordedFrom = it.recordedFrom ?: now,
                error = null,
            )
        }
        setActive(get(id))
    }

    internal fun progress(id: String, bytes: Long) {
        val now = System.currentTimeMillis() / 1000
        update(id, persist = false) { it.copy(bytes = bytes, recordedUntil = now) }
        if (_active.value?.id == id) _active.value = get(id)
    }

    internal fun ended(id: String, error: String?) {
        val now = System.currentTimeMillis() / 1000
        update(id) {
            val size = it.file?.let { path -> File(path).length() } ?: 0
            if (size > 0) it.copy(state = RecordingState.DONE, bytes = size, recordedUntil = now, error = error)
            else it.copy(state = RecordingState.FAILED, bytes = 0, error = error ?: "Nothing was recorded")
        }
        if (_active.value?.id == id) setActive(null)
    }

    // --- Storage ---

    private fun update(id: String, persist: Boolean = true, transform: (Recording) -> Recording) =
        change(persist) { list -> list.map { if (it.id == id) transform(it) else it } }

    private fun change(persist: Boolean = true, transform: (List<Recording>) -> List<Recording>) {
        _recordings.update { list -> transform(list).sortedBy { it.start } }
        if (persist) {
            val snapshot = _recordings.value
            scope.launch(Dispatchers.IO) { synchronized(file) { runCatching { file.writeText(json.encodeToString(serializer, snapshot)) } } }
        }
    }

    private fun read(): List<Recording> =
        runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())

    /**
     * After the app was stopped mid-recording (nothing records when the process starts): one whose
     * time isn't up goes on (into the same file), the others are kept as they got.
     */
    private fun recover(list: List<Recording>): List<Recording> {
        val now = System.currentTimeMillis() / 1000
        return list.map { r ->
            if (r.state != RecordingState.RECORDING) return@map r
            val (_, end) = windowOf(r, list)
            when {
                end > now -> r.copy(state = RecordingState.SCHEDULED)
                r.bytes > 0 || (r.file != null && File(r.file).length() > 0) -> r.copy(state = RecordingState.DONE)
                else -> r.copy(state = RecordingState.FAILED, error = "The app was stopped")
            }
        }
    }

    // --- Alarms ---

    private fun alarmIntent(recording: Recording, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            app,
            ("rec" + recording.id).hashCode(),
            Intent(app, RecordingReceiver::class.java).setAction(ACTION_START).putExtra(EXTRA_ID, recording.id),
            flags or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun alarm(recording: Recording) {
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        val intent = alarmIntent(recording, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        val at = maxOf(windowOf(recording).first * 1000, System.currentTimeMillis() + 1_000)
        runCatching {
            // An exact alarm also lets the app start recording from the background.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            } else {
                alarms.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000, intent)
            }
        }
    }

    private fun unalarm(recording: Recording) {
        val intent = alarmIntent(recording, PendingIntent.FLAG_NO_CREATE) ?: return
        app.getSystemService(AlarmManager::class.java)?.cancel(intent)
    }

    companion object {
        const val ACTION_START = "com.mwalczak.player.RECORD"
        const val EXTRA_ID = "id"
    }
}

/** A recording's alarm went off. */
class RecordingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RecordingStore.ACTION_START) return
        val recordings = (context.applicationContext as PlayerApp).container.recordings
        intent.getStringExtra(RecordingStore.EXTRA_ID)?.let(recordings::start)
    }
}

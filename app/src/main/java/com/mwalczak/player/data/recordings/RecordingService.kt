package com.mwalczak.player.data.recordings

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mwalczak.player.MainActivity
import com.mwalczak.player.R
import com.mwalczak.player.appContainer
import com.mwalczak.player.data.ServerUrls
import com.mwalczak.player.data.StreamFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Records one show at a time, in the foreground (with a notification and Stop), so it goes on
 * with the screen off and the app closed.
 */
class RecordingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var current: Recording? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val store = appContainer.recordings
        // Started with startForegroundService: it must be in the foreground right away.
        goForeground(RecordingNotifications.ongoing(this, current, current?.bytes ?: 0))
        when (intent?.action) {
            ACTION_STOP -> if (job?.isActive == true) job?.cancel() else finish()
            ACTION_START -> {
                val recording = intent.getStringExtra(EXTRA_ID)?.let(store::get)
                when {
                    recording == null || recording.state != RecordingState.SCHEDULED -> if (job?.isActive != true) finish()
                    recording.id == current?.id -> Unit
                    else -> {
                        val previous = job
                        job = scope.launch {
                            // The next show takes over (one stream at a time).
                            previous?.cancelAndJoin()
                            record(recording)
                        }
                    }
                }
            }
            else -> if (job?.isActive != true) finish()
        }
        return START_NOT_STICKY
    }

    private suspend fun record(recording: Recording) {
        val me = currentCoroutineContext()[Job]
        val container = appContainer
        val store = container.recordings
        val (_, end) = store.windowOf(recording)
        val power = getSystemService(PowerManager::class.java)
        val wake = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BunnyPlayer:recording")
        @Suppress("DEPRECATION")
        val wifi = getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BunnyPlayer:recording")
        wake?.acquire(maxOf(end * 1000 - System.currentTimeMillis(), 0) + TimeUnit.MINUTES.toMillis(10))
        runCatching { wifi?.acquire() }
        current = recording
        var reported: Recording = recording
        try {
            val creds = container.profiles.get(recording.profileId)?.credentials ?: container.settings.currentCredentials()
            if (creds == null) {
                store.ended(recording.id, "Not signed in")
                return
            }
            val streams = withTimeoutOrNull(10_000) { runCatching { container.xtream.authenticate(creds).maxConnections }.getOrNull() }
            val file = recording.file?.let(::File) ?: File(store.directory, fileName(recording))
            store.began(recording.id, file, streams)
            reported = store.get(recording.id) ?: recording
            goForeground(RecordingNotifications.ongoing(this, reported, reported.bytes))
            // The player here lets go of the account's only stream first.
            if (store.blocksWatching.value) delay(1_500)
            val http = container.httpClient.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()
            val outcome = Recorder(http).record(ServerUrls.liveStream(creds, recording.channel.streamId, StreamFormat.TS), file, end * 1000) { bytes ->
                store.progress(recording.id, bytes)
                store.get(recording.id)?.let { NotificationManagerCompat.from(this).notifyIfAllowed(this, ONGOING_ID, RecordingNotifications.ongoing(this, it, bytes)) }
            }
            store.ended(recording.id, outcome.message)
        } catch (e: CancellationException) {
            store.ended(recording.id, null) // stopped: what's recorded stays
            throw e
        } catch (e: Exception) {
            store.ended(recording.id, e.message ?: e.javaClass.simpleName)
        } finally {
            if (wake?.isHeld == true) wake.release()
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            current = null
            store.get(recording.id)?.let { RecordingNotifications.finished(this, it) }
            if (job === me) finish()
        }
    }

    private fun goForeground(notification: Notification) {
        runCatching {
            ServiceCompat.startForeground(
                this,
                ONGOING_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        }
    }

    private fun finish() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "com.mwalczak.player.RECORDING_START"
        private const val ACTION_STOP = "com.mwalczak.player.RECORDING_STOP"
        private const val EXTRA_ID = "id"
        private const val ONGOING_ID = 0x7ec0

        fun startIntent(context: Context, id: String): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_START).putExtra(EXTRA_ID, id)

        fun stopIntent(context: Context): Intent = Intent(context, RecordingService::class.java).setAction(ACTION_STOP)

        /** "2026-11-29 2000 Show title – Channel.ts" */
        internal fun fileName(recording: Recording): String {
            val date = SimpleDateFormat("yyyy-MM-dd HHmm", Locale.ROOT).format(Date(recording.start * 1000))
            val name = "$date ${recording.title} – ${recording.channel.name}".replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(120)
            return "$name.ts"
        }
    }
}

/** "1.4 GB", "350 MB" */
fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "${bytes shr 20} MB"
    else -> "${bytes shr 10} KB"
}

/** "1 h 05 min", "42 min" */
fun formatDuration(seconds: Long): String {
    val minutes = seconds / 60
    return if (minutes >= 60) "${minutes / 60} h %02d min".format(minutes % 60) else "$minutes min"
}

private fun NotificationManagerCompat.notifyIfAllowed(context: Context, id: Int, notification: Notification) {
    if (Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return
    runCatching { notify(id, notification) }
}

internal object RecordingNotifications {
    private const val ONGOING = "recording"
    private const val DONE = "recorded"

    /** Opens the app on Recordings. */
    private fun openRecordings(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        "recordings".hashCode(),
        Intent(Intent.ACTION_VIEW, Uri.parse("bunnyplayer://recordings"), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun channels(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(NotificationChannelCompat.Builder(ONGOING, NotificationManagerCompat.IMPORTANCE_LOW).setName("Recording now").build())
        manager.createNotificationChannel(NotificationChannelCompat.Builder(DONE, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("Finished recordings").build())
    }

    fun ongoing(context: Context, recording: Recording?, bytes: Long): Notification {
        channels(context)
        val time = DateFormat.getTimeInstance(DateFormat.SHORT)
        val stop = PendingIntent.getService(context, "stop-recording".hashCode(), RecordingService.stopIntent(context), PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(context, ONGOING)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openRecordings(context))
        if (recording == null) return builder.setContentTitle("Starting a recording…").build()
        val until = context.appContainer.recordings.windowOf(recording).second
        return builder
            .setContentTitle("● Recording: ${recording.title}")
            .setContentText("${recording.channel.name} · until ${time.format(Date(until * 1000))} · ${formatSize(bytes)}")
            .addAction(0, "Stop", stop)
            .build()
    }

    fun finished(context: Context, recording: Recording) {
        channels(context)
        val ok = recording.state == RecordingState.DONE
        val text = listOfNotNull(
            recording.channel.name,
            formatDuration(recording.recordedSeconds).takeIf { ok },
            formatSize(recording.bytes).takeIf { ok },
            recording.error,
        ).joinToString(" · ")
        val notification = NotificationCompat.Builder(context, DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (ok) "Recorded: ${recording.title}" else "Not recorded: ${recording.title}")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openRecordings(context))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notifyIfAllowed(context, recording.id.hashCode(), notification)
    }
}

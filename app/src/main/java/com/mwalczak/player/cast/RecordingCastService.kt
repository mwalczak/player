package com.mwalczak.player.cast

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Keeps the phone serving a recording to the TV while it plays there, also with the screen off:
 * a notification with Stop, and done by itself once the TV has stopped playing it.
 */
class RecordingCastService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        val device = intent?.getStringExtra(EXTRA_HOST)?.let { RemoteDevice(intent.getStringExtra(EXTRA_NAME).orEmpty(), it, intent.getIntExtra(EXTRA_PORT, 0)) }
        val path = intent?.getStringExtra(EXTRA_PATH)
        goForeground(notification(device?.name, intent?.getStringExtra(EXTRA_TITLE)))
        when {
            intent?.action == ACTION_STOP -> {
                // Told from the app's scope: this service is gone a moment later.
                device?.let { appContainer.appScope.launch { appContainer.remote.command(it, "stop") } }
                finish()
            }
            id == null || device == null || path == null -> finish()
            else -> watch(id, device, path)
        }
        return START_NOT_STICKY
    }

    private fun watch(id: String, device: RemoteDevice, path: String) {
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BunnyPlayer:cast")
                ?.apply { acquire(TimeUnit.HOURS.toMillis(6)) }
            @Suppress("DEPRECATION")
            wifi = getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BunnyPlayer:cast")
                ?.apply { runCatching { acquire() } }
        }
        watch?.cancel()
        watch = scope.launch {
            var misses = 0
            var position = -1L
            delay(15_000) // the TV opens it first
            while (true) {
                val status = appContainer.remote.status(device).getOrNull()
                if (status?.recordingPath == path) {
                    misses = 0
                    if (status.positionMs >= 0) position = status.positionMs
                } else if (++misses >= 3) {
                    break
                }
                delay(5_000)
            }
            // Next time it goes on where the TV got to.
            if (position > 0) appContainer.recordings.savePosition(id, position)
            finish()
        }
    }

    private fun notification(tv: String?, title: String?): Notification {
        val manager = NotificationManagerCompat.from(this)
        manager.createNotificationChannel(NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW).setName("Recording on the TV").build())
        val open = PendingIntent.getActivity(
            this,
            "recordings".hashCode(),
            Intent(Intent.ACTION_VIEW, Uri.parse("bunnyplayer://recordings"), this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            "stop-cast".hashCode(),
            Intent(this, RecordingCastService::class.java).setAction(ACTION_STOP).apply { lastDevice?.let { putDevice(it) } },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (title != null) "On ${tv ?: "the TV"}: $title" else "Playing a recording on the TV")
            .setContentText("Sent from this phone – keep it on the same Wi-Fi")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun goForeground(notification: Notification) {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        }
    }

    private fun finish() {
        watch?.cancel()
        appContainer.recordingServer.stop()
        if (wake?.isHeld == true) wake?.release()
        runCatching { if (wifi?.isHeld == true) wifi?.release() }
        lastDevice = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "com.mwalczak.player.CAST_RECORDING_STOP"
        private const val EXTRA_ID = "id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "device"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val CHANNEL = "cast-recording"
        private const val NOTIFICATION_ID = 0x7ec1

        /** The TV it plays on, for the notification's Stop. */
        @Volatile private var lastDevice: RemoteDevice? = null

        private fun Intent.putDevice(device: RemoteDevice): Intent =
            putExtra(EXTRA_NAME, device.name).putExtra(EXTRA_HOST, device.host).putExtra(EXTRA_PORT, device.port)

        fun start(context: Context, id: String, title: String, path: String, device: RemoteDevice) {
            lastDevice = device
            val intent = Intent(context, RecordingCastService::class.java)
                .putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PATH, path)
                .putDevice(device)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        /** Stops serving (the TV was told to stop already). */
        fun stop(context: Context) {
            lastDevice = null
            runCatching { context.startService(Intent(context, RecordingCastService::class.java).setAction(ACTION_STOP)) }
        }
    }
}

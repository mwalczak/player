package com.mwalczak.player.data.recordings

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mwalczak.player.R
import com.mwalczak.player.appContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * In the foreground while recordings are converted to MP4 (the work itself runs in the app), so
 * leaving the app doesn't stop it; shows how far along it is and goes away when it's done.
 */
class ConvertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(notification(null, null))
        if (watch?.isActive != true) {
            watch = scope.launch {
                val store = appContainer.recordings
                store.converting.collect { converting ->
                    val (id, conversion) = converting.entries.firstOrNull()?.toPair() ?: run {
                        ServiceCompat.stopForeground(this@ConvertService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@collect
                    }
                    // Its own notification, updated in place.
                    goForeground(notification(store.get(id)?.title, conversion))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(title: String?, conversion: Conversion?): Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW).setName("Converting recordings").build(),
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (title != null) "Converting to MP4: $title" else "Converting to MP4…")
            .setContentText(if (conversion?.reencoding == true) "Encoding anew – this takes a while" else null)
            .setProgress(100, conversion?.percent ?: 0, conversion == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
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

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "converting"
        private const val NOTIFICATION_ID = 0x7ec2

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ConvertService::class.java)) }
        }
    }
}

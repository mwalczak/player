package com.mwalczak.player.ui.common

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mwalczak.player.AppContainer
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.recordings.Recording
import com.mwalczak.player.data.recordings.RecordingState
import com.mwalczak.player.data.reminders.Reminder
import java.text.DateFormat
import java.util.Date

/** A show that hasn't started yet, to set (or remove) a reminder for. */
data class Show(val channel: Channel, val title: String, val start: Long, val stop: Long)

/** A TV (Android TV, Google TV): no recording there for now, it's for phones and tablets. */
@Composable
fun rememberIsTv(): Boolean {
    val context = LocalContext.current
    return remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
}

/** "⏺" when the show on [streamId] at [start] is (to be) recorded, "🔔" with a reminder, else null. */
fun showMark(reminders: List<Reminder>, recordings: List<Recording>, streamId: Int, start: Long): String? = when {
    recordings.any { it.channel.streamId == streamId && it.start == start && it.state != RecordingState.FAILED } -> "⏺"
    reminders.any { it.channel.streamId == streamId && it.start == start } -> "🔔"
    else -> null
}

/** Records [recording] (now if it's on), saying how it went. */
fun record(container: AppContainer, context: android.content.Context, recording: Recording) {
    val time = DateFormat.getTimeInstance(DateFormat.SHORT)
    container.recordings.schedule(recording.copy(profileId = container.profiles.current.id))
        .onSuccess {
            val (begin, end) = container.recordings.windowOf(it)
            val now = System.currentTimeMillis() / 1000
            Toast.makeText(
                context,
                if (begin <= now) "Recording ${it.title} until ${time.format(Date(end * 1000))}"
                else "${it.title} will be recorded at ${time.format(Date(it.start * 1000))} (from ${time.format(Date(begin * 1000))}, until ${time.format(Date(end * 1000))})",
                Toast.LENGTH_LONG,
            ).show()
        }
        .onFailure { Toast.makeText(context, "Not recorded: ${it.message}", Toast.LENGTH_LONG).show() }
}

/** True when a reminder is set for the show on [streamId] starting at [start]. */
@Composable
fun hasReminder(container: AppContainer, streamId: Int, start: Long): Boolean {
    val reminders by container.reminders.reminders.collectAsStateWithLifecycle()
    return reminders.any { it.channel.streamId == streamId && it.start == start }
}

/**
 * For a show that hasn't started: "Remind me" (shortly before the start, with Watch) or "Switch
 * automatically" (at the start), or removing the reminder that is set. On a phone or tablet also
 * recording it (one that's on: from now to its end), or cancelling that.
 */
@Composable
fun ReminderDialog(container: AppContainer, show: Show, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val reminders by container.reminders.reminders.collectAsStateWithLifecycle()
    val recordings by container.recordings.recordings.collectAsStateWithLifecycle()
    val existing = reminders.firstOrNull { it.channel.streamId == show.channel.streamId && it.start == show.start }
    val recording = recordings.firstOrNull { it.channel.streamId == show.channel.streamId && it.start == show.start && it.pending }
    val time = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val shortTime = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val now = remember { System.currentTimeMillis() / 1000 }
    val upcoming = show.start > now
    val canRecord = !rememberIsTv() && show.stop > now
    // Reminders go off as notifications when the app is closed (Android 13+ asks first).
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun set(autoSwitch: Boolean) {
        container.reminders.set(Reminder(show.channel, show.title, show.start, show.stop, autoSwitch))
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        Toast.makeText(
            context,
            if (autoSwitch) "Will switch to ${show.channel.name} when ${show.title} starts" else "You'll be reminded 2 min before ${show.title}",
            Toast.LENGTH_LONG,
        ).show()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(show.title) },
        text = {
            Column {
                Text("${time.format(Date(show.start * 1000))} – ${shortTime.format(Date(show.stop * 1000))} on ${show.channel.name}")
                if (recording != null) {
                    Text(
                        if (recording.state == RecordingState.RECORDING) "Recording now." else "Will be recorded.",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (existing != null) {
                    Text(
                        if (existing.autoSwitch) "Set to switch to it when it starts." else "Reminder set for 2 min before.",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (canRecord) {
                    if (recording == null) {
                        TextButton(
                            onClick = {
                                record(container, context, Recording(show.channel, show.title, show.start, show.stop))
                                if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                onDismiss()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.FiberManualRecord, null, tint = RecordRed)
                            Text(if (upcoming) "  Record it" else "  Record from now to the end")
                        }
                    } else {
                        TextButton(onClick = { container.recordings.cancel(recording.id); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Stop, null)
                            Text(if (recording.state == RecordingState.RECORDING) "  Stop recording (keep what's recorded)" else "  Don't record it")
                        }
                    }
                }
                if (upcoming) {
                    TextButton(onClick = { set(autoSwitch = false) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Notifications, null)
                        Text("  Remind me 2 min before")
                    }
                    TextButton(onClick = { set(autoSwitch = true) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Autorenew, null)
                        Text("  Switch to it when it starts")
                    }
                }
                if (existing != null) {
                    TextButton(onClick = { container.reminders.remove(existing); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.NotificationsOff, null)
                        Text("  Remove the reminder")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The red of the record button and mark. */
val RecordRed = androidx.compose.ui.graphics.Color(0xFFE53935)

/** Recording a channel without a guide entry: for a while from now. */
@Composable
fun RecordNowDialog(container: AppContainer, channel: Channel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Record ${channel.name}") },
        text = {
            Column {
                Text("There's no guide entry for what's on, so pick how long.")
                listOf(30, 60, 120, 180).forEach { minutes ->
                    TextButton(
                        onClick = {
                            val now = System.currentTimeMillis() / 1000
                            record(container, context, Recording(channel, "${channel.name} ${time.format(Date(now * 1000))}", now, now + minutes * 60L))
                            if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.FiberManualRecord, null, tint = RecordRed)
                        Text(if (minutes < 60) "  $minutes min" else "  ${minutes / 60} h")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

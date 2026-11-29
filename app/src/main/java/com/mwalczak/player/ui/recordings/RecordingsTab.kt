package com.mwalczak.player.ui.recordings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mwalczak.player.AppContainer
import com.mwalczak.player.data.recordings.Recording
import com.mwalczak.player.data.recordings.RecordingExport
import com.mwalczak.player.data.recordings.RecordingState
import com.mwalczak.player.data.recordings.formatDuration
import com.mwalczak.player.data.recordings.formatSize
import com.mwalczak.player.ui.Actions
import com.mwalczak.player.ui.common.CardShape
import com.mwalczak.player.ui.common.ChannelLogo
import com.mwalczak.player.ui.common.RecordRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Recordings on this device: the one going on, the ones to come, and the ones to watch. */
@Composable
fun RecordingsTab(container: AppContainer, actions: Actions) {
    val recordings by container.recordings.recordings.collectAsStateWithLifecycle()
    val active by container.recordings.active.collectAsStateWithLifecycle()
    val dateTime = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    var deleting by remember { mutableStateOf<Recording?>(null) }
    val context = LocalContext.current

    // "Save to a folder…": the system picker (Downloads, an SD card, or a cloud app's folder).
    var saving by remember { mutableStateOf<Recording?>(null) }
    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(RecordingExport.MIME)) { uri ->
        val recording = saving ?: return@rememberLauncherForActivityResult
        saving = null
        if (uri == null) return@rememberLauncherForActivityResult
        Toast.makeText(context, "Saving ${recording.title} (${formatSize(recording.bytes)})…", Toast.LENGTH_SHORT).show()
        // Goes on if this screen is left; a few GB take a while.
        container.appScope.launch {
            RecordingExport.copyTo(context, recording, uri)
                .onSuccess { Toast.makeText(context, "Saved: ${recording.title}", Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, "Not saved: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }
    fun share(recording: Recording) {
        val intent = RecordingExport.shareIntent(context, recording)
        if (intent == null) {
            Toast.makeText(context, "The recording isn't on the phone any more", Toast.LENGTH_LONG).show()
            return
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Toast.makeText(context, "No app to share it with", Toast.LENGTH_LONG).show() }
    }

    val scheduled = recordings.filter { it.state == RecordingState.SCHEDULED }
    val recorded = recordings.filter { it.state == RecordingState.DONE || it.state == RecordingState.FAILED }.sortedByDescending { it.start }
    // Space on the phone, worked out off the main thread.
    val free by produceState(-1L, recordings.size) { value = withContext(Dispatchers.IO) { container.recordings.directory.usableSpace } }
    val used = recordings.sumOf { it.bytes }
    val tv by container.remote.target.collectAsStateWithLifecycle()

    deleting?.let { recording ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete “${recording.title}”?") },
            text = { Text(if (recording.bytes > 0) "Frees ${formatSize(recording.bytes)} on this device." else "It's removed from the list.") },
            confirmButton = { TextButton(onClick = { container.recordings.delete(recording.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Column {
            Text(
                buildString {
                    append("Saved on this device")
                    if (used > 0) append(" · ${formatSize(used)} used")
                    if (free >= 0) append(" · ${formatSize(free)} free")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // With a TV picked (cast button), a recording plays there.
            tv?.let {
                Text("Tap a recording to play it on ${it.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        } }
        active?.let { recording ->
            item(key = "active") {
                val end = container.recordings.windowOf(recording).second
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer, CardShape).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.FiberManualRecord, null, tint = RecordRed)
                        Text("Recording now", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    Text(recording.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
                    Text(
                        "${recording.channel.name} · until ${time.format(Date(end * 1000))} · ${formatSize(recording.bytes)}",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        "Watching live waits until it ends (one stream on your account); you can watch the recording from its start.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { actions.openRecording(recording.id) }, enabled = recording.bytes > 0) { Text("Watch from the start") }
                        OutlinedButton(onClick = { container.recordings.cancel(recording.id) }) { Text("Stop") }
                    }
                }
            }
        }
        if (scheduled.isNotEmpty()) {
            item { Header("Scheduled") }
            items(scheduled, key = { "s-${it.id}" }) { recording ->
                val (begin, end) = container.recordings.windowOf(recording)
                RecordingRow(
                    recording,
                    icon = { Icon(Icons.Default.Schedule, null, tint = MaterialTheme.colorScheme.primary) },
                    detail = "${dateTime.format(Date(recording.start * 1000))} · ${recording.channel.name}",
                    note = "Records ${time.format(Date(begin * 1000))} – ${time.format(Date(end * 1000))}",
                    onClick = null,
                    menu = listOf("Don't record it" to { container.recordings.cancel(recording.id) }),
                )
            }
        }
        item { Header("Recorded") }
        if (recorded.isEmpty()) {
            item {
                Text(
                    "Nothing recorded yet. Long-press a show in the TV guide (or tap ● while watching) to record it – " +
                        "the phone must be on and online at the time. Watching waits while it records, since your account has one stream.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }
        items(recorded, key = { "r-${it.id}" }) { recording ->
            val ok = recording.state == RecordingState.DONE
            RecordingRow(
                recording,
                icon = {
                    Icon(
                        if (ok) Icons.Default.PlayArrow else Icons.Default.FiberManualRecord,
                        null,
                        tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                },
                detail = listOfNotNull(
                    dateTime.format(Date((recording.recordedFrom ?: recording.start) * 1000)),
                    recording.channel.name,
                    formatDuration(recording.recordedSeconds).takeIf { ok },
                    formatSize(recording.bytes).takeIf { ok },
                ).joinToString(" · "),
                note = recording.error,
                onClick = if (ok) ({ actions.openRecording(recording.id) }) else null,
                menu = listOfNotNull(
                    ("Share…" to { share(recording) }).takeIf { ok },
                    ("Save to a folder…" to {
                        saving = recording
                        saveTo.launch(RecordingExport.fileName(recording))
                    }).takeIf { ok },
                    "Delete" to { deleting = recording },
                ),
            )
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
    )
}

@Composable
private fun RecordingRow(
    recording: Recording,
    icon: @Composable () -> Unit,
    detail: String,
    note: String?,
    onClick: (() -> Unit)?,
    menu: List<Pair<String, () -> Unit>>,
) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer, CardShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ChannelLogo(recording.channel.icon, Modifier.size(40.dp))
        Column(Modifier.weight(1f)) {
            Text(recording.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (note != null) {
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        icon()
        Box {
            IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "More for ${recording.title}") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                menu.forEach { (label, action) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        leadingIcon = {
                            when (label) {
                                "Delete" -> Icon(Icons.Default.Delete, null)
                                "Share…" -> Icon(Icons.Default.Share, null)
                                "Save to a folder…" -> Icon(Icons.Default.DriveFileMove, null)
                            }
                        },
                        onClick = { open = false; action() },
                    )
                }
            }
        }
    }
}

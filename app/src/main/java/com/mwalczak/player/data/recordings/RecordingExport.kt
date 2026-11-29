package com.mwalczak.player.data.recordings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Getting a recording off the app: to another app (cloud storage, messengers) or a folder. */
object RecordingExport {

    /** The recording's file, when it's finished and still there. */
    fun fileOf(recording: Recording): File? =
        recording.file?.let(::File)?.takeIf { recording.state == RecordingState.DONE && it.exists() && it.length() > 0 }

    /** "Share" sheet for [recording]: Google Drive, Dropbox, OneDrive… whatever is on the phone. */
    fun shareIntent(context: Context, recording: Recording): Intent? {
        val file = fileOf(recording) ?: return null
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeOf(file))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, recording.title)
            .putExtra(Intent.EXTRA_TITLE, recording.title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Lets the app picked read it (the chooser passes the grant on).
        send.clipData = ClipData.newRawUri(recording.title, uri)
        return Intent.createChooser(send, "Share “${recording.title}”")
    }

    /** Copies [recording] to [target] (a document picked by the user). Returns the bytes copied. */
    suspend fun copyTo(context: Context, recording: Recording, target: Uri): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val file = fileOf(recording) ?: error("The recording isn't on the phone any more")
            val output = context.contentResolver.openOutputStream(target, "w") ?: error("Can't write there")
            output.use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
        }
    }

    /** The name it gets elsewhere, e.g. "2026-11-29 2000 News – TVN24.ts". */
    fun fileName(recording: Recording): String = fileOf(recording)?.name ?: RecordingService.fileName(recording)

    const val MIME = "video/mp2t"
    const val MP4 = "video/mp4"

    /** What kind of video a recording file is: MP4 once converted, MPEG-TS as recorded. */
    fun mimeOf(file: File): String = if (file.name.endsWith(".mp4", ignoreCase = true)) MP4 else MIME
}

package com.mwalczak.player.data.recordings

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * Turns a recorded MPEG-TS file into an MP4 that plays everywhere (Google Drive's preview, Photos,
 * other phones): the picture is copied as it is, the sound too unless MP4 can't hold it (then AAC).
 */
@OptIn(UnstableApi::class)
object Mp4Converter {

    /** Writes [input] as MP4 to [output]; [onProgress] gets 0–100. */
    suspend fun convert(context: Context, input: File, output: File, onProgress: (Int) -> Unit): Result<File> = withContext(Dispatchers.Main) {
        output.delete()
        val transformer = Transformer.Builder(context.applicationContext).build()
        val progress = launch {
            val holder = ProgressHolder()
            while (true) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                delay(500)
            }
        }
        try {
            suspendCancellableCoroutine { continuation ->
                transformer.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (continuation.isActive) continuation.resume(Result.success(output))
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (continuation.isActive) continuation.resume(Result.failure(IllegalStateException(describe(exportException), exportException)))
                    }
                })
                continuation.invokeOnCancellation { transformer.cancel() }
                transformer.start(MediaItem.fromUri(Uri.fromFile(input)), output.absolutePath)
            }
        } finally {
            progress.cancel()
        }.onFailure { output.delete() }
    }

    private fun describe(error: ExportException): String = when (error.errorCode) {
        ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED,
        ExportException.ERROR_CODE_MUXING_FAILED -> "this phone can't convert its picture or sound to MP4"
        ExportException.ERROR_CODE_IO_FILE_NOT_FOUND -> "the recording isn't there any more"
        else -> error.errorCodeName.lowercase().replace('_', ' ')
    }
}

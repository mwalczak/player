package com.mwalczak.player.data.recordings

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MetadataRetriever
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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Turns a recorded MPEG-TS file into an MP4 that plays everywhere (Google Drive's preview, Photos,
 * other phones). First the quick way: the picture copied as it is, the sound too unless MP4 can't
 * hold it (then AAC). If the phone can't do that (e.g. interlaced TV pictures, or sound it can't
 * put in MP4), the slow way: picture and sound encoded anew.
 */
@OptIn(UnstableApi::class)
object Mp4Converter {

    /** What the recording holds, e.g. "video/avc 1920×1080, audio/mpeg-L2, audio/ac3" (for messages). */
    suspend fun describeTracks(context: Context, input: File): List<Format> = withContext(Dispatchers.IO) {
        runCatching {
            val groups = MetadataRetriever.retrieveMetadata(context.applicationContext, MediaItem.fromUri(Uri.fromFile(input)))
                .get(20, TimeUnit.SECONDS)
            (0 until groups.length).map { groups[it].getFormat(0) }
        }.getOrDefault(emptyList())
    }

    fun label(formats: List<Format>): String = formats.mapNotNull { f ->
        val mime = f.sampleMimeType ?: return@mapNotNull null
        if (MimeTypes.isVideo(mime) && f.width > 0) "$mime ${f.width}×${f.height}" else mime
    }.joinToString(", ")

    /**
     * Writes [input] as MP4 to [output]; [onProgress] gets 0–100. With [reencode], picture and sound
     * are encoded anew (slower, but goes when copying them doesn't); [video] is the recording's
     * picture format, so the new one differs from it (which is what makes it encode anew).
     */
    suspend fun convert(
        context: Context,
        input: File,
        output: File,
        reencode: Boolean,
        video: Format?,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.Main) {
        output.delete()
        val transformer = Transformer.Builder(context.applicationContext)
            .apply {
                if (reencode) {
                    setVideoMimeType(if (video?.sampleMimeType == MimeTypes.VIDEO_H264) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                }
            }
            .build()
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

    /** The error and what's behind it, e.g. "decoding format unsupported – No decoders for format: audio/mpeg-L2". */
    private fun describe(error: ExportException): String {
        val causes = generateSequence(error.cause) { it.cause }.mapNotNull { it.message?.takeIf(String::isNotBlank) }.take(2).toList()
        return (listOf(error.errorCodeName.lowercase().replace('_', ' ')) + causes).joinToString(" – ").take(300)
    }

    /** The picture track among [formats], if any. */
    fun videoOf(formats: List<Format>): Format? = formats.firstOrNull { MimeTypes.isVideo(it.sampleMimeType) && it.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
}

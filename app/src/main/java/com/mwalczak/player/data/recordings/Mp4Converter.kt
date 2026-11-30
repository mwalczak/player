package com.mwalczak.player.data.recordings

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Clock
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.ExoPlayerAssetLoader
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
     * picture format, so the new one differs from it (which is what makes it encode anew). Only the
     * sound tracks of [keepSound]'s kind are read.
     */
    suspend fun convert(
        context: Context,
        input: File,
        output: File,
        reencode: Boolean,
        video: Format?,
        /** The kind of sound to keep (see [soundToKeep]); null keeps whatever comes first. */
        keepSound: String?,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.Main) {
        output.delete()
        val app = context.applicationContext
        val transformer = Transformer.Builder(app)
            .setAssetLoaderFactory(ExoPlayerAssetLoader.Factory(app, DefaultDecoderFactory.Builder(app).build(), Clock.DEFAULT, onlySound(app, keepSound)))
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

    /** A codec family, so a track's format (from the file) and its stream type (in the TS) can be compared. */
    private fun soundFamily(mime: String?): String? = when (mime) {
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2 -> "mpeg"
        MimeTypes.AUDIO_AAC -> "aac"
        MimeTypes.AUDIO_AC3 -> "ac3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
        MimeTypes.AUDIO_AC4 -> "ac4"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X -> "dts"
        else -> null
    }

    private fun soundFamily(streamType: Int): String? = when (streamType) {
        TsExtractor.TS_STREAM_TYPE_MPA, TsExtractor.TS_STREAM_TYPE_MPA_LSF -> "mpeg"
        TsExtractor.TS_STREAM_TYPE_AAC_ADTS, TsExtractor.TS_STREAM_TYPE_AAC_LATM -> "aac"
        TsExtractor.TS_STREAM_TYPE_AC3 -> "ac3"
        TsExtractor.TS_STREAM_TYPE_E_AC3 -> "eac3"
        TsExtractor.TS_STREAM_TYPE_AC4 -> "ac4"
        TsExtractor.TS_STREAM_TYPE_DTS, TsExtractor.TS_STREAM_TYPE_HDMV_DTS, TsExtractor.TS_STREAM_TYPE_DTS_HD, TsExtractor.TS_STREAM_TYPE_DTS_UHD -> "dts"
        else -> null
    }

    private fun decodable(mime: String): Boolean =
        runCatching { MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty() }.getOrDefault(false)

    /**
     * The sound to keep: the first track this phone can decode. TV recordings often carry several
     * (e.g. MP2, AC3, audio description) and phones rarely decode MP2, though they play the AC3.
     * Null when there's no sound; a failure when there is but none can be decoded here.
     */
    fun soundToKeep(formats: List<Format>): Result<String?> {
        val sounds = formats.mapNotNull { it.sampleMimeType }.filter(MimeTypes::isAudio)
        if (sounds.isEmpty()) return Result.success(null)
        val keep = sounds.firstOrNull(::decodable)
            ?: return Result.failure(IllegalStateException("this phone can't decode the recording's sound (${sounds.distinct().joinToString()})"))
        return Result.success(soundFamily(keep) ?: keep)
    }

    /** TS payload readers that leave out every sound track not of [keepSound]'s kind. */
    fun onlySoundReaders(keepSound: String?): TsPayloadReader.Factory {
        val default = DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
        val readers = object : TsPayloadReader.Factory {
            override fun createInitialPayloadReaders() = default.createInitialPayloadReaders()

            override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
                val family = soundFamily(streamType)
                if (keepSound != null && family != null && family != keepSound) return null
                return default.createPayloadReader(streamType, esInfo)
            }
        }
        return readers
    }

    /** Reads the recording with only the sound tracks of [keepSound]'s kind (the others are left out). */
    private fun onlySound(context: Context, keepSound: String?): ProgressiveMediaSource.Factory {
        val readers = onlySoundReaders(keepSound)
        val extractors = ExtractorsFactory { arrayOf<Extractor>(TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0), readers)) }
        return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context), extractors)
    }

    /** The picture track among [formats], if any. */
    fun videoOf(formats: List<Format>): Format? = formats.firstOrNull { MimeTypes.isVideo(it.sampleMimeType) && it.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
}

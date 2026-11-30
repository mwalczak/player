package com.mwalczak.player.data.recordings

import android.media.MediaCodec
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException

/** The sound of the MP4: copied when it's AAC already, otherwise encoded anew (see [AacSound]). */
@OptIn(UnstableApi::class)
interface SoundOut {
    /** What goes in the MP4. */
    val format: Format

    /** One sound sample of the recording at [timeUs]; what's ready for the MP4 goes to [out]. */
    fun write(sample: ByteArray, timeUs: Long, out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit)

    /** The end: the rest goes to [out]. */
    fun finish(out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) = Unit

    /** AAC from the recording, as it is. */
    class Copy(override val format: Format) : SoundOut {
        override fun write(sample: ByteArray, timeUs: Long, out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
            out(ByteBuffer.wrap(sample), MediaCodec.BufferInfo().apply { set(0, sample.size, timeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) })
        }
    }
}

/**
 * Remuxes a recorded MPEG-TS into MP4: the picture (H.264 / H.265) copied sample by sample, the
 * sound copied or encoded anew. Made for what TV recordings hold, which the platform tools reject:
 * the picture changing size or the sound its channels mid-way (ads, films), several sound tracks
 * of which the phone decodes only some, and jumps in time where the connection dropped and the
 * recording carried on.
 */
@OptIn(UnstableApi::class)
class TsToMp4(
    /** The kind of sound to keep ("ac3", "aac"… see [Mp4Converter.soundToKeep]); null: the first. */
    private val keepSound: String?,
    /** How the sound gets into the MP4, given the recording's sound format. */
    private val soundFor: (Format) -> SoundOut = { if (it.sampleMimeType == MimeTypes.AUDIO_AAC) SoundOut.Copy(it) else AacSound(it) },
) {
    private var muxer: Mp4Muxer? = null
    private var videoTrack: Muxer.TrackToken? = null
    private var soundTrack: Muxer.TrackToken? = null
    private var sound: SoundOut? = null
    private val video = Collector(C.TRACK_TYPE_VIDEO)
    private var audio: Collector? = null
    /** Time of the first picture that can start the MP4 (a key frame): the MP4's zero. */
    private var base = C.TIME_UNSET
    private val pending = ArrayList<Sample>()

    private class Sample(val track: Collector, val data: ByteArray, val timeUs: Long, val flags: Int)

    /** Converts [input] to [output]; [onProgress] gets 0–100. Throws when it can't. */
    fun convert(input: File, output: File, onProgress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        val extractor = TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0), Mp4Converter.onlySoundReaders(keepSound))
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = when (type) {
                C.TRACK_TYPE_VIDEO -> video
                // One sound track: the first of the kind kept (others of it, e.g. audio description, are left out).
                C.TRACK_TYPE_AUDIO -> audio?.let { DiscardingTrackOutput() } ?: Collector(C.TRACK_TYPE_AUDIO).also { audio = it }
                else -> DiscardingTrackOutput()
            }

            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        })
        val length = input.length()
        val source = FileDataSource()
        var reader = open(source, input, 0, length)
        val position = PositionHolder()
        output.delete()
        FileOutputStream(output).use { file ->
            try {
                var lastPercent = -1
                while (true) {
                    if (cancelled()) throw CancellationException()
                    when (extractor.read(reader, position)) {
                        Extractor.RESULT_END_OF_INPUT -> break
                        Extractor.RESULT_SEEK -> {
                            source.close()
                            reader = open(source, input, position.position, length)
                        }
                    }
                    val percent = (reader.position * 100 / length.coerceAtLeast(1)).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onProgress(percent)
                    }
                    if (muxer == null) start(file)
                }
                if (muxer == null) start(file, force = true)
                val m = muxer ?: error("the recording has no picture")
                sound?.finish { data, info -> soundTrack?.let { m.writeSampleData(it, data, info) } }
                m.close()
            } finally {
                source.close()
                extractor.release()
            }
        }
    }

    private fun open(source: FileDataSource, file: File, from: Long, length: Long): DefaultExtractorInput {
        source.close()
        source.open(DataSpec.Builder().setUri(Uri.fromFile(file)).setPosition(from).build())
        return DefaultExtractorInput(source, from, length)
    }

    /** Starts the MP4 once its tracks are known (the picture's format and the first key frame, the sound's format). */
    private fun start(file: FileOutputStream, force: Boolean = false) {
        val pictureFormat = video.format ?: if (force) error("the recording has no picture") else return
        if (base == C.TIME_UNSET && !force) return
        val soundFormat = audio?.format
        // Waits for the sound's format, unless a few seconds of picture came without it.
        if (!force && audio != null && soundFormat == null && pending.size < 250) return
        val mime = pictureFormat.sampleMimeType
        if (mime != MimeTypes.VIDEO_H264 && mime != MimeTypes.VIDEO_H265) error("MP4 can't take this picture format ($mime) without encoding it anew")
        val m = Mp4Muxer.Builder(file).build()
        videoTrack = m.addTrack(pictureFormat)
        if (soundFormat != null) {
            sound = soundFor(soundFormat).also { soundTrack = m.addTrack(it.format) }
        }
        muxer = m
        val queued = pending.toList()
        pending.clear()
        queued.forEach { write(it) }
    }

    private fun onSample(track: Collector, data: ByteArray, timeUs: Long, flags: Int) {
        val time = track.continuous(timeUs)
        if (track === video && base == C.TIME_UNSET) {
            // The MP4 starts at a key frame; pictures before it can't be shown.
            if (flags and C.BUFFER_FLAG_KEY_FRAME == 0) return
            base = time
        }
        val sample = Sample(track, data, time, flags)
        if (muxer == null) pending += sample else write(sample)
    }

    private fun write(sample: Sample) {
        val m = muxer ?: return
        if (base == C.TIME_UNSET) return
        val time = sample.timeUs - base
        // Before the first key frame (or a B-frame leaning on what came before it).
        if (time < 0) return
        if (sample.track === video) {
            val info = MediaCodec.BufferInfo().apply {
                set(0, sample.data.size, time, if (sample.flags and C.BUFFER_FLAG_KEY_FRAME != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            }
            m.writeSampleData(videoTrack!!, ByteBuffer.wrap(sample.data), info)
        } else {
            val track = soundTrack ?: return
            sound?.write(sample.data, time) { data, info -> m.writeSampleData(track, data, info) }
        }
    }

    /** Collects one track's samples from the extractor (data comes in parts, then where the sample ends). */
    private inner class Collector(val type: Int) : TrackOutput {
        /** Its first format: what the MP4 says it holds. */
        var format: Format? = null
        private var data = ByteArray(256 * 1024)
        private var size = 0
        /** Added to its times so they run on where the recording jumped. */
        private var offsetUs = 0L
        private var latestUs = C.TIME_UNSET

        override fun format(format: Format) {
            if (this.format == null) this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            grow(length)
            val read = input.read(data, size, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            size += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            grow(length)
            data.readBytes(this.data, size, length)
            size += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = this.size - offset
            val start = end - size
            if (start < 0) return
            val sample = data.copyOfRange(start, end)
            // What comes after it belongs to the next sample.
            System.arraycopy(data, end, data, 0, offset)
            this.size = offset
            onSample(this, sample, timeUs, flags)
        }

        /**
         * [timeUs] made continuous: where the recording jumped (the connection dropped and came
         * back), the time carries on from before instead of jumping back or ahead.
         */
        fun continuous(timeUs: Long): Long {
            var time = timeUs + offsetUs
            val latest = latestUs
            if (latest != C.TIME_UNSET && (time < latest - JUMP_BACK_US || time > latest + JUMP_AHEAD_US)) {
                val next = latest + STEP_US
                offsetUs += next - time
                time = next
            }
            if (latest == C.TIME_UNSET || time > latest) latestUs = time
            return time
        }

        private fun grow(more: Int) {
            if (size + more > data.size) data = data.copyOf(maxOf(data.size * 2, size + more))
        }
    }

    private companion object {
        /** Pictures come out of order (B-frames) by well under this; more is a jump in the recording. */
        const val JUMP_BACK_US = 1_000_000L
        const val JUMP_AHEAD_US = 10_000_000L
        const val STEP_US = 40_000L
    }
}

package com.mwalczak.player.data.recordings

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The recording's sound (AC3, MP2…) encoded anew as AAC stereo 48 kHz, which every MP4 player
 * takes. Decoded with the phone's own decoder; whatever it gives (5.1 or stereo, changing mid-way
 * in TV broadcasts) is mixed down to stereo, so the AAC stays the same throughout.
 */
@OptIn(UnstableApi::class)
class AacSound(input: Format) : SoundOut {
    override val format: Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setCodecs("mp4a.40.2")
        .setSampleRate(RATE)
        .setChannelCount(2)
        .setAverageBitrate(BITRATE)
        // AudioSpecificConfig: AAC-LC, 48 kHz, stereo.
        .setInitializationData(listOf(byteArrayOf(0x11, 0x90.toByte())))
        .build()

    private val decoder = MediaCodec.createDecoderByType(input.sampleMimeType!!).apply {
        val format = MediaFormat.createAudioFormat(input.sampleMimeType!!, input.sampleRate.takeIf { it > 0 } ?: RATE, input.channelCount.takeIf { it > 0 } ?: 2)
        input.initializationData.forEachIndexed { i, csd -> format.setByteBuffer("csd-$i", ByteBuffer.wrap(csd)) }
        configure(format, null, null, 0)
        start()
    }
    private val encoder = MediaCodec.createEncoderByType(MimeTypes.AUDIO_AAC).apply {
        val format = MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        start()
    }
    private val toStereo = StereoMixer(input.sampleRate.takeIf { it > 0 } ?: RATE, input.channelCount.takeIf { it > 0 } ?: 2)
    private var startUs = -1L
    private var framesIn = 0L
    private val info = MediaCodec.BufferInfo()

    override fun write(sample: ByteArray, timeUs: Long, out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        while (true) {
            val index = decoder.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                decoder.getInputBuffer(index)!!.apply { clear(); put(sample) }
                decoder.queueInputBuffer(index, 0, sample.size, timeUs, 0)
                break
            }
            drainDecoder(out, ending = false)
        }
        drainDecoder(out, ending = false)
    }

    override fun finish(out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        try {
            queueEnd(decoder)
            drainDecoder(out, ending = true)
            queueEnd(encoder)
            drainEncoder(out, ending = true)
        } finally {
            runCatching { decoder.release() }
            runCatching { encoder.release() }
        }
    }

    private fun queueEnd(codec: MediaCodec) {
        repeat(200) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            if (codec === decoder) drainDecoder({ _, _ -> }, ending = false) else drainEncoder({ _, _ -> }, ending = false)
        }
    }

    private fun drainDecoder(out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit, ending: Boolean) {
        var idle = 0
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, if (ending) TIMEOUT_US else 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = decoder.outputFormat
                    toStereo.input(
                        format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        float = format.containsKey(MediaFormat.KEY_PCM_ENCODING) && format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT,
                    )
                }
                index >= 0 -> {
                    val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0) {
                        if (startUs < 0) startUs = info.presentationTimeUs
                        val buffer = decoder.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }
                        val pcm = toStereo.mix(buffer.order(ByteOrder.nativeOrder()))
                        decoder.releaseOutputBuffer(index, false)
                        encode(pcm, out)
                    } else {
                        decoder.releaseOutputBuffer(index, false)
                    }
                    if (end) return
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!ending || ++idle > 200) return
            }
        }
    }

    /** Stereo 48 kHz 16-bit PCM to the encoder, timed by how much came before it. */
    private fun encode(pcm: ByteArray, out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        var offset = 0
        while (offset < pcm.size) {
            val index = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) {
                drainEncoder(out, ending = false)
                continue
            }
            val buffer = encoder.getInputBuffer(index)!!.apply { clear() }
            val count = minOf(buffer.remaining() / 4 * 4, pcm.size - offset)
            buffer.put(pcm, offset, count)
            encoder.queueInputBuffer(index, 0, count, startUs + framesIn * 1_000_000 / RATE, 0)
            framesIn += count / 4
            offset += count
            drainEncoder(out, ending = false)
        }
    }

    private fun drainEncoder(out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit, ending: Boolean) {
        var idle = 0
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (ending) TIMEOUT_US else 0)
            when {
                index >= 0 -> {
                    val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buffer = encoder.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }
                        val copy = ByteBuffer.allocate(info.size).put(buffer).apply { flip() }
                        out(copy, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) })
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (end) return
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!ending || ++idle > 200) return
            }
        }
    }

    private companion object {
        const val RATE = 48_000
        const val BITRATE = 192_000
        const val TIMEOUT_US = 10_000L
    }
}

/**
 * Decoded sound (any channels, rate, 16-bit or float) to stereo 48 kHz 16-bit: 5.1 mixed down,
 * mono doubled, other rates resampled. Its input can change at any time ([input]).
 */
class StereoMixer(sampleRate: Int, channels: Int) {
    private var rate = sampleRate
    private var channels = channels
    private var float = false
    /** Where the resampler is between two input frames, and the frame before. */
    private var phase = 0.0
    private var previousL = 0f
    private var previousR = 0f

    fun input(sampleRate: Int, channels: Int, float: Boolean) {
        rate = sampleRate
        this.channels = channels
        this.float = float
    }

    /** [pcm] (native byte order) as stereo 48 kHz 16-bit little-endian bytes. */
    fun mix(pcm: ByteBuffer): ByteArray {
        val n = channels.coerceAtLeast(1)
        val frameBytes = n * (if (float) 4 else 2)
        val frames = pcm.remaining() / frameBytes
        val left = FloatArray(frames)
        val right = FloatArray(frames)
        val ch = FloatArray(n)
        for (f in 0 until frames) {
            for (c in 0 until n) ch[c] = if (float) pcm.getFloat() else pcm.getShort() / 32768f
            when {
                n == 1 -> { left[f] = ch[0]; right[f] = ch[0] }
                n >= 6 -> {
                    // FL FR FC LFE BL BR (…): the usual mix-down, kept from clipping.
                    left[f] = (ch[0] + 0.707f * ch[2] + 0.707f * ch[4]) / 2.414f
                    right[f] = (ch[1] + 0.707f * ch[2] + 0.707f * ch[5]) / 2.414f
                }
                else -> { left[f] = ch[0]; right[f] = ch[1] }
            }
        }
        return resample(left, right)
    }

    private fun resample(left: FloatArray, right: FloatArray): ByteArray {
        if (rate == TARGET || rate <= 0) return pack(left, right, left.size) { it }
        // Linear interpolation from the input rate to 48 kHz, carried over between calls.
        val step = rate.toDouble() / TARGET
        val outL = ArrayList<Float>()
        val outR = ArrayList<Float>()
        while (phase < left.size) {
            val i = phase.toInt()
            val t = (phase - i).toFloat()
            val l0 = if (i == 0) previousL else left[i - 1]
            val r0 = if (i == 0) previousR else right[i - 1]
            outL += l0 + (left[i] - l0) * t
            outR += r0 + (right[i] - r0) * t
            phase += step
        }
        phase -= left.size
        if (left.isNotEmpty()) {
            previousL = left.last()
            previousR = right.last()
        }
        return pack(outL.toFloatArray(), outR.toFloatArray(), outL.size) { it }
    }

    private inline fun pack(left: FloatArray, right: FloatArray, frames: Int, map: (Float) -> Float): ByteArray {
        val out = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            out.putShort((map(left[f]).coerceIn(-1f, 1f) * 32767).toInt().toShort())
            out.putShort((map(right[f]).coerceIn(-1f, 1f) * 32767).toInt().toShort())
        }
        return out.array()
    }

    private companion object {
        const val TARGET = 48_000
    }
}

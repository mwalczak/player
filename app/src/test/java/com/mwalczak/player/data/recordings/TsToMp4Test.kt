package com.mwalczak.player.data.recordings

import android.media.MediaCodec
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TsToMp4Test {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(name: String): File =
        // Made with ffmpeg: H.264 with B-frames, MP2 + AAC (tv.ts, two pieces joined) or AC3 sound.
        File("src/test/resources/recordings/$name").copyTo(File(folder.root, name))

    /** What an MP4 holds: each track's format and sample times (in presentation order). */
    private fun read(file: File): List<Pair<Format, List<Long>>> {
        val tracks = ArrayList<Pair<Array<Format?>, MutableList<Long>>>()
        val extractor = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val format = arrayOfNulls<Format>(1)
                val times = mutableListOf<Long>()
                tracks += format to times
                return object : TrackOutput {
                    override fun format(f: Format) { format[0] = f }
                    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, part: Int): Int =
                        input.read(ByteArray(length), 0, length)
                    override fun sampleData(data: ParsableByteArray, length: Int, part: Int) = data.skipBytes(length)
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { times += timeUs }
                }
            }
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        })
        val source = FileDataSource()
        var position = 0L
        val holder = PositionHolder()
        while (true) {
            source.open(DataSpec.Builder().setUri(Uri.fromFile(file)).setPosition(position).build())
            val input = DefaultExtractorInput(source, position, file.length())
            var result: Int
            do { result = extractor.read(input, holder) } while (result == Extractor.RESULT_CONTINUE)
            source.close()
            if (result == Extractor.RESULT_END_OF_INPUT) break
            position = holder.position
        }
        return tracks.map { (f, t) -> f[0]!! to t.sorted() }
    }

    @Test
    fun `a TV recording with two sound tracks, a size change and a time jump becomes one MP4`() {
        // Two pieces like a dropped and resumed connection: 320×180 then 480×270, each with MP2 and AAC sound.
        val ts = fixture("tv.ts")
        val mp4 = File(folder.root, "tv.mp4")
        var progress = 0
        TsToMp4(keepSound = "aac").convert(ts, mp4, onProgress = { progress = it })
        assertEquals(100, progress)

        val tracks = read(mp4)
        val (video, pictures) = tracks.single { MimeTypes.isVideo(it.first.sampleMimeType) }
        val (sound, sounds) = tracks.single { MimeTypes.isAudio(it.first.sampleMimeType) }
        assertEquals(MimeTypes.VIDEO_H264, video.sampleMimeType)
        assertEquals(MimeTypes.AUDIO_AAC, sound.sampleMimeType)
        // Both pieces, one after the other (not on top of each other): ~4 s of 25 fps.
        assertTrue("pictures: ${pictures.size}", pictures.size in 95..100)
        assertTrue("ends at ${pictures.last()}", pictures.last() in 3_800_000L..4_200_000L)
        assertEquals(pictures, pictures.distinct())
        assertTrue("sound ends at ${sounds.last()}", sounds.last() in 3_500_000L..4_300_000L)
        File("build/tmp").mkdirs()
        mp4.copyTo(File("build/tmp/tv-converted.mp4"), overwrite = true)
    }

    @Test
    fun `sound that isn't AAC goes through the encoder`() {
        val ts = fixture("ac3.ts")
        val mp4 = File(folder.root, "ac3.mp4")
        val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(48_000).setChannelCount(2)
            .setInitializationData(listOf(byteArrayOf(0x11, 0x90.toByte()))).build()
        val seen = mutableListOf<String?>()
        // Stands in for the phone's decoder and AAC encoder.
        TsToMp4(keepSound = "ac3") { format ->
            seen += format.sampleMimeType
            object : SoundOut {
                override val format = aac
                override fun write(sample: ByteArray, timeUs: Long, out: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) =
                    out(ByteBuffer.wrap(sample), MediaCodec.BufferInfo().apply { set(0, sample.size, timeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) })
            }
        }.convert(ts, mp4)
        assertEquals(listOf(MimeTypes.AUDIO_AC3), seen)
        val tracks = read(mp4)
        assertEquals(2, tracks.size)
        assertTrue(tracks.single { MimeTypes.isAudio(it.first.sampleMimeType) }.second.size > 50)
    }

    @Test
    fun `5_1 and mono come out as stereo at 48 kHz`() {
        fun pcm(channels: Int, frames: Int, value: Short): ByteBuffer =
            ByteBuffer.allocate(channels * frames * 2).order(ByteOrder.nativeOrder()).apply { repeat(channels * frames) { putShort(value) }; flip() }

        val surround = StereoMixer(48_000, 6).mix(pcm(6, 100, 10_000))
        assertEquals(100 * 4, surround.size)
        val mono = StereoMixer(48_000, 1).mix(pcm(1, 100, 10_000))
        assertEquals(100 * 4, mono.size)
        val left = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN).getShort(0)
        val right = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN).getShort(2)
        assertEquals(left, right)

        // 44.1 kHz in, 48 kHz out (over a few calls, nothing lost between them).
        val mixer = StereoMixer(44_100, 2)
        val out = (1..10).sumOf { mixer.mix(pcm(2, 4_410, 1_000)).size / 4 }
        assertTrue("$out frames", out in 47_990..48_010)
    }
}

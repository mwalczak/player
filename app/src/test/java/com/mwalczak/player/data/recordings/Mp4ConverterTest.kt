package com.mwalczak.player.data.recordings

import android.media.MediaCodecInfo
import android.media.MediaFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class Mp4ConverterTest {

    private fun track(mime: String) = Format.Builder().setSampleMimeType(mime).build()

    @Test
    fun `the sound kept is one the phone can decode, not just the first`() {
        // Like a phone with an AC3 decoder and no MP2 one.
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("c2.test.ac3.decoder")
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat().apply { setString(MediaFormat.KEY_MIME, MimeTypes.AUDIO_AC3) })
                        .setProfileLevels(arrayOf<MediaCodecInfo.CodecProfileLevel>())
                        .build(),
                )
                .build(),
        )
        val tvp1 = listOf(track(MimeTypes.VIDEO_H264), track(MimeTypes.AUDIO_MPEG_L2), track(MimeTypes.AUDIO_AC3), track(MimeTypes.APPLICATION_DVBSUBS))
        assertEquals("ac3", Mp4Converter.soundToKeep(tvp1).getOrThrow())

        // Only MP2: says so instead of failing somewhere deep in the converter.
        val onlyMp2 = Mp4Converter.soundToKeep(listOf(track(MimeTypes.VIDEO_H264), track(MimeTypes.AUDIO_MPEG_L2)))
        assertTrue(onlyMp2.exceptionOrNull()!!.message!!.contains("audio/mpeg-L2"))

        // No sound at all: nothing to choose.
        assertNull(Mp4Converter.soundToKeep(listOf(track(MimeTypes.VIDEO_H264))).getOrThrow())
    }
}

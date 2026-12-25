package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioStreamCodec
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class MicrophoneCodecPolicyTest {
    @Test fun autoPrefersEldThenOpusThenLpcm() {
        assertEquals(
            AudioCodecKind.AAC_ELD,
            MicrophoneCodecPolicy.select(MicCodecPreference.AUTO, true, true),
        )
        assertEquals(
            AudioCodecKind.OPUS,
            MicrophoneCodecPolicy.select(MicCodecPreference.AUTO, false, true),
        )
        assertEquals(
            AudioCodecKind.LPCM,
            MicrophoneCodecPolicy.select(MicCodecPreference.AUTO, false, false),
        )
    }

    @Test fun eldPreferenceFallsBackToOpusThenLpcm() {
        assertEquals(
            AudioCodecKind.AAC_ELD,
            MicrophoneCodecPolicy.select(MicCodecPreference.AAC_ELD, true, false),
        )
        assertEquals(
            AudioCodecKind.OPUS,
            MicrophoneCodecPolicy.select(MicCodecPreference.AAC_ELD, false, true),
        )
        assertEquals(
            AudioCodecKind.LPCM,
            MicrophoneCodecPolicy.select(MicCodecPreference.AAC_ELD, false, false),
        )
    }

    @Test fun opusAndLpcmPreferencesDoNotJumpToEld() {
        assertEquals(
            AudioCodecKind.OPUS,
            MicrophoneCodecPolicy.select(MicCodecPreference.OPUS, true, true),
        )
        assertEquals(
            AudioCodecKind.LPCM,
            MicrophoneCodecPolicy.select(MicCodecPreference.OPUS, true, false),
        )
        assertEquals(
            AudioCodecKind.LPCM,
            MicrophoneCodecPolicy.select(MicCodecPreference.LPCM, true, true),
        )
    }

    @Test fun advertiseEldRequiresEncoderDecoderAndPreference() {
        assertTrue(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.AUTO, true, true),
        )
        assertTrue(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.AAC_ELD, true, true),
        )
        assertFalse(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.AUTO, false, true),
        )
        assertFalse(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.AUTO, true, false),
        )
        assertFalse(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.OPUS, true, true),
        )
        assertFalse(
            MicrophoneCodecPolicy.shouldAdvertiseAacEld(MicCodecPreference.LPCM, true, true),
        )
    }

    @Test fun eldFormatBitsParseBack() {
        assertEquals(0x1000000, AudioStreamCodec.AAC_ELD_44K_STEREO)
        assertEquals(0x2000000, AudioStreamCodec.AAC_ELD_48K_STEREO)
        assertEquals(
            AudioStreamCodec.AAC_ELD_48K_STEREO,
            MicrophoneCodecPolicy.aacEldFormatBit(48_000),
        )
        assertEquals(
            AudioStreamCodec.AAC_ELD_44K_STEREO,
            MicrophoneCodecPolicy.aacEldFormatBit(44_100),
        )
        assertNull(MicrophoneCodecPolicy.aacEldFormatBit(16_000))

        val eld48 = AudioStreamCodec.fromFormatBits(0x2000000L, 100, "telephony")
        assertEquals(AudioCodecKind.AAC_ELD, eld48.codec)
        assertEquals(48_000, eld48.sampleRate)
        assertEquals(2, eld48.channels)

        val eld44 = AudioStreamCodec.fromFormatBits(0x1000000L, 100, "speechrecognition")
        assertEquals(AudioCodecKind.AAC_ELD, eld44.codec)
        assertEquals(44_100, eld44.sampleRate)
        assertEquals(2, eld44.channels)
    }

    @Test fun existingFormatsUnchangedByEldBits() {
        // Opus 位仍优先，AAC-LC 与 PCM 解析不变（不破坏既有路径）。
        assertEquals(
            AudioCodecKind.OPUS,
            AudioStreamCodec.fromFormatBits(0x40000000L or 0x2000000L, 100, "telephony").codec,
        )
        assertEquals(
            AudioCodecKind.AAC_LC,
            AudioStreamCodec.fromFormatBits(0x800000L, 102, "media").codec,
        )
        val pcm = AudioStreamCodec.fromFormatBits(0x10L, 100, "telephony")
        assertEquals(AudioCodecKind.LPCM, pcm.codec)
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(1, pcm.channels)
    }

    @Test fun eldMicrophoneConfigFrameShape() {
        val config = MicrophoneConfig(
            audioType = "telephony",
            sampleRate = 48_000,
            channels = 2,
            payloadType = 100,
            frameMillis = 10,
            host = InetAddress.getByName("127.0.0.1"),
            port = 5000,
            key = ByteArray(32),
            codec = AudioCodecKind.AAC_ELD,
            bitrate = 64_000,
        )
        assertEquals(480, config.samplesPerPacket)
        assertEquals(480, config.rtpSamplesPerPacket)
        assertEquals(48_000, config.rtpClockRate)
        assertEquals(480 * 2 * 2, config.frameBytes)
        assertEquals(64_000, MicrophoneCodecPolicy.aacEldBitrate(2))
        assertEquals(48_000, MicrophoneCodecPolicy.aacEldBitrate(1))
    }

    @Test fun aacAudioSpecificConfigLcAndEld() {
        // LC 48k 立体声：objectType=2, freqIndex=3, channels=2 -> 0x1190。
        assertArrayEquals(
            byteArrayOf(0x11, 0x90.toByte()),
            MediaCodecSupport.aacAudioSpecificConfig(48_000, 2, 2),
        )
        // ELD 48k 立体声：escape 31 + (39-32)=7 + freq 3 + channels 2 + ELD config 0...
        val eld = MediaCodecSupport.aacAudioSpecificConfig(48_000, 2, 39)
        // 前 19 位：11111 000111 0011 0010 -> 0xF8 0xE6 0x40...
        assertEquals(0xf8.toByte(), eld[0])
        assertEquals(0xe6.toByte(), eld[1])
        assertTrue(eld.size >= 3)
    }

    @Test fun stripAdtsHeaderOnlyWhenPresent() {
        val raw = byteArrayOf(0x21, 0x10, 0x33, 0x44)
        assertArrayEquals(raw, MicrophoneAacEldEncoder.stripAdtsHeader(raw))
        val adts = byteArrayOf(
            0xff.toByte(), 0xf1.toByte(), 0x4c, 0x80.toByte(), 0x02, 0xdf.toByte(), 0xfc.toByte(),
        ) + raw
        assertArrayEquals(raw, MicrophoneAacEldEncoder.stripAdtsHeader(adts))
        assertArrayEquals(ByteArray(0), MicrophoneAacEldEncoder.stripAdtsHeader(ByteArray(0)))
    }
}

package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioStreamCodec

/**
 * 麦克风上行编码选择（纯函数）：偏好 + 本机编码器探测结果 -> 实际宣告/使用的编码。
 *
 * 失败回落必须发生在协商宣告之前——iPhone 选定格式后，线上发的就必须是哪种编码，
 * 中途换 Opus/LPCM 只会让对方解出一堆噪声。所以只有探测确认能编码的格式才宣告：
 * AAC-ELD 编码器不存在时落 Opus，Opus 也不存在时落 LPCM（PCM 永远可用）。
 */
internal object MicrophoneCodecPolicy {
    fun select(
        preference: MicCodecPreference,
        aacEldEncoderAvailable: Boolean,
        opusEncoderAvailable: Boolean,
    ): AudioCodecKind = when (preference) {
        MicCodecPreference.AUTO, MicCodecPreference.AAC_ELD -> when {
            aacEldEncoderAvailable -> AudioCodecKind.AAC_ELD
            opusEncoderAvailable -> AudioCodecKind.OPUS
            else -> AudioCodecKind.LPCM
        }
        MicCodecPreference.OPUS ->
            if (opusEncoderAvailable) AudioCodecKind.OPUS else AudioCodecKind.LPCM
        MicCodecPreference.LPCM -> AudioCodecKind.LPCM
    }

    /** 是否应向 iPhone 宣告 AAC-ELD 输入格式（偏好允许且编码器探测通过）。 */
    fun shouldAdvertiseAacEld(
        preference: MicCodecPreference,
        aacEldEncoderAvailable: Boolean,
        aacEldDecoderAvailable: Boolean,
    ): Boolean =
        // 语音流要求双向同一种编码：车机发 ELD 的同时也要能解 iPhone 发回的 ELD。
        aacEldEncoderAvailable && aacEldDecoderAvailable &&
            select(preference, aacEldEncoderAvailable, opusEncoderAvailable = false) ==
            AudioCodecKind.AAC_ELD

    /** AAC-ELD 在 audioFormats 掩码里的位；只宣告与娱乐采样率一致的那一位。 */
    fun aacEldFormatBit(sampleRate: Int): Int? = when (sampleRate) {
        44_100 -> AudioStreamCodec.AAC_ELD_44K_STEREO
        48_000 -> AudioStreamCodec.AAC_ELD_48K_STEREO
        else -> null
    }

    /** AAC-ELD 麦克风码率：立体声 64 kbps、单声道 48 kbps（语音足够且包小）。 */
    fun aacEldBitrate(channels: Int): Int = if (channels >= 2) 64_000 else 48_000
}

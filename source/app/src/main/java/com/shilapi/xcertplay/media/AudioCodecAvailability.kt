package com.shilapi.xcertplay.media

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioStreamCodec

/**
 * 本机音频 HAL 与编解码器实际支持的能力。
 *
 * Ported from DiPlay-Legacy-Android (GPL-3.0). 老 Android 上 Opus 编解码器可能根本不存在，
 * 音频 HAL 也可能拒绝某些 PCM 采样率；这两种失败都没有协议错误，只会表现成无声。
 * 所以向手机宣告格式前必须先探测，不能直接宣告全部能力。
 */
object AudioCodecAvailability {
    private const val TAG = "AudioCodecAvailability"

    /** MediaCodecInfo.CodecProfileLevel.AACObjectELD；写字面量避开老 API 的常量缺失。 */
    const val AAC_OBJECT_ELD = 39

    @Volatile private var decoderResult: Boolean? = null
    @Volatile private var encoderResult: Boolean? = null

    val opusMediaCodec: Boolean
        get() = decoderResult ?: canCreate(decoder = true).also { decoderResult = it }

    /** 只有 MediaCodec 或软件回退至少有一种可用时，才能向手机宣告 Opus 输出。 */
    val opusDecoder: Boolean
        get() = opusMediaCodec || SoftwareOpusDecoder.available

    /** 当前可用的软件 Opus 后端；没有软件后端时为 null。 */
    val opusSoftwareBackend: String?
        get() = SoftwareOpusDecoder.backend

    val opusEncoder: Boolean
        get() = encoderResult ?: canCreate(decoder = false).also { encoderResult = it }

    private val aacEldResults = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 本机 MediaCodec 能否以 AAC-ELD profile 编码指定采样率/声道。
     * 只看 mime 存在不够：很多 ROM 的 AAC 编码器只支持 LC，ELD profile 会在
     * configure 时被拒——所以探测要真的 configure+start 一次再释放。
     */
    fun aacEldEncoder(sampleRate: Int = 48_000, channels: Int = 2): Boolean =
        aacEldResults.getOrPut("enc-$sampleRate-$channels") {
            canConfigureAacEld(encoder = true, sampleRate, channels)
        }

    /** 本机 MediaCodec 能否以 AAC-ELD profile 解码指定采样率/声道。 */
    fun aacEldDecoder(sampleRate: Int = 48_000, channels: Int = 2): Boolean =
        aacEldResults.getOrPut("dec-$sampleRate-$channels") {
            canConfigureAacEld(encoder = false, sampleRate, channels)
        }

    private fun canConfigureAacEld(encoder: Boolean, sampleRate: Int, channels: Int): Boolean {
        var codec: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, AAC_OBJECT_ELD)
                if (encoder) setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8_192)
            }
            codec = if (encoder) {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } else {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            }
            codec.configure(
                format, null, null,
                if (encoder) MediaCodec.CONFIGURE_FLAG_ENCODE else 0,
            )
            codec.start()
            true
        } catch (error: Exception) {
            Log.i(
                TAG,
                "AAC-ELD ${if (encoder) "encoder" else "decoder"} unavailable " +
                    "rate=$sampleRate channels=$channels",
                error,
            )
            false
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec?.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    /** 本机以指定声道数能播放的 PCM 采样率。 */
    fun playableRates(channels: Int): Set<Int> = AudioStreamCodec.PCM_RATES.filter { rate ->
        measure {
            AudioTrack.getMinBufferSize(
                rate,
                if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }
    }.toSet()

    /** 本机以指定声道数能录音的 PCM 采样率。 */
    fun recordableRates(channels: Int): Set<Int> = AudioStreamCodec.PCM_RATES.filter { rate ->
        measure {
            AudioRecord.getMinBufferSize(
                rate,
                if (channels >= 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }
    }.toSet()

    private fun measure(bufferSize: () -> Int): Boolean = try {
        bufferSize() > 0
    } catch (error: Exception) {
        Log.w(TAG, "PCM buffer size query failed", error)
        false
    }

    private fun canCreate(decoder: Boolean): Boolean = try {
        val codec = if (decoder) {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        }
        codec.release()
        true
    } catch (error: Exception) {
        Log.i(TAG, "Opus ${if (decoder) "decoder" else "encoder"} unavailable on this ROM", error)
        false
    }
}

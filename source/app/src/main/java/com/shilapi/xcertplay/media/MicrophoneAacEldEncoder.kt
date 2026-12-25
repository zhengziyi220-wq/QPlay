package com.shilapi.xcertplay.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import com.shilapi.xcertplay.airplay.toHexString

/**
 * Encodes 480-sample PCM frames into raw AAC-ELD access units for the CarPlay
 * microphone uplink, via the platform MediaCodec AAC encoder in ELD profile.
 *
 * Only constructed for an already-negotiated AAC-ELD stream (advertisement is
 * gated on [AudioCodecAvailability.aacEldEncoder]); if creation still fails the
 * uplink refuses to start rather than sending another codec on an ELD stream.
 * Wire format assumption (unverified on a real iPhone): raw access units, no
 * ADTS/LATM framing — mirroring how AAC-LC downlink access units arrive.
 */
internal class MicrophoneAacEldEncoder(
    private val sampleRate: Int,
    private val channels: Int,
    bitrate: Int,
) : MicrophoneFrameEncoder {
    override val implementation = "platform-aac-eld"
    private val codec: MediaCodec? = try {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            channels,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, AudioCodecAvailability.AAC_OBJECT_ELD)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
            it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            it.start()
            Log.i(
                TAG,
                "AAC-ELD microphone encoder started name=${it.name} " +
                    "rate=$sampleRate channels=$channels bitrate=$bitrate",
            )
        }
    } catch (error: Exception) {
        Log.w(TAG, "AAC-ELD microphone encoder unavailable rate=$sampleRate channels=$channels", error)
        null
    }
    private val bufferInfo = MediaCodec.BufferInfo()
    private var presentationTimeUs = 0L
    private var closed = false
    private var outputPackets = 0

    override val available: Boolean get() = codec != null && !closed

    override fun encode(pcm: ByteArray): List<ByteArray> {
        val codec = codec ?: return emptyList()
        if (closed) return emptyList()
        val inputIndex = try {
            codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        } catch (error: Exception) {
            Log.w(TAG, "AAC-ELD microphone input dequeue failed", error)
            return emptyList()
        }
        if (inputIndex >= 0) {
            val input = codec.getInputBuffer(inputIndex)
            if (input == null || pcm.size > input.remaining()) {
                codec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0)
            } else {
                input.clear()
                input.put(pcm)
                codec.queueInputBuffer(inputIndex, 0, pcm.size, presentationTimeUs, 0)
                presentationTimeUs += frameDurationUs()
            }
        }
        return drain()
    }

    private fun frameDurationUs(): Long =
        if (sampleRate > 0) 480L * 1_000_000L / sampleRate else 10_000L

    private fun drain(): List<ByteArray> {
        val codec = codec ?: return emptyList()
        val output = ArrayList<ByteArray>()
        while (!closed) {
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, 0)
            } catch (error: Exception) {
                Log.w(TAG, "AAC-ELD microphone output dequeue failed", error)
                return output
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return output
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                index >= 0 -> {
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        codec.releaseOutputBuffer(index, false)
                        continue
                    }
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && bufferInfo.size > 0) {
                        val bytes = ByteArray(bufferInfo.size)
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        buffer.get(bytes)
                        output.add(stripAdtsHeader(bytes))
                        outputPackets++
                        if (outputPackets <= FIRST_PACKET_LOG_COUNT) {
                            Log.i(
                                TAG,
                                "AAC-ELD microphone packet=$outputPackets bytes=${bytes.size} " +
                                    "head=${bytes.copyOf(minOf(bytes.size, 16)).toHexString()}",
                            )
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
        return output
    }

    override fun close() {
        if (closed) return
        closed = true
        val codec = codec ?: return
        try {
            codec.stop()
        } catch (_: Exception) {
            // Best effort.
        }
        try {
            codec.release()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MAX_INPUT_BYTES = 8_192
        private const val FIRST_PACKET_LOG_COUNT = 3

        /**
         * Some ROM encoders wrap AAC output in ADTS despite raw being requested.
         * ADTS cannot represent the ELD profile, so strip the 7/9-byte header if present.
         */
        internal fun stripAdtsHeader(frame: ByteArray): ByteArray {
            if (frame.size < 7) return frame
            val sync = (frame[0].toInt() and 0xff) == 0xff && (frame[1].toInt() and 0xf6) == 0xf0
            if (!sync) return frame
            val headerBytes = if (frame[1].toInt() and 0x01 == 0) 9 else 7
            if (frame.size <= headerBytes) return frame
            return frame.copyOfRange(headerBytes, frame.size)
        }
    }
}

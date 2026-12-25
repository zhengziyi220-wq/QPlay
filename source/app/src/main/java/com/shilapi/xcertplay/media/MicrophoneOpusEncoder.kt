package com.shilapi.xcertplay.media

import java.io.Closeable

/** Encodes fixed-size PCM frames into raw access units for the CarPlay microphone uplink. */
internal interface MicrophoneFrameEncoder : Closeable {
    /** Short implementation name for diagnostic reports. */
    val implementation: String

    val available: Boolean

    /** Encodes one little-endian 16-bit PCM frame and returns the access units it produced. */
    fun encode(pcm: ByteArray): List<ByteArray>
}

/** Compatibility alias: the Opus path predates the AAC-ELD encoder. */
internal typealias MicrophoneOpusEncoder = MicrophoneFrameEncoder

internal object MicrophoneOpusEncoders {
    /**
     * Use the platform encoder for an already negotiated Opus stream. Devices without one advertise
     * only PCM input formats; changing the payload codec after negotiation would corrupt the stream.
     */
    fun create(
        bitrate: Int,
        platform: (Int) -> MicrophoneOpusEncoder = { OpusEncoder(it) },
    ): MicrophoneOpusEncoder? {
        val platformEncoder = platform(bitrate)
        if (platformEncoder.available) return platformEncoder
        platformEncoder.close()
        return null
    }
}

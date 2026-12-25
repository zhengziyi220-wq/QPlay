package com.shilapi.xcertplay.media

/**
 * Jitter buffer for CarPlay music. Default 100 ms aligns with the H5 head unit
 * (user-adjustable 50–500 ms via CarPlayAudioPreferences.mediaBufferMs);
 * wireless links with radio gaps can raise it. Calls, Siri and navigation
 * prompts keep the small low-latency buffer regardless.
 */
object MediaAudioBuffer {
    const val DEFAULT_MILLIS = CarPlayAudioSettings.DEFAULT_MEDIA_BUFFER_MS
    const val MIN_MILLIS = CarPlayAudioSettings.MIN_MEDIA_BUFFER_MS
    const val MAX_MILLIS = CarPlayAudioSettings.MAX_MEDIA_BUFFER_MS
    val presets = listOf(50, DEFAULT_MILLIS, 200, 300, MAX_MILLIS)

    private const val HEADROOM_MILLIS = 200 // room above the start level so bursts after a gap fit
    private const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
    private const val MIN_START_BUFFER_BYTES = 4 * 1024

    /** 钳制到 50–500ms（不再只认预设档，设置页可给任意值）。 */
    fun sanitize(millis: Int): Int = CarPlayAudioSettings.clampMediaBufferMs(millis)

    data class Plan(val trackBufferBytes: Int, val startBytes: Int)

    /** AudioTrack capacity and the amount to queue before play() for one output stream. */
    fun plan(audioType: String, sampleRate: Int, channels: Int, minBufferBytes: Int, mediaMillis: Int): Plan {
        val lowLatency = Plan(
            trackBufferBytes = maxOf(minBufferBytes * 4, MIN_TRACK_BUFFER_BYTES),
            startBytes = maxOf(minBufferBytes, MIN_START_BUFFER_BYTES),
        )
        if (audioType != "media") return lowLatency
        val bytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
        val start = (bytesPerSecond * sanitize(mediaMillis) / 1000).toInt()
        val capacity = (bytesPerSecond * (sanitize(mediaMillis) + HEADROOM_MILLIS) / 1000).toInt()
        return Plan(
            trackBufferBytes = maxOf(capacity, lowLatency.trackBufferBytes),
            startBytes = maxOf(start, lowLatency.startBytes),
        )
    }

    /**
     * The device may grant a smaller AudioTrack than requested. Writes block while the track is
     * paused and full, so the start level must stay below the real capacity or play() never runs.
     */
    fun startBytesFor(plannedStartBytes: Int, actualCapacityBytes: Int, writeChunkBytes: Int): Int {
        if (actualCapacityBytes <= 0) return plannedStartBytes
        return minOf(plannedStartBytes, actualCapacityBytes - writeChunkBytes).coerceAtLeast(writeChunkBytes)
    }
}

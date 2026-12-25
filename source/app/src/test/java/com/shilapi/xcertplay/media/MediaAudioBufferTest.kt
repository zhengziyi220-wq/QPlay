package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAudioBufferTest {
    @Test fun sanitizeClampsToFiftyThroughFiveHundred() {
        assertEquals(100, MediaAudioBuffer.DEFAULT_MILLIS)
        assertEquals(50, MediaAudioBuffer.sanitize(0))
        assertEquals(50, MediaAudioBuffer.sanitize(49))
        assertEquals(100, MediaAudioBuffer.sanitize(100))
        // 不再只认预设档：任意值钳制后原样保留。
        assertEquals(123, MediaAudioBuffer.sanitize(123))
        assertEquals(500, MediaAudioBuffer.sanitize(501))
        assertEquals(500, MediaAudioBuffer.sanitize(10_000))
    }

    @Test fun mediaPlanStartsAtConfiguredMillis() {
        // 48kHz 立体声 16bit = 192000 B/s；100ms 起播 = 19200 B。
        val plan = MediaAudioBuffer.plan("media", 48_000, 2, minBufferBytes = 4096, mediaMillis = 100)
        assertEquals(19_200, plan.startBytes)
        // 容量 = 起播 + 200ms 余量。
        assertEquals(57_600, plan.trackBufferBytes)

        val bigger = MediaAudioBuffer.plan("media", 48_000, 2, minBufferBytes = 4096, mediaMillis = 300)
        assertEquals(57_600, bigger.startBytes)
        assertTrue(bigger.trackBufferBytes > plan.trackBufferBytes)
    }

    @Test fun mediaPlanClampsOutOfRangeMillis() {
        val low = MediaAudioBuffer.plan("media", 48_000, 2, minBufferBytes = 1024, mediaMillis = 1)
        assertEquals(9_600, low.startBytes) // 按 50ms 算
        val high = MediaAudioBuffer.plan("media", 48_000, 2, minBufferBytes = 1024, mediaMillis = 9999)
        assertEquals(96_000, high.startBytes) // 按 500ms 算
    }

    @Test fun nonMediaKeepsLowLatencyPlanRegardlessOfSetting() {
        for (type in listOf("telephony", "speechRecognition", "alert", "default")) {
            val plan = MediaAudioBuffer.plan(type, 48_000, 2, minBufferBytes = 4096, mediaMillis = 500)
            assertEquals(16_384, plan.trackBufferBytes)
            assertEquals(4_096, plan.startBytes)
        }
    }

    @Test fun startBytesStayBelowActualCapacity() {
        assertEquals(900, MediaAudioBuffer.startBytesFor(5_000, actualCapacityBytes = 1_000, writeChunkBytes = 100))
        assertEquals(100, MediaAudioBuffer.startBytesFor(50, actualCapacityBytes = 1_000, writeChunkBytes = 100))
        assertEquals(5_000, MediaAudioBuffer.startBytesFor(5_000, actualCapacityBytes = 0, writeChunkBytes = 100))
    }

    @Test fun settingsNormalizedClampsBuffer() {
        assertEquals(50, CarPlayAudioSettings(mediaBufferMs = 1).normalized().mediaBufferMs)
        assertEquals(500, CarPlayAudioSettings(mediaBufferMs = 9999).normalized().mediaBufferMs)
        assertEquals(100, CarPlayAudioSettings().normalized().mediaBufferMs)
    }
}

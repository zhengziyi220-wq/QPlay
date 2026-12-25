package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MicrophoneLevelTest {
    private fun pcmOf(vararg samples: Int): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            bytes[index * 2] = sample.toByte()
            bytes[index * 2 + 1] = (sample shr 8).toByte()
        }
        return bytes
    }

    private fun sampleAt(pcm: ByteArray, index: Int): Int =
        (pcm[index * 2].toInt() and 0xff) or (pcm[index * 2 + 1].toInt() shl 8)

    @Test fun analyzePeakAndRms() {
        val level = MicrophoneLevels.analyze(pcmOf(0, 16_384, -16_384, 8_192))
        assertEquals(16_384, level.peak)
        // rms = sqrt((0 + 16384^2 + 16384^2 + 8192^2) / 4)
        assertEquals(12_288.0, level.rms, 1.0)
        assertEquals(-6.02, level.peakDbfs, 0.1)
        assertFalse(level.isSilent)
    }

    @Test fun analyzeSilenceAndFullScale() {
        val silent = MicrophoneLevels.analyze(ByteArray(960))
        assertEquals(0, silent.peak)
        assertTrue(silent.isSilent)
        assertEquals(Double.NEGATIVE_INFINITY, silent.rmsDbfs, 0.0)
        assertEquals(0.0f, silent.normalized, 0.001f)

        val full = MicrophoneLevels.analyze(pcmOf(-32_768, 32_767))
        assertEquals(32_768, full.peak)
        assertEquals(0.0, full.peakDbfs, 0.01)
    }

    @Test fun silenceThresholdBoundary() {
        assertTrue(MicrophoneLevels.analyze(pcmOf(8, -8, 3)).isSilent)
        assertFalse(MicrophoneLevels.analyze(pcmOf(9, 0, 0)).isSilent)
        // 正常底噪/说话远高于阈值。
        assertFalse(MicrophoneLevels.analyze(pcmOf(200, -150, 100)).isSilent)
    }

    @Test fun gainPercentAppliesAndClamps() {
        val pcm = pcmOf(1_000, -1_000, 20_000, -20_000)
        MicrophoneLevels.applyGainPercent(pcm, 200)
        assertEquals(2_000, sampleAt(pcm, 0))
        assertEquals(-2_000, sampleAt(pcm, 1))
        assertEquals(32_767, sampleAt(pcm, 2))
        assertEquals(-32_768, sampleAt(pcm, 3))

        val halved = pcmOf(1_000, -999)
        MicrophoneLevels.applyGainPercent(halved, 50)
        assertEquals(500, sampleAt(halved, 0))
        assertTrue(abs(sampleAt(halved, 1) - -499) <= 1)

        val unchanged = pcmOf(12_345, -12_345)
        MicrophoneLevels.applyGainPercent(unchanged, 100)
        assertEquals(12_345, sampleAt(unchanged, 0))

        val muted = pcmOf(12_345, -12_345)
        MicrophoneLevels.applyGainPercent(muted, 0)
        assertEquals(0, sampleAt(muted, 0))
        assertEquals(0, sampleAt(muted, 1))
    }

    @Test fun silenceDetectorTriggersAfterContinuousSilence() {
        val detector = SilenceDetector(requiredSilentMillis = 2_000, maxRotations = 3)
        val silent = MicrophoneLevels.analyze(ByteArray(320))
        // 20ms 一帧：99 帧不触发，第 100 帧触发。
        repeat(99) { assertFalse(detector.onFrame(silent, 20)) }
        assertTrue(detector.onFrame(silent, 20))
        assertEquals(1, detector.rotations)
        // 触发后计时清零，需要再积累满一个阈值。
        repeat(99) { assertFalse(detector.onFrame(silent, 20)) }
        assertTrue(detector.onFrame(silent, 20))
    }

    @Test fun silenceDetectorStopsAfterHearingAudio() {
        val detector = SilenceDetector(requiredSilentMillis = 100, maxRotations = 3)
        val silent = MicrophoneLevels.analyze(ByteArray(320))
        val voice = MicrophoneLevels.analyze(pcmOf(5_000, -5_000, 4_000))
        repeat(4) { assertFalse(detector.onFrame(silent, 20)) }
        assertFalse(detector.onFrame(voice, 20))
        assertTrue(detector.heardAudio)
        // 听到声音后即使再静默也不轮换，且静默计时被清零。
        repeat(50) { assertFalse(detector.onFrame(silent, 20)) }
        assertEquals(0, detector.rotations)
    }

    @Test fun silenceDetectorCapsRotations() {
        val detector = SilenceDetector(requiredSilentMillis = 20, maxRotations = 2)
        val silent = MicrophoneLevels.analyze(ByteArray(320))
        assertTrue(detector.onFrame(silent, 20))
        assertTrue(detector.onFrame(silent, 20))
        assertFalse(detector.onFrame(silent, 20))
        assertEquals(2, detector.rotations)
    }

    @Test fun inputSourceCandidatesAndRotation() {
        assertEquals(
            MicInputSource.VOICE_COMMUNICATION,
            MicInputSourcePolicy.candidates("telephony").first(),
        )
        assertEquals(
            MicInputSource.VOICE_RECOGNITION,
            MicInputSourcePolicy.candidates("speechRecognition").first(),
        )
        assertEquals(MicInputSource.MIC, MicInputSourcePolicy.candidates("default").first())

        val tried = mutableSetOf(MicInputSource.VOICE_RECOGNITION)
        assertEquals(
            MicInputSource.VOICE_COMMUNICATION,
            MicInputSourcePolicy.next("speechrecognition", tried),
        )
        tried += MicInputSource.VOICE_COMMUNICATION
        tried += MicInputSource.MIC
        assertEquals(MicInputSource.DEFAULT, MicInputSourcePolicy.next("speechrecognition", tried))
        tried += MicInputSource.DEFAULT
        assertNull(MicInputSourcePolicy.next("speechrecognition", tried))
        // 候选无重复。
        for (type in listOf("telephony", "speechrecognition", "default", "media")) {
            val candidates = MicInputSourcePolicy.candidates(type)
            assertEquals(candidates.size, candidates.toSet().size)
        }
    }

    @Test fun levelAccumulatorSummary() {
        val accumulator = MicLevelAccumulator()
        accumulator.add(MicrophoneLevels.analyze(ByteArray(320)))
        accumulator.add(MicrophoneLevels.analyze(pcmOf(16_384, -16_384)))
        val summary = accumulator.summary()
        assertEquals(2, summary.frames)
        assertEquals(1, summary.silentFrames)
        assertEquals(16_384, summary.maxPeak)
        assertFalse(summary.allSilent)

        val silentOnly = MicLevelAccumulator()
        silentOnly.add(MicrophoneLevels.analyze(ByteArray(320)))
        assertTrue(silentOnly.summary().allSilent)
    }

    @Test fun failedRotationRetriesSameCandidateUntilCapThenMovesToNext() {
        val tried = mutableSetOf(MicInputSource.MIC)
        val failures = mutableMapOf<MicInputSource, Int>()
        val candidate = MicInputSourcePolicy.next("default", tried)
        assertEquals(MicInputSource.VOICE_COMMUNICATION, candidate)
        // 第一次失败（瞬时）：不消耗候选，下次重试同一候选。
        assertFalse(
            MicInputSourcePolicy.recordRotationAttempt(
                tried, failures, candidate!!, success = false,
            ),
        )
        assertEquals(candidate, MicInputSourcePolicy.next("default", tried))
        // 第二次仍失败（永久不可用）：达上限，放弃该候选、改试下一候选，
        // 不再无限重试同一候选反复打断上行。
        assertTrue(
            MicInputSourcePolicy.recordRotationAttempt(
                tried, failures, candidate, success = false,
            ),
        )
        assertEquals(MicInputSource.DEFAULT, MicInputSourcePolicy.next("default", tried))

        // 未达上限回滚轮换计数可重试；达上限不回滚，本次次数消耗掉。
        val detector = SilenceDetector(requiredSilentMillis = 100, maxRotations = 3)
        val silent = MicrophoneLevels.analyze(ByteArray(320))
        repeat(5) { detector.onFrame(silent, 20) }
        assertEquals(1, detector.rotations)
        detector.onRotationFailed(exhausted = false)
        assertEquals(0, detector.rotations)
        repeat(5) { detector.onFrame(silent, 20) }
        assertEquals(1, detector.rotations)
        detector.onRotationFailed(exhausted = true)
        assertEquals(1, detector.rotations)
    }

    @Test fun permanentlyFailingCandidatesTerminate() {
        // 每候选失败上限 × 候选数有限：逐个放弃后无候选可换，不无限循环。
        val tried = mutableSetOf(MicInputSource.MIC)
        val failures = mutableMapOf<MicInputSource, Int>()
        var attempts = 0
        while (true) {
            val candidate = MicInputSourcePolicy.next("default", tried) ?: break
            attempts++
            MicInputSourcePolicy.recordRotationAttempt(tried, failures, candidate, success = false)
            assertTrue(attempts <= 3 * MicInputSourcePolicy.MAX_FAILURES_PER_CANDIDATE)
        }
        assertEquals(3 * MicInputSourcePolicy.MAX_FAILURES_PER_CANDIDATE, attempts)
        assertNull(MicInputSourcePolicy.next("default", tried))
    }
}

package com.qplay.hicar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicSilencePolicyTest {

    @Test
    fun `连续静默满2秒才轮换`() {
        val detector = MicSilenceDetector()
        // 99 块 × 20ms = 1980ms，还差一点。
        repeat(99) { assertFalse(detector.onChunk(peak = 0, chunkMillis = 20)) }
        assertTrue(detector.onChunk(peak = 0, chunkMillis = 20))
        assertEquals(1, detector.rotations)
        // 触发后计时清零，下一次要再积累满 2 秒。
        repeat(99) { assertFalse(detector.onChunk(peak = 0, chunkMillis = 20)) }
        assertTrue(detector.onChunk(peak = 0, chunkMillis = 20))
    }

    @Test
    fun `听到真实声音后永久停用轮换`() {
        val detector = MicSilenceDetector()
        repeat(50) { detector.onChunk(peak = 0, chunkMillis = 20) }
        assertFalse(detector.onChunk(peak = 1000, chunkMillis = 20))
        assertTrue(detector.heardAudio)
        repeat(500) { assertFalse(detector.onChunk(peak = 0, chunkMillis = 20)) }
        assertEquals(0, detector.rotations)
    }

    @Test
    fun `个位数噪声仍算静默 底噪不算`() {
        val detector = MicSilenceDetector()
        repeat(100) { detector.onChunk(peak = MicSilenceDetector.SILENCE_PEAK_THRESHOLD, chunkMillis = 20) }
        assertEquals(1, detector.rotations)
        assertFalse(detector.heardAudio)

        val noisy = MicSilenceDetector()
        assertFalse(noisy.onChunk(peak = MicSilenceDetector.SILENCE_PEAK_THRESHOLD + 1, chunkMillis = 20))
        assertTrue(noisy.heardAudio)
    }

    @Test
    fun `轮换次数有上限`() {
        val detector = MicSilenceDetector()
        var triggers = 0
        repeat(100 * 10) {
            if (detector.onChunk(peak = 0, chunkMillis = 20)) triggers++
        }
        assertEquals(MicSilenceDetector.MAX_ROTATIONS, triggers)
    }

    @Test
    fun `音源轮换顺序 首选通话源 试完返回空`() {
        val tried = mutableSetOf<HiCarMicSource>()
        val order = mutableListOf<HiCarMicSource>()
        while (true) {
            val next = MicSourcePolicy.next(tried) ?: break
            order += next
            tried += next
        }
        assertEquals(
            listOf(
                HiCarMicSource.VOICE_COMMUNICATION,
                HiCarMicSource.MIC,
                HiCarMicSource.VOICE_RECOGNITION,
                HiCarMicSource.DEFAULT,
            ),
            order,
        )
        assertNull(MicSourcePolicy.next(tried))
    }

    @Test
    fun `内置麦下标取第一个 没有返回空`() {
        // 假设 TYPE_BUILTIN_MIC=15、TYPE_BLUETOOTH_SCO=7、TYPE_WIRED_HEADSET=22。
        assertEquals(1, MicDevicePolicy.preferredBuiltinMicIndex(listOf(7, 15, 22), builtinMicType = 15))
        assertEquals(0, MicDevicePolicy.preferredBuiltinMicIndex(listOf(15, 15), builtinMicType = 15))
        assertNull(MicDevicePolicy.preferredBuiltinMicIndex(listOf(7, 22), builtinMicType = 15))
        assertNull(MicDevicePolicy.preferredBuiltinMicIndex(emptyList(), builtinMicType = 15))
    }

    @Test
    fun `轮换失败未达上限重试同一候选 达上限轮换下一候选`() {
        val tried = mutableSetOf(HiCarMicSource.VOICE_COMMUNICATION)
        val failures = mutableMapOf<HiCarMicSource, Int>()
        val candidate = MicSourcePolicy.next(tried)
        assertEquals(HiCarMicSource.MIC, candidate)
        // 第一次失败（瞬时）：不消耗候选，下次重试同一候选。
        assertFalse(
            MicSourcePolicy.recordRotationAttempt(tried, failures, candidate!!, success = false),
        )
        assertEquals(candidate, MicSourcePolicy.next(tried))
        // 第二次仍失败（永久不可用）：达上限，放弃该候选、改试下一候选，
        // 不再无限重试同一候选反复打断上行。
        assertTrue(
            MicSourcePolicy.recordRotationAttempt(tried, failures, candidate, success = false),
        )
        assertEquals(HiCarMicSource.VOICE_RECOGNITION, MicSourcePolicy.next(tried))
        // 成功开录消耗候选并清失败记账。
        assertTrue(
            MicSourcePolicy.recordRotationAttempt(
                tried, failures, HiCarMicSource.VOICE_RECOGNITION, success = true,
            ),
        )
        assertEquals(HiCarMicSource.DEFAULT, MicSourcePolicy.next(tried))

        // 未达上限回滚轮换计数可重试；达上限不回滚，本次次数消耗掉。
        val detector = MicSilenceDetector()
        repeat(100) { detector.onChunk(peak = 0, chunkMillis = 20) }
        assertEquals(1, detector.rotations)
        detector.onRotationFailed(exhausted = false)
        assertEquals(0, detector.rotations)
        repeat(100) { detector.onChunk(peak = 0, chunkMillis = 20) }
        assertEquals(1, detector.rotations)
        detector.onRotationFailed(exhausted = true)
        assertEquals(1, detector.rotations)
    }

    @Test
    fun `全部候选永久失败时轮换有上限必然终止`() {
        // 每候选失败上限 × 候选数有限：逐个放弃后无候选可换，不无限循环。
        val tried = mutableSetOf(HiCarMicSource.VOICE_COMMUNICATION)
        val failures = mutableMapOf<HiCarMicSource, Int>()
        var attempts = 0
        while (true) {
            val candidate = MicSourcePolicy.next(tried) ?: break
            attempts++
            MicSourcePolicy.recordRotationAttempt(tried, failures, candidate, success = false)
            assertTrue(attempts <= 3 * MicSourcePolicy.MAX_FAILURES_PER_CANDIDATE)
        }
        assertEquals(3 * MicSourcePolicy.MAX_FAILURES_PER_CANDIDATE, attempts)
        assertNull(MicSourcePolicy.next(tried))
    }
}

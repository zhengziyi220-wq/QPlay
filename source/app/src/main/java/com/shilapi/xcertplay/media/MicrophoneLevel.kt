package com.shilapi.xcertplay.media

import kotlin.math.log10
import kotlin.math.sqrt

/** 一帧 PCM 的电平。peak/rms 是 16-bit 采样幅度，dBFS 以满幅为 0。 */
data class MicLevel(
    val peak: Int,
    val rms: Double,
    val peakDbfs: Double,
    val rmsDbfs: Double,
) {
    /** 给设置页电平条用的 0..1：RMS 在 -60..0 dBFS 之间线性映射。 */
    val normalized: Float
        get() = ((rmsDbfs + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()

    val isSilent: Boolean get() = MicrophoneLevels.isSilent(this)
}

/**
 * 麦克风电平计算、静默判定与增益应用的纯函数，不碰 Android API，可直接 JVM 单测。
 * PCM 一律是小端 16-bit（AudioRecord 的原生格式，增益在转大端/编码之前应用）。
 */
object MicrophoneLevels {
    /**
     * 静默峰值阈值（16-bit 幅度）。真静默（输入源选错、被系统静音、HAL 没数据）
     * 是全零或个位数噪声；正常环境底噪峰值也远高于此。约 -72 dBFS。
     */
    const val SILENCE_PEAK_THRESHOLD = 8

    const val FULL_SCALE = 32_768.0

    fun analyze(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): MicLevel {
        val samples = (length.coerceAtLeast(0)) / 2
        if (samples == 0) return MicLevel(0, 0.0, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY)
        var peak = 0
        var sumSquares = 0.0
        var index = offset
        repeat(samples) {
            val sample = (pcm[index].toInt() and 0xff) or (pcm[index + 1].toInt() shl 8)
            val magnitude = if (sample == -32_768) 32_768 else kotlin.math.abs(sample)
            if (magnitude > peak) peak = magnitude
            sumSquares += sample.toDouble() * sample
            index += 2
        }
        val rms = sqrt(sumSquares / samples)
        return MicLevel(
            peak = peak,
            rms = rms,
            peakDbfs = dbfs(peak.toDouble()),
            rmsDbfs = dbfs(rms),
        )
    }

    fun dbfs(amplitude: Double): Double =
        if (amplitude <= 0.0) Double.NEGATIVE_INFINITY else 20.0 * log10(amplitude / FULL_SCALE)

    fun isSilent(level: MicLevel, peakThreshold: Int = SILENCE_PEAK_THRESHOLD): Boolean =
        level.peak <= peakThreshold

    /**
     * 把增益百分比原地应用到小端 16-bit PCM，超出满幅的采样钳位（硬削波）。
     * 100% 时直接返回不改动；0% 时全部清零。
     */
    fun applyGainPercent(
        pcm: ByteArray,
        gainPercent: Int,
        offset: Int = 0,
        length: Int = pcm.size - offset,
    ) {
        if (gainPercent == 100) return
        val samples = (length.coerceAtLeast(0)) / 2
        var index = offset
        repeat(samples) {
            val sample = (pcm[index].toInt() and 0xff) or (pcm[index + 1].toInt() shl 8)
            val scaled = (sample.toLong() * gainPercent / 100L)
                .coerceIn(-32_768L, 32_767L).toInt()
            pcm[index] = scaled.toByte()
            pcm[index + 1] = (scaled shr 8).toByte()
            index += 2
        }
    }
}

/**
 * 连续静默检测状态机：自检只在「还没听到过任何声音」时进行。
 *
 * 一旦听到真实声音就永久停用轮换——用户只是还没开口时轮换输入源是自检，
 * 已经在说话时换源只会把通话/Siri 弄断。轮换次数有上限，换完候选源就停，
 * 避免在真安静环境里无限重建 AudioRecord。
 */
internal class SilenceDetector(
    private val requiredSilentMillis: Long = DEFAULT_REQUIRED_SILENT_MS,
    private val maxRotations: Int = DEFAULT_MAX_ROTATIONS,
    private val peakThreshold: Int = MicrophoneLevels.SILENCE_PEAK_THRESHOLD,
) {
    var heardAudio: Boolean = false
        private set
    var rotations: Int = 0
        private set
    private var silentMillis: Long = 0

    /**
     * 喂一帧。返回 true 表示连续静默已达阈值、调用方应轮换到下一个输入源；
     * 返回后内部计时清零，下一次触发需要再积累满一个阈值时长。
     */
    fun onFrame(level: MicLevel, frameMillis: Long): Boolean {
        if (!MicrophoneLevels.isSilent(level, peakThreshold)) {
            heardAudio = true
            silentMillis = 0
            return false
        }
        if (heardAudio || rotations >= maxRotations) return false
        silentMillis += frameMillis.coerceAtLeast(0)
        if (silentMillis < requiredSilentMillis) return false
        silentMillis = 0
        rotations++
        return true
    }

    /**
     * 轮换尝试失败（新源开不出来、已恢复旧源）时处理本次计数：
     * 未达候选失败上限（[exhausted]=false）回滚计数，积累满下一个静默阈值后
     * 重试同一候选（容忍单客户端 HAL 释放未净的瞬时失败）；已达上限
     * （[exhausted]=true）不回滚——该候选已被记为试过，本次轮换次数消耗掉，
     * 下一个静默阈值改试下一候选。永久开不出来的候选不能无限重试：
     * 每 2 秒停旧开新再恢复，只会反复打断上行、永远轮不到后面的候选。
     */
    fun onRotationFailed(exhausted: Boolean = false) {
        if (!exhausted && rotations > 0) rotations--
    }

    companion object {
        /** 连续静默多久判定当前输入源没声音。太短会误伤用户开口前的停顿。 */
        const val DEFAULT_REQUIRED_SILENT_MS = 2_000L

        /** 最多轮换几次输入源（候选源通常 4 个，换 3 次正好试完）。 */
        const val DEFAULT_MAX_ROTATIONS = 3
    }
}

/** 麦克风输入源的纯枚举，Android 层映射到 MediaRecorder.AudioSource。 */
enum class MicInputSource {
    MIC,
    VOICE_COMMUNICATION,
    VOICE_RECOGNITION,
    CAMCORDER,
    DEFAULT,
}

/** 各 audioType 的输入源候选顺序：首选与历史行为一致，后面是静默轮换的重试顺序。 */
internal object MicInputSourcePolicy {
    fun candidates(audioType: String): List<MicInputSource> = when (audioType.lowercase()) {
        "telephony" -> listOf(
            MicInputSource.VOICE_COMMUNICATION,
            MicInputSource.MIC,
            MicInputSource.VOICE_RECOGNITION,
            MicInputSource.DEFAULT,
        )
        "speechrecognition" -> listOf(
            MicInputSource.VOICE_RECOGNITION,
            MicInputSource.VOICE_COMMUNICATION,
            MicInputSource.MIC,
            MicInputSource.DEFAULT,
        )
        else -> listOf(
            MicInputSource.MIC,
            MicInputSource.VOICE_COMMUNICATION,
            MicInputSource.DEFAULT,
            MicInputSource.CAMCORDER,
        )
    }

    /** 下一个还没试过的候选源；都试过了返回 null。 */
    fun next(audioType: String, tried: Set<MicInputSource>): MicInputSource? =
        candidates(audioType).firstOrNull { it !in tried }

    /**
     * 同一候选最多失败几次就放弃它、改试下一候选。先停旧后开新仍失败，
     * 第一次可能是 HAL 释放未净的瞬时失败，值得重试；连续两次都开不出来
     * 基本是该音源在此 ROM 上永久不可用，再重试只会每 2 秒打断一次上行。
     */
    const val MAX_FAILURES_PER_CANDIDATE = 2

    /**
     * 轮换结果记账。成功开录把候选记入已试集合；失败先记一次失败次数，
     * 未达 [MAX_FAILURES_PER_CANDIDATE] 不消耗候选（下个静默阈值重试同一
     * 候选），达到上限才把候选记入已试集合、轮换到下一候选——候选总数
     * 与每候选失败次数都有上限，轮换必然终止。
     *
     * @return 候选是否已被消耗（成功，或失败达上限被放弃）。
     */
    fun recordRotationAttempt(
        tried: MutableSet<MicInputSource>,
        failures: MutableMap<MicInputSource, Int>,
        candidate: MicInputSource,
        success: Boolean,
    ): Boolean {
        if (success) {
            tried += candidate
            failures.remove(candidate)
            return true
        }
        val count = (failures[candidate] ?: 0) + 1
        failures[candidate] = count
        if (count < MAX_FAILURES_PER_CANDIDATE) return false
        tried += candidate
        return true
    }
}

/** 电平测试的汇总统计（设置页「测试麦克风」结束时展示）。 */
data class MicLevelSummary(
    val frames: Int,
    val silentFrames: Int,
    val maxPeak: Int,
    val maxPeakDbfs: Double,
    val averageRmsDbfs: Double,
) {
    /** 全程静默：多半是输入源不对、没权限或麦克风被占用。 */
    val allSilent: Boolean get() = frames > 0 && silentFrames == frames
}

internal class MicLevelAccumulator {
    private var frames = 0
    private var silentFrames = 0
    private var maxPeak = 0
    private var rmsSum = 0.0

    fun add(level: MicLevel) {
        frames++
        if (level.isSilent) silentFrames++
        if (level.peak > maxPeak) maxPeak = level.peak
        rmsSum += level.rms
    }

    fun summary(): MicLevelSummary = MicLevelSummary(
        frames = frames,
        silentFrames = silentFrames,
        maxPeak = maxPeak,
        maxPeakDbfs = MicrophoneLevels.dbfs(maxPeak.toDouble()),
        averageRmsDbfs = if (frames == 0) Double.NEGATIVE_INFINITY
        else MicrophoneLevels.dbfs(rmsSum / frames),
    )
}

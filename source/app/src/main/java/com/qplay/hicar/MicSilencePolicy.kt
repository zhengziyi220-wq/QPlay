package com.qplay.hicar

/**
 * HiCar 麦克风静默自检的纯决策（仿 CarPlay 的 SilenceDetector / MicrophoneDevicePolicy），
 * 不碰 Android API，可直接 JVM 单测。接线见 [HiCarMicCapture]。
 *
 * 为什么需要：车机上 AudioRecord 开得出来不等于采得到声音——音源被 ROM 路由到没接的麦、
 * 或内置麦偏好钉错设备时，采到的全是静音，手机那头听不到，日志里却一切正常。
 * 自检只在「还没听到过任何声音」时进行：连续静默满 [REQUIRED_SILENT_MS] 就轮换到下一个
 * 音源并解除内置麦偏好（让系统可路由到其它设备，避免偏好把轮换锁死在同一支麦上）；
 * 一旦听到真实声音就永久停用轮换——已经在说话时换源只会把通话/助手弄断。
 * 轮换次数有上限，候选音源试完就停，避免真安静环境里无限重建 AudioRecord。
 */
internal class MicSilenceDetector(
    private val requiredSilentMillis: Long = REQUIRED_SILENT_MS,
    private val maxRotations: Int = MAX_ROTATIONS,
    private val peakThreshold: Int = SILENCE_PEAK_THRESHOLD,
) {
    var heardAudio: Boolean = false
        private set
    var rotations: Int = 0
        private set
    private var silentMillis: Long = 0

    /**
     * 喂一块声音的峰值（0～32767）和它的时长。返回 true 表示连续静默已达阈值、
     * 调用方应轮换音源并解除设备偏好；返回后内部计时清零，下一次触发要再积累满一个阈值。
     */
    fun onChunk(peak: Int, chunkMillis: Long): Boolean {
        if (peak > peakThreshold) {
            heardAudio = true
            silentMillis = 0
            return false
        }
        if (heardAudio || rotations >= maxRotations) return false
        silentMillis += chunkMillis.coerceAtLeast(0)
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
        /** 连续静默多久判定当前音源/设备没声音。太短会误伤用户开口前的停顿（与 CarPlay 一致）。 */
        const val REQUIRED_SILENT_MS = 2_000L

        /** 最多轮换几次（候选音源 4 个，换 3 次正好试完）。 */
        const val MAX_ROTATIONS = 3

        /** 峰值不高于这个数算静默：约 -72 dBFS，全零或个位数噪声；正常环境底噪远高于此（与 CarPlay 一致）。 */
        const val SILENCE_PEAK_THRESHOLD = 8
    }
}

/** 麦克风音源的纯枚举，Android 层映射到 MediaRecorder.AudioSource。 */
internal enum class HiCarMicSource {
    VOICE_COMMUNICATION,
    MIC,
    VOICE_RECOGNITION,
    DEFAULT,
}

/**
 * 音源候选顺序：首选与此前 platform MicCapture 的行为一致（VOICE_COMMUNICATION 优先，
 * 系统按通话处理、常自带回声消除；开不了退 MIC），后面是静默轮换的重试顺序。
 */
internal object MicSourcePolicy {
    val CANDIDATES: List<HiCarMicSource> = listOf(
        HiCarMicSource.VOICE_COMMUNICATION,
        HiCarMicSource.MIC,
        HiCarMicSource.VOICE_RECOGNITION,
        HiCarMicSource.DEFAULT,
    )

    /** 下一个还没试过的候选源；都试过了返回 null。 */
    fun next(tried: Set<HiCarMicSource>): HiCarMicSource? =
        CANDIDATES.firstOrNull { it !in tried }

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
        tried: MutableSet<HiCarMicSource>,
        failures: MutableMap<HiCarMicSource, Int>,
        candidate: HiCarMicSource,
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

/** 内置麦偏好的纯决策：Android 层把 AudioDeviceInfo.type 列表与 TYPE_BUILTIN_MIC 传进来。 */
internal object MicDevicePolicy {
    /**
     * 返回首个内置麦在 [deviceTypes] 中的下标；没有内置麦返回 null
     * （不设偏好，交给系统路由）。多个内置麦时取系统枚举的第一个。
     */
    fun preferredBuiltinMicIndex(deviceTypes: List<Int>, builtinMicType: Int): Int? =
        deviceTypes.indexOf(builtinMicType).takeIf { it >= 0 }
}

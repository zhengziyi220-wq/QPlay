package com.shilapi.xcertplay.media

/** 向 Android 申请焦点时用的时长类型；纯枚举，Android 层再映射到 AudioManager 常量。 */
internal enum class FocusGainKind {
    /** 长期持有（音乐、通话）。 */
    GAIN,

    /** 短暂持有，结束后系统把焦点还给上一家（导航播报、Siri）。 */
    GAIN_TRANSIENT,

    /** 短暂持有且不许别人出声（预留给强提醒类）。 */
    GAIN_TRANSIENT_EXCLUSIVE,
}

/**
 * 导航 ducking 与焦点类型的纯决策，不碰 Android API，可直接 JVM 单测。
 *
 * ducking 是手动压娱乐声道 AudioTrack 音量，而不是靠系统自动 duck：
 * 档位（安静/响亮）要可控，且同一应用内媒体与导航两条流系统不会互相 duck。
 */
internal object NavDuckingPolicy {
    /** 安静档：娱乐声道压到约 -18 dB。 */
    const val QUIET_GAIN = 0.12f

    /** 响亮档：娱乐声道压到约 -8 dB，音乐还听得清。 */
    const val LOUD_GAIN = 0.40f

    /** H5 对齐档：导航播报时娱乐声道保留 65% 音量（约 -3.7 dB），新默认档。 */
    const val STANDARD_GAIN = 0.65f

    /** 外部应用抢焦点且允许 duck 时娱乐声道的增益。 */
    const val FOCUS_DUCK_GAIN = 0.20f

    /**
     * 安全超时一：导航包到达后这么久还没解出任何 PCM（解码失败/流卡死），
     * 就当播报已结束恢复音量。已解出 PCM 时改按播放进度恢复（见
     * [NavDuckingTimeline]），不再以包到达计时——整段提示音可能突发到达、
     * 在 AudioTrack 缓冲里慢慢播，按到达计时会在提示音还在播时先恢复增益。
     */
    const val NAV_PACKET_TIMEOUT_MS = 2_000L

    /** 提示音预计播完后再多压这么久的尾音余量，覆盖解码/Track 缓冲延迟。 */
    const val NAV_TAIL_MARGIN_MS = 400L

    /**
     * 安全超时二：单次连续 duck 的上限。超过后短暂恢复 [RESTORE_WINDOW_MS]
     * 再重新压——正常播报远短于这个上限，只有状态卡死时才会走到这里。
     */
    const val MAX_DUCK_MS = 30_000L
    const val RESTORE_WINDOW_MS = 1_000L

    /** 这条流是不是导航/提醒类播报（需要压娱乐声道的那一类）。 */
    fun isNavigationPrompt(audioType: String, payloadType: Int): Boolean =
        when (audioType.lowercase()) {
            "alert", "default", "compatibility" -> true
            else -> false
        }

    /** 这条流是不是娱乐声道（被压的那一类）：媒体流或 102 高清音频流。 */
    fun isEntertainment(audioType: String, payloadType: Int): Boolean =
        audioType.equals("media", ignoreCase = true) ||
            (payloadType == AudioChannelMapper.STREAM_TYPE_MAIN_HIGH_AUDIO &&
                !isNavigationPrompt(audioType, payloadType) &&
                audioType.lowercase() !in VOICE_AUDIO_TYPES)

    fun duckGain(level: NavDuckingLevel): Float = when (level) {
        NavDuckingLevel.QUIET -> QUIET_GAIN
        NavDuckingLevel.LOUD -> LOUD_GAIN
        NavDuckingLevel.STANDARD -> STANDARD_GAIN
    }

    /**
     * 当前娱乐声道应有的音量增益（0..1）。
     *
     * @param navStreamActive 是否有导航流处于打开状态
     * @param millisSinceNavDeadline 距 duck 截止时刻（提示音预计播完+尾音余量，
     *   或无 PCM 时的包到达安全超时，见 [NavDuckingTimeline.deadlineMs]）的毫秒数；
     *   <=0 表示提示音还在播/尾音余量内，从未收到包传 [Long.MAX_VALUE]
     * @param duckDurationMillis 本次连续 duck 已持续的毫秒数；未在 duck 传 0
     * @param focusDucked 外部应用持有焦点且系统通知我们可以 duck
     */
    fun entertainmentGain(
        settings: CarPlayAudioSettings,
        navStreamActive: Boolean,
        millisSinceNavDeadline: Long,
        duckDurationMillis: Long,
        focusDucked: Boolean,
    ): Float {
        var gain = 1.0f
        if (settings.navDuckingEnabled && navStreamActive &&
            millisSinceNavDeadline <= 0 &&
            !inRestoreWindow(duckDurationMillis)
        ) {
            gain = minOf(gain, duckGain(settings.navDuckingLevel))
        }
        if (focusDucked) gain = minOf(gain, FOCUS_DUCK_GAIN)
        return gain
    }

    /** 连续 duck 超过上限后的周期性恢复窗口，防止状态卡死时音乐被永久压低。 */
    fun inRestoreWindow(duckDurationMillis: Long): Boolean {
        if (duckDurationMillis <= MAX_DUCK_MS) return false
        val phase = duckDurationMillis % (MAX_DUCK_MS + RESTORE_WINDOW_MS)
        return phase > MAX_DUCK_MS
    }

    /** AudioManager 焦点变化（纯 Int 常量，避免纯层引 Android API）对应的处置。 */
    enum class FocusChangeAction {
        /** 外部应用抢焦点且允许 duck：压低娱乐声道，保留请求等 GAIN。 */
        DUCK,

        /** 焦点回来：清 duck 状态，保留请求。 */
        CLEAR_DUCK,

        /** 暂时丢失：清 duck 状态但保留请求，系统稍后会发 GAIN。 */
        KEEP_REQUEST,

        /**
         * 永久丢失：必须 abandon 旧请求。只从本地表里删掉不 abandon，
         * 系统侧的请求/监听仍注册着（泄漏），后续申请还会与旧请求打架。
         */
        ABANDON_REQUEST,
    }

    fun focusChangeAction(change: Int): FocusChangeAction = when (change) {
        AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> FocusChangeAction.DUCK
        AUDIOFOCUS_GAIN -> FocusChangeAction.CLEAR_DUCK
        AUDIOFOCUS_LOSS -> FocusChangeAction.ABANDON_REQUEST
        else -> FocusChangeAction.KEEP_REQUEST
    }

    // AudioManager 常量值（纯层不引 Android API，数值与框架一致）。
    const val AUDIOFOCUS_GAIN = 1
    const val AUDIOFOCUS_LOSS = -1
    const val AUDIOFOCUS_LOSS_TRANSIENT = -2
    const val AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3

    fun focusGainFor(channel: AudioChannel): FocusGainKind = when (channel) {
        AudioChannel.MEDIA, AudioChannel.PHONE -> FocusGainKind.GAIN
        AudioChannel.NAVIGATION, AudioChannel.ASSISTANT -> FocusGainKind.GAIN_TRANSIENT
    }

    private val VOICE_AUDIO_TYPES = setOf("telephony", "speechrecognition")
}

/**
 * 导航提示音 duck 截止时刻的纯状态机（可单测）：按播放进度而非包到达恢复。
 *
 * 包到达只负责「开始 duck」与无 PCM 时的安全超时；解码出的 PCM 每写入
 * AudioTrack 一段，就按其时长把预计播完时刻往后推（突发到达的整段提示音
 * 在缓冲里排队播放，播完时刻 = 各段时长累加）。截止 = 预计播完 +
 * [NavDuckingPolicy.NAV_TAIL_MARGIN_MS] 尾音余量。截止已过后新包到达视为
 * 新一段播报，状态清零重算。调用方须自行同步（包/PCM/轮询不在同一线程）。
 */
internal class NavDuckingTimeline {
    private var lastPacketMs: Long = 0
    private var playbackEndMs: Long = 0
    private var pcmQueued: Boolean = false
    private var lastPacketArrivalMs: Long = 0

    /**
     * 无 PCM 抑制：一段播报安全超时到期仍没播出 PCM、且包还在连续到
     * （解码死/队列丢包），后续包不许以「新一段」名义重新 duck 把音乐
     * 无限压住；直到包间隔超过 [NO_PCM_GAP_MS]（真停了又来新播报）
     * 或 PCM 真播出来才解除。
     */
    private var noPcmSuppressed: Boolean = false

    fun onPacket(nowMs: Long) {
        val gapMs = if (lastPacketArrivalMs == 0L) Long.MAX_VALUE
        else nowMs - lastPacketArrivalMs
        lastPacketArrivalMs = nowMs
        if (noPcmSuppressed) {
            if (gapMs <= NO_PCM_GAP_MS) return
            noPcmSuppressed = false
            lastPacketMs = 0
            playbackEndMs = 0
            pcmQueued = false
        }
        if (nowMs > deadlineMs()) {
            if (lastPacketMs != 0L && !pcmQueued && gapMs <= NO_PCM_GAP_MS) {
                // 上一段没播出 PCM 就超时、包却没停：抑制重新 duck，
                // 截止保持在过去，增益恢复。
                noPcmSuppressed = true
                return
            }
            lastPacketMs = 0
            playbackEndMs = 0
            pcmQueued = false
        }
        // 只有一段播报的第一个包定安全超时：后续包若一直解不出 PCM，
        // 不许每个包都把截止往后推。真播出 PCM 后截止改按播放进度算，
        // 与包到达无关。
        if (lastPacketMs == 0L) lastPacketMs = nowMs
    }

    /** 一段导航 PCM 已写入播放队列，时长 [durationMs]。 */
    fun onPcmQueued(nowMs: Long, durationMs: Long) {
        if (durationMs <= 0) return
        // PCM 真播出来了：解除无 PCM 抑制，按播放进度重新 duck。
        noPcmSuppressed = false
        // PCM 写入只会发生在包到达之后；截止已过说明是新一段（或上一段的
        // 迟到解码），从现在起算，不把旧播完时刻带进来。
        if (nowMs > deadlineMs()) {
            playbackEndMs = 0
            pcmQueued = false
            if (lastPacketMs == 0L) lastPacketMs = nowMs
        }
        playbackEndMs = maxOf(nowMs, playbackEndMs) + durationMs
        pcmQueued = true
    }

    /**
     * 导航轨真正开始播放（预缓冲攒够或短提示尾等后起播），此刻队列里
     * 已有 [queuedDurationMs] 的 PCM。短提示常攒在预缓冲里等起播
     * （尾等可达数百毫秒），按入队时刻算的播完时刻会早于真实播完，
     * 尾段就逃出 duck——起播时按「现在 + 已排队时长」把播完时刻
     * 往后校正（只推后、不提前：已按入队累加的更晚播完时刻保留）。
     * 这不是新一段播报，即使原截止已过也照样校正同一段的尾巴。
     */
    fun onPlaybackStarted(nowMs: Long, queuedDurationMs: Long) {
        if (queuedDurationMs <= 0) return
        playbackEndMs = maxOf(playbackEndMs, nowMs + queuedDurationMs)
        pcmQueued = true
        if (lastPacketMs == 0L) lastPacketMs = nowMs
    }

    /** duck 应持续到的时刻；从未收到包返回 0。 */
    fun deadlineMs(): Long = when {
        pcmQueued -> playbackEndMs + NavDuckingPolicy.NAV_TAIL_MARGIN_MS
        lastPacketMs != 0L -> lastPacketMs + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS
        else -> 0L
    }

    fun reset() {
        lastPacketMs = 0
        playbackEndMs = 0
        pcmQueued = false
        lastPacketArrivalMs = 0
        noPcmSuppressed = false
    }

    private companion object {
        /** 包间隔超过这个数视为上一段真停了、新播报来了（包间隔通常 ≤100ms）。 */
        const val NO_PCM_GAP_MS = 1_000L
    }
}

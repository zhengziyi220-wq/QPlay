package com.shilapi.xcertplay.media

import android.content.Context

/**
 * 导航播报时娱乐声道压到多低：[QUIET] 压得更狠，[LOUD] 保留更多音乐，
 * [STANDARD] 保留 65% 音量（H5 对齐档，也是新默认，见 NavDuckingPolicy）。
 */
enum class NavDuckingLevel(val storageValue: String) {
    QUIET("quiet"),
    LOUD("loud"),

    /** H5 对齐档：导航播报时娱乐声道保留 65% 音量。 */
    STANDARD("standard_65"),
    ;

    companion object {
        /** 未存过/存量值无效时回 [STANDARD]（旧默认 QUIET 仅对已存 quiet 的用户保留）。 */
        fun fromStorage(value: String?): NavDuckingLevel =
            entries.firstOrNull { it.storageValue == value } ?: STANDARD
    }
}

/** 麦克风上行编码偏好。协商时按此偏好决定向 iPhone 宣告哪种格式，见 MicrophoneCodecPolicy。 */
enum class MicCodecPreference(val storageValue: String) {
    /** 有 AAC-ELD 编码器就用 ELD，否则 Opus，再不行 LPCM。 */
    AUTO("auto"),

    /** 优先 AAC-ELD；本机没有 ELD 编码器时落 Opus，再不行 LPCM。 */
    AAC_ELD("aac_eld"),

    /** 只用 Opus；没有 Opus 编码器时落 LPCM，不跳去 ELD。 */
    OPUS("opus"),

    /** 只用未压缩 PCM。 */
    LPCM("lpcm"),
    ;

    companion object {
        fun fromStorage(value: String?): MicCodecPreference =
            entries.firstOrNull { it.storageValue == value } ?: AUTO
    }
}

/** 一次读取到的 CarPlay 音频设置快照。运行时每帧/每次决策读快照，设置页改完即时生效。 */
data class CarPlayAudioSettings(
    /** 是否为 CarPlay 音频申请 Android 音频焦点。默认开。 */
    val audioFocusEnabled: Boolean = true,
    /** 导航播报时是否压低娱乐声道。默认开。 */
    val navDuckingEnabled: Boolean = true,
    val navDuckingLevel: NavDuckingLevel = NavDuckingLevel.STANDARD,
    /** 麦克风增益百分比，100 = 原样。 */
    val micGainPercent: Int = DEFAULT_MIC_GAIN_PERCENT,
    /** 麦克风连续静默时是否自动轮换输入源重试。默认开。 */
    val micSilenceCheckEnabled: Boolean = true,
    val micCodecPreference: MicCodecPreference = MicCodecPreference.AUTO,
    /** 主媒体（音乐）流缓冲毫秒，默认 100（H5 对齐；旧写死 300），范围 50–500。 */
    val mediaBufferMs: Int = DEFAULT_MEDIA_BUFFER_MS,
    /**
     * AAOS 总线映射开关：开 = default/compatibility 走媒体总线（AUTOMOTIVE_BUS），
     * 关 = 手机兼容映射（MOBILE_COMPATIBLE）。默认关，保持现状。
     * 下一次连接（AndroidMediaSink 重建）生效，不热切换已建 AudioTrack。
     */
    val automotiveBusMappingEnabled: Boolean = false,
) {
    fun normalized(): CarPlayAudioSettings = copy(
        micGainPercent = micGainPercent.coerceIn(MIN_MIC_GAIN_PERCENT, MAX_MIC_GAIN_PERCENT),
        mediaBufferMs = clampMediaBufferMs(mediaBufferMs),
    )

    companion object {
        const val DEFAULT_MIC_GAIN_PERCENT = 100
        const val MIN_MIC_GAIN_PERCENT = 0
        const val MAX_MIC_GAIN_PERCENT = 300

        const val DEFAULT_MEDIA_BUFFER_MS = 100
        const val MIN_MEDIA_BUFFER_MS = 50
        const val MAX_MEDIA_BUFFER_MS = 500

        fun clampMediaBufferMs(value: Int): Int =
            value.coerceIn(MIN_MEDIA_BUFFER_MS, MAX_MEDIA_BUFFER_MS)
    }
}

/**
 * CarPlay 音频设置的独立 SharedPreferences 文件与键名。
 *
 * 设置 UI（协调者整合）与运行时共用这一份定义：UI 通过 [CarPlayAudioPreferences]
 * 的属性读写，运行时通过 [CarPlayAudioPreferences.snapshot] 读取，不要另抄键名。
 */
object CarPlayAudioPreferenceKeys {
    const val FILE = "carplay_audio"
    const val KEY_AUDIO_FOCUS_ENABLED = "audio_focus_enabled"
    const val KEY_NAV_DUCKING_ENABLED = "nav_ducking_enabled"
    const val KEY_NAV_DUCKING_LEVEL = "nav_ducking_level"
    const val KEY_MIC_GAIN_PERCENT = "mic_gain_percent"
    const val KEY_MIC_SILENCE_CHECK_ENABLED = "mic_silence_check_enabled"
    const val KEY_MIC_CODEC_PREFERENCE = "mic_codec_preference"
    const val KEY_MEDIA_BUFFER_MS = "media_buffer_ms"
    const val KEY_AUTOMOTIVE_BUS_MAPPING_ENABLED = "automotive_bus_mapping_enabled"
}

class CarPlayAudioPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(CarPlayAudioPreferenceKeys.FILE, Context.MODE_PRIVATE)

    fun snapshot(): CarPlayAudioSettings = CarPlayAudioSettings(
        audioFocusEnabled = audioFocusEnabled,
        navDuckingEnabled = navDuckingEnabled,
        navDuckingLevel = navDuckingLevel,
        micGainPercent = micGainPercent,
        micSilenceCheckEnabled = micSilenceCheckEnabled,
        micCodecPreference = micCodecPreference,
        mediaBufferMs = mediaBufferMs,
        automotiveBusMappingEnabled = automotiveBusMappingEnabled,
    ).normalized()

    var audioFocusEnabled: Boolean
        get() = prefs.getBoolean(CarPlayAudioPreferenceKeys.KEY_AUDIO_FOCUS_ENABLED, true)
        set(value) = prefs.edit()
            .putBoolean(CarPlayAudioPreferenceKeys.KEY_AUDIO_FOCUS_ENABLED, value).apply()

    var navDuckingEnabled: Boolean
        get() = prefs.getBoolean(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_ENABLED, true)
        set(value) = prefs.edit()
            .putBoolean(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_ENABLED, value).apply()

    var navDuckingLevel: NavDuckingLevel
        get() = NavDuckingLevel.fromStorage(
            prefs.getString(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_LEVEL, null),
        )
        set(value) = prefs.edit()
            .putString(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_LEVEL, value.storageValue).apply()

    var micGainPercent: Int
        get() = prefs.getInt(
            CarPlayAudioPreferenceKeys.KEY_MIC_GAIN_PERCENT,
            CarPlayAudioSettings.DEFAULT_MIC_GAIN_PERCENT,
        ).coerceIn(
            CarPlayAudioSettings.MIN_MIC_GAIN_PERCENT,
            CarPlayAudioSettings.MAX_MIC_GAIN_PERCENT,
        )
        set(value) = prefs.edit().putInt(
            CarPlayAudioPreferenceKeys.KEY_MIC_GAIN_PERCENT,
            value.coerceIn(
                CarPlayAudioSettings.MIN_MIC_GAIN_PERCENT,
                CarPlayAudioSettings.MAX_MIC_GAIN_PERCENT,
            ),
        ).apply()

    var micSilenceCheckEnabled: Boolean
        get() = prefs.getBoolean(CarPlayAudioPreferenceKeys.KEY_MIC_SILENCE_CHECK_ENABLED, true)
        set(value) = prefs.edit()
            .putBoolean(CarPlayAudioPreferenceKeys.KEY_MIC_SILENCE_CHECK_ENABLED, value).apply()

    var micCodecPreference: MicCodecPreference
        get() = MicCodecPreference.fromStorage(
            prefs.getString(CarPlayAudioPreferenceKeys.KEY_MIC_CODEC_PREFERENCE, null),
        )
        set(value) = prefs.edit()
            .putString(CarPlayAudioPreferenceKeys.KEY_MIC_CODEC_PREFERENCE, value.storageValue)
            .apply()

    /** 主媒体缓冲毫秒（50–500，默认 100）。新流建轨时读取，改完下一首/下次连接生效。 */
    var mediaBufferMs: Int
        get() = CarPlayAudioSettings.clampMediaBufferMs(
            prefs.getInt(
                CarPlayAudioPreferenceKeys.KEY_MEDIA_BUFFER_MS,
                CarPlayAudioSettings.DEFAULT_MEDIA_BUFFER_MS,
            ),
        )
        set(value) = prefs.edit().putInt(
            CarPlayAudioPreferenceKeys.KEY_MEDIA_BUFFER_MS,
            CarPlayAudioSettings.clampMediaBufferMs(value),
        ).apply()

    /** AAOS 总线映射开关（默认关 = 现状手机兼容映射）。下一次连接生效。 */
    var automotiveBusMappingEnabled: Boolean
        get() = prefs.getBoolean(
            CarPlayAudioPreferenceKeys.KEY_AUTOMOTIVE_BUS_MAPPING_ENABLED, false,
        )
        set(value) = prefs.edit().putBoolean(
            CarPlayAudioPreferenceKeys.KEY_AUTOMOTIVE_BUS_MAPPING_ENABLED, value,
        ).apply()
}

package com.shilapi.xcertplay.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    /**
     * 主屏缩放倍率（0.3–2.0，默认 1.0）的记录值：缩放已由
     * [CarPlayDisplayPreferences.applyMainDisplayParams] 折算进
     * [widthPixels]/[heightPixels] 与 view/safe insets，/info 宣告的即缩放后像素，
     * 触摸坐标也以缩放后尺寸为准。单独改此字段不会改变宣告尺寸，不要只填它。
     */
    val scale: Float = 1.0f,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,
    /** Preferred listen port; conflicts fall back to an OS-assigned port. Zero requests one directly. */
    val port: Int = 7000,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val microphone: Boolean = false,
    val microphoneOpus: Boolean = true,
    /**
     * 只有 ROM 真能创建对应编解码器时才向手机宣告 Opus（见 AudioCodecAvailability）；
     * Android 4.4 两者都没有，硬宣告会让通知、Siri 与通话全部静音。
     */
    val opusOutputAvailable: Boolean = true,
    val opusInputAvailable: Boolean = true,
    /**
     * AAC-ELD 麦克风编码：只有 MediaCodec 探测确认本机能编能解（见
     * AudioCodecAvailability.aacEldEncoder/aacEldDecoder）且用户偏好允许时，
     * 才在语音流里宣告 ELD 位。默认不宣告——ELD 线上格式未经真机验证前，
     * 不能让 iPhone 选到一个可能解不出的格式；探测失败自然落回 Opus/LPCM。
     */
    val aacEldInputAvailable: Boolean = false,
    val aacEldOutputAvailable: Boolean = false,
    /** 用户麦克风编码偏好是否允许 ELD（偏好为 Opus/LPCM 时置 false）。 */
    val microphoneAacEld: Boolean = true,
    /** 各声道数下本机真能播放/录音的 PCM 采样率；默认全量，兼容未探测能力的调用方与测试。 */
    val pcmOutputMonoRates: Set<Int> = AudioStreamCodec.PCM_RATES.toSet(),
    val pcmOutputStereoRates: Set<Int> = AudioStreamCodec.PCM_RATES.toSet(),
    val pcmInputMonoRates: Set<Int> = AudioStreamCodec.PCM_RATES.toSet(),
    val manufacturer: String = "xcertplay",
    val model: String = "xcertplay",
    val oemLabel: String = "xcertplay",
    val icons: List<AirPlayIcon> = emptyList(),
)

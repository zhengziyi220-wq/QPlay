package com.shilapi.xcertplay.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log

/**
 * 一台 HEVC 解码器的探测结果（纯数据，可单测）。
 *
 * [supportsRequestedSize] 表示该解码器声明能解当前 CarPlay 显示分辨率；
 * 能力查询失败时按「支持」处理（见 [HevcDecoderAvailability]），不因厂商
 * 能力上报不完整就把 HEVC 误关。
 */
data class HevcDecoderDescriptor(
    val name: String,
    val isSoftware: Boolean,
    val supportsRequestedSize: Boolean = true,
)

/** 一次探测的全部 HEVC 解码器。 */
data class HevcDecoderProbe(
    val decoders: List<HevcDecoderDescriptor> = emptyList(),
) {
    /** 能解当前分辨率的解码器（去重、去空名）。 */
    val usable: List<HevcDecoderDescriptor>
        get() = decoders
            .filter { it.name.isNotBlank() && it.supportsRequestedSize }
            .distinctBy { it.name }

    val hardwareNames: List<String> get() = usable.filterNot { it.isSoftware }.map { it.name }
    val softwareNames: List<String> get() = usable.filter { it.isSoftware }.map { it.name }
    val hardwareAvailable: Boolean get() = hardwareNames.isNotEmpty()
    val softwareAvailable: Boolean get() = softwareNames.isNotEmpty()
    val anyAvailable: Boolean get() = usable.isNotEmpty()

    /**
     * 实际创建解码器时按此顺序逐个按名创建（探测什么用什么）。
     *
     * 不能退回 createDecoderByType 让系统自选：探测判定「硬解不支持当前尺寸、
     * 软解可用」时，系统仍可能选到那个不能解的硬解，宣告了 HEVC 却黑屏。
     * 默认硬解优先（保持探测列表的系统顺序），[preferSoftware] 时软解优先；
     * 另一类排在后面作按名创建失败时的后备，仍只含探测判定可用的解码器。
     */
    fun decoderNamesInCreationOrder(preferSoftware: Boolean = false): List<String> {
        val hardware = usable.filterNot { it.isSoftware }
        val software = usable.filter { it.isSoftware }
        val ordered = if (preferSoftware) software + hardware else hardware + software
        return ordered.map { it.name }
    }

    /** 探测选中的首选解码器名；无可用解码器返回 null。 */
    fun selectedDecoderName(preferSoftware: Boolean = false): String? =
        decoderNamesInCreationOrder(preferSoftware).firstOrNull()
}

enum class CarPlayHevcReason {
    /** 用户在设置里关掉了 CarPlay HEVC。 */
    USER_DISABLED,

    /** 有硬件 HEVC 解码器，正常宣告。 */
    HARDWARE,

    /** 只有软件 HEVC 解码器：仍宣告，但实时性没有保证，设置 UI 应提示。 */
    SOFTWARE_ONLY,

    /** 探测不到能用的 HEVC 解码器，自动关，退回 H.264。 */
    NO_DECODER,
}

data class CarPlayHevcDecision(
    /** 最终是否向 iPhone 宣告 HEVC（写入 AirPlayConfig.hevc）。 */
    val enabled: Boolean,
    val hardwareAvailable: Boolean,
    val softwareAvailable: Boolean,
    val reason: CarPlayHevcReason,
    /** 探测选中的解码器名，实际创建须按此名创建；未宣告时为 null。 */
    val selectedDecoderName: String? = null,
) {
    val softwareOnly: Boolean get() = reason == CarPlayHevcReason.SOFTWARE_ONLY
}

/**
 * CarPlay 是否宣告 HEVC 的决策（纯函数，可单测）。
 *
 * 用户开关默认开；探测不到任何能解当前分辨率的 HEVC 解码器时自动关，
 * 避免向 iPhone 宣告了却解不出画面（黑屏）。只有软解时仍宣告——
 * [AndroidMediaSink] 按 [CarPlayHevcDecision.selectedDecoderName] /
 * [HevcDecoderProbe.decoderNamesInCreationOrder] 按名创建那个软解，
 * 不让 createDecoderByType 选回不支持当前尺寸的硬解——
 * 但通过 [CarPlayHevcReason.SOFTWARE_ONLY] 把风险暴露给日志与设置 UI。
 */
object CarPlayHevcPolicy {
    /**
     * 主屏 + alt 副屏两路流的宣告决策：两路是两个独立解码器实例，
     * 可以用不同解码器，所以分别按各自尺寸探测、各自有可用解码器即可
     * 宣告，不要求同一台解码器同时支持主+alt 两尺寸（此前合并探测
     * 会把「主屏硬解、副屏软解」这类可用组合误判为无解码器）。
     * 任一路无可用解码器则整体不宣告 HEVC（两路一起退 H.264，
     * 不出现一路 HEVC 一路黑屏）；任一路只有软解记 SOFTWARE_ONLY。
     * [altProbe] 为 null 表示未宣告副屏，等同单路 [decide]。
     */
    fun decide(
        userEnabled: Boolean,
        mainProbe: HevcDecoderProbe,
        altProbe: HevcDecoderProbe?,
    ): CarPlayHevcDecision {
        if (altProbe == null) return decide(userEnabled, mainProbe)
        val hardware = mainProbe.hardwareAvailable && altProbe.hardwareAvailable
        val software = mainProbe.softwareAvailable || altProbe.softwareAvailable
        val bothUsable = mainProbe.anyAvailable && altProbe.anyAvailable
        return when {
            !userEnabled -> CarPlayHevcDecision(
                enabled = false,
                hardwareAvailable = hardware,
                softwareAvailable = software,
                reason = CarPlayHevcReason.USER_DISABLED,
            )
            hardware -> CarPlayHevcDecision(
                enabled = true,
                hardwareAvailable = true,
                softwareAvailable = software,
                reason = CarPlayHevcReason.HARDWARE,
                selectedDecoderName = mainProbe.selectedDecoderName(),
            )
            bothUsable -> CarPlayHevcDecision(
                enabled = true,
                hardwareAvailable = false,
                softwareAvailable = software,
                reason = CarPlayHevcReason.SOFTWARE_ONLY,
                selectedDecoderName = mainProbe.selectedDecoderName(),
            )
            else -> CarPlayHevcDecision(
                enabled = false,
                hardwareAvailable = false,
                softwareAvailable = false,
                reason = CarPlayHevcReason.NO_DECODER,
            )
        }
    }

    fun decide(userEnabled: Boolean, probe: HevcDecoderProbe): CarPlayHevcDecision {
        val hardware = probe.hardwareAvailable
        val software = probe.softwareAvailable
        return when {
            !userEnabled -> CarPlayHevcDecision(
                enabled = false,
                hardwareAvailable = hardware,
                softwareAvailable = software,
                reason = CarPlayHevcReason.USER_DISABLED,
            )
            hardware -> CarPlayHevcDecision(
                enabled = true,
                hardwareAvailable = true,
                softwareAvailable = software,
                reason = CarPlayHevcReason.HARDWARE,
                selectedDecoderName = probe.selectedDecoderName(),
            )
            software -> CarPlayHevcDecision(
                enabled = true,
                hardwareAvailable = false,
                softwareAvailable = true,
                reason = CarPlayHevcReason.SOFTWARE_ONLY,
                selectedDecoderName = probe.selectedDecoderName(),
            )
            else -> CarPlayHevcDecision(
                enabled = false,
                hardwareAvailable = false,
                softwareAvailable = false,
                reason = CarPlayHevcReason.NO_DECODER,
            )
        }
    }
}

/**
 * 本机 HEVC（video/hevc）解码器探测，区分硬解与软解。
 *
 * 与 [AudioCodecAvailability] 同一思路：向手机宣告能力前先探测，
 * 宣告了本机解不了的格式只会表现成黑屏，没有协议错误可查。
 * 软/硬区分复用 [VideoCodecNames]（API 29+ 用 isSoftwareOnly，
 * 以下靠命名约定），与 [AndroidMediaSink] 选解码器时同一套判断。
 *
 * 只扫 REGULAR_CODECS：那是 createDecoderByType 实际能选到的集合，
 * 扫 ALL_CODECS 可能把选不到的组件算进来、误宣告 HEVC。
 * API 21 以下没有 MediaCodecList 且系统无 HEVC 解码器，直接报无。
 */
object HevcDecoderAvailability {
    private const val TAG = "HevcDecoderAvailability"

    private data class CachedDecoder(
        val name: String,
        val isSoftware: Boolean,
        val videoCapabilities: MediaCodecInfo.VideoCapabilities?,
    )

    @Volatile
    private var cached: List<CachedDecoder>? = null

    /**
     * 探测能解 [widthPixels]x[heightPixels] 的 HEVC 解码器。
     * 宽高传非正数表示不做尺寸过滤。结果按进程缓存（硬件能力不变），
     * 尺寸过滤每次按传入分辨率现算。
     */
    fun probe(widthPixels: Int = 0, heightPixels: Int = 0): HevcDecoderProbe =
        probe(listOf(widthPixels to heightPixels))

    /**
     * 探测能同时解下全部 [sizes]（宽 to 高）的 HEVC 解码器。
     *
     * 主流与 alt 仪表流共用同一宣告与同一选中的解码器名，alt 尺寸必须一并
     * 纳入：只按主屏探测选中的解码器可能解不了 alt 尺寸，仪表副屏黑屏。
     * 任一尺寸非正数视为不限制该尺寸；空列表表示不做尺寸过滤。
     */
    fun probe(sizes: List<Pair<Int, Int>>): HevcDecoderProbe {
        val decoders = cached ?: scan().also { cached = it }
        return HevcDecoderProbe(
            decoders.map { decoder ->
                HevcDecoderDescriptor(
                    name = decoder.name,
                    isSoftware = decoder.isSoftware,
                    supportsRequestedSize = sizes.all { (width, height) ->
                        supportsSize(decoder, width, height)
                    },
                )
            },
        )
    }

    private fun supportsSize(decoder: CachedDecoder, widthPixels: Int, heightPixels: Int): Boolean {
        if (widthPixels <= 0 || heightPixels <= 0) return true
        val capabilities = decoder.videoCapabilities ?: return true
        return try {
            capabilities.isSizeSupported(widthPixels, heightPixels)
        } catch (error: Exception) {
            // 厂商能力上报异常时不误杀：解码器存在就先宣告，
            // 真解不了时 AndroidMediaSink 配置失败会走关键帧恢复并打日志。
            Log.w(TAG, "isSizeSupported failed for ${decoder.name}", error)
            true
        }
    }

    private fun scan(): List<CachedDecoder> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return emptyList()
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any {
                            it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                        }
                }
                .map { info ->
                    CachedDecoder(
                        name = info.name,
                        isSoftware = VideoCodecNames.isSoftware(info),
                        videoCapabilities = try {
                            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                                .videoCapabilities
                        } catch (error: Exception) {
                            Log.w(TAG, "capabilities query failed for ${info.name}", error)
                            null
                        },
                    )
                }
        } catch (error: Exception) {
            // 探测本身失败按「无 HEVC」处理：退回 H.264 至少有画面。
            Log.w(TAG, "HEVC decoder scan failed, treating as unavailable", error)
            emptyList()
        }
    }
}

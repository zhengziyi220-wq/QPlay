package com.andrerinas.openheadunit.cluster

/**
 * 仪表镜像「何时启动、采多大、采多快」的纯决策层（无 Android 类型，JVM 单测覆盖）。
 *
 * 背景（0.12.0 修复项 12）：镜像开关 `cluster-map-enabled`（Settings.clusterMapEnabled）
 * 以前只有设置页 `ClusterProjectionController.refresh()` 一个活入口，帧源入口
 * `onSessionStarted/onProjectionViewAvailable` 零调用方，CarLink/HiCar 开了开关也不出
 * 镜像。现在帧源由 [ClusterMirrorFrameSource] 监听投屏 Activity 生命周期喂进来，
 * 是否真正开镜像由本策略统一判定，控制器只执行。
 */
object ClusterMirrorPolicy {

    /** 副屏采样上限：H5 仪表虚拟面为 1920x720，采得比它大纯属浪费拷贝带宽。 */
    const val MAX_CAPTURE_WIDTH = 1920
    const val MAX_CAPTURE_HEIGHT = 720

    const val DEFAULT_FPS = 10
    const val MIN_FPS = 1
    const val MAX_FPS = 30

    /** PixelCopy 采样 Surface 的最低 API（Android 7.0）。 */
    const val MIN_API_PIXEL_COPY = 24

    /** 连续采样失败多少次后把状态如实报成「采样失败」（10fps 约 3 秒）。 */
    const val FAILURE_REPORT_THRESHOLD = 30

    /** 连续黑帧多少次后把状态如实报成「采样到黑屏」（10fps 约 3 秒）。 */
    const val BLACK_REPORT_THRESHOLD = 30

    /** 帧源来自哪条投屏链路；[UNKNOWN] 表示不是投屏页，镜像不理会。 */
    enum class SourceKind(val label: String) {
        CARLINK("CarLink"),
        HICAR("HiCar"),
        CARLIFE("CarLife"),
        CARPLAY("CarPlay"),
        UNKNOWN("unknown"),
    }

    /** CarPlay 原生 alt 流状态（与 CarPlayClusterNativeController.State 对应，纯层不引它）。 */
    enum class NativeAltState { OFF, DECLARED, ACTIVE, FALLBACK }

    enum class Decision {
        /** 开镜像：采样主画面送副屏。 */
        START,

        /** 开关没开。 */
        STOP_DISABLED,

        /** 还没有投屏画面可采（未进投屏页 / Surface 未就绪）。 */
        WAIT_NO_SOURCE,

        /**
         * 原生 alt 流已宣告/已出画面（或已在降级镜像中）：副屏已被原生窗口占住，
         * 通用镜像不抢，避免两个窗口在同一块副屏上打架。原生优先。
         */
        HOLD_NATIVE_ALT,

        /** 系统太旧，没有 PixelCopy，SurfaceView 采不出来。 */
        UNSUPPORTED_API,
    }

    data class Inputs(
        val mirrorEnabled: Boolean,
        val sourceKind: SourceKind,
        val sourcePresent: Boolean,
        val nativeAltState: NativeAltState,
        val apiLevel: Int,
    )

    /**
     * 判定顺序：原生优先 > 开关 > API > 帧源。
     * 原生排最前是因为副屏此刻归原生窗口，镜像开关开没开都不该去抢；
     * 降级镜像（FALLBACK）同理——那条镜像已经在跑，通用镜像再开一份是重复采样。
     */
    fun decide(inputs: Inputs): Decision = when {
        inputs.nativeAltState != NativeAltState.OFF -> Decision.HOLD_NATIVE_ALT
        !inputs.mirrorEnabled -> Decision.STOP_DISABLED
        inputs.apiLevel < MIN_API_PIXEL_COPY -> Decision.UNSUPPORTED_API
        inputs.sourceKind == SourceKind.UNKNOWN || !inputs.sourcePresent ->
            Decision.WAIT_NO_SOURCE
        else -> Decision.START
    }

    /** 投屏 Activity 类名 → 帧源种类。只认已知投屏页，别的页面一律 [SourceKind.UNKNOWN]。 */
    fun kindOfActivity(className: String): SourceKind = when (className) {
        "com.andrerinas.openheadunit.icoca.IcocaProjectionActivity" -> SourceKind.CARLINK
        "com.qplay.hicar.HiCarActivity" -> SourceKind.HICAR
        "com.andrerinas.openheadunit.carlife.CarLifeProjectionActivity" -> SourceKind.CARLIFE
        "com.andrerinas.openheadunit.carplay.CarPlayProjectionActivity" -> SourceKind.CARPLAY
        else -> SourceKind.UNKNOWN
    }

    /**
     * 采样尺寸：源画面等比缩进「视口与 1920x720 的交集」内，绝不放大。
     * 视口未知（0）时只受 1920x720 上限约束。宽高取偶数（合成器/编码器友好），
     * 源尺寸非法时返回 0x0，调用方据此放弃采样而不是造一张空图。
     */
    fun captureSize(
        sourceWidth: Int,
        sourceHeight: Int,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
    ): Pair<Int, Int> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return 0 to 0
        val maxWidth = if (viewportWidth > 0) {
            minOf(viewportWidth, MAX_CAPTURE_WIDTH)
        } else {
            MAX_CAPTURE_WIDTH
        }
        val maxHeight = if (viewportHeight > 0) {
            minOf(viewportHeight, MAX_CAPTURE_HEIGHT)
        } else {
            MAX_CAPTURE_HEIGHT
        }
        if (sourceWidth <= maxWidth && sourceHeight <= maxHeight) {
            return even(sourceWidth) to even(sourceHeight)
        }
        val scale = minOf(
            maxWidth.toDouble() / sourceWidth,
            maxHeight.toDouble() / sourceHeight,
        )
        val width = even((sourceWidth * scale).toInt())
        val height = even((sourceHeight * scale).toInt())
        return width.coerceAtLeast(2) to height.coerceAtLeast(2)
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value - 1

    /** 目标帧间隔；fps 夹到 1..30，非法值按默认 10 处理。 */
    fun intervalMs(fps: Int): Long {
        val effective = if (fps <= 0) DEFAULT_FPS else fps.coerceIn(MIN_FPS, MAX_FPS)
        return (1000L / effective).coerceAtLeast(1L)
    }

    /**
     * 一帧采样耗时 [elapsedMs] 后，下一帧还要等多久：把采样耗时算进节流，
     * 慢车机上不会因为「间隔+耗时」叠加而越采越慢，也不会零间隔连发把主线程打满。
     */
    fun nextDelayMs(fps: Int, elapsedMs: Long): Long =
        (intervalMs(fps) - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(MIN_DELAY_MS)

    private const val MIN_DELAY_MS = 16L

    /**
     * 采样像素是否近乎全黑。[pixels] 是抽样点的 ARGB；空抽样不算黑（没证据）。
     * 阈值取每通道 <= 8：投屏未出画面/受保护 Surface 采出来是纯黑，
     * 正常夜间地图也有亮线与文字，不会整屏压到这个亮度以下。
     */
    fun isBlackFrame(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return false
        return pixels.all { argb ->
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            r <= BLACK_CHANNEL_MAX && g <= BLACK_CHANNEL_MAX && b <= BLACK_CHANNEL_MAX
        }
    }

    private const val BLACK_CHANNEL_MAX = 8
}

package com.andrerinas.openheadunit.cluster

/**
 * CarPlay 原生仪表副屏（altScreen / stream type 111）的纯策略层。
 *
 * 与现有 [ClusterProjectionController] 镜像的区别：镜像是把主屏画面采样一份贴到副屏；
 * 原生副屏是向 iPhone 在 /info 里多宣告一块 display（`AirPlayConfig.cluster`），
 * iPhone 单独推一路仪表流（地图/导航卡），本机第二路解码器渲染到副屏 Presentation。
 *
 * 本文件只做可单测的判定：是否宣告、宣告多大/多少 fps、选哪块副屏、6 秒看门狗。
 * 真正的 Presentation / Surface 接线在 [CarPlayClusterNativeController]。
 *
 * 设置键（与 Settings 同一 "settings" prefs 文件，UI 由协调者接）：
 *  - [KEY_ENABLED] Boolean，默认 false。文案：「CarPlay 原生仪表副屏」/
 *    「向 iPhone 宣告仪表副屏并单独接收一路画面；需车机有副屏，失败自动降级为主屏镜像。重启 CarPlay 连接后生效」
 *  - [KEY_WIDTH] / [KEY_HEIGHT] Int，默认 0 = 按副屏实际分辨率宣告；文案「仪表副屏分辨率（宽/高，0=自动）」
 *  - [KEY_FPS] Int，默认 [DEFAULT_FPS]，钳制 1..60；文案「仪表副屏帧率」
 */
object CarPlayClusterPolicy {

    const val KEY_ENABLED = "carplay-cluster-native-enabled"
    const val KEY_WIDTH = "carplay-cluster-width"
    const val KEY_HEIGHT = "carplay-cluster-height"
    const val KEY_FPS = "carplay-cluster-fps"

    const val DEFAULT_FPS = 30
    const val MIN_FPS = 1
    const val MAX_FPS = 60

    /** 主流起来后，副屏 Surface + alt 流都必须就绪的窗口；超时判定失败并降级镜像。 */
    const val SURFACE_TIMEOUT_MS = 6_000L

    /** 宣告尺寸下限：太小的 display iPhone 可能直接忽略 altScreen。 */
    const val MIN_WIDTH = 320
    const val MIN_HEIGHT = 240
    const val MAX_WIDTH = 3840
    const val MAX_HEIGHT = 2160

    /** 一块候选副屏（纯数据，方便单测；控制器从 Display 映射过来）。 */
    data class Candidate(
        val displayId: Int,
        val name: String,
        val width: Int,
        val height: Int,
        val flags: Int = 0,
    )

    /** 决定宣告给 iPhone 的副屏参数。 */
    data class Declaration(val displayId: Int, val width: Int, val height: Int, val fps: Int)

    /**
     * 选副屏：与镜像投屏共用 [ClusterDisplaySelection] 策略
     * （H5 精确命名 > _0 投屏名 > VirtualSurface/PresentationScreen 1920x720 >
     * BYD 命名 > 任意 presentation > 横屏兜底，1920x720 同层加分）。
     * 没有候选返回 null —— 无副屏绝不宣告，避免 iPhone 推一路没地方显示的流。
     */
    fun selectCandidate(candidates: List<Candidate>): Candidate? {
        val selection = ClusterDisplaySelection.select(
            candidates.map {
                ClusterDisplaySelection.DisplayInfo(it.displayId, it.name, it.width, it.height, it.flags)
            }
        ) ?: return null
        return candidates.firstOrNull { it.displayId == selection.info.displayId }
    }

    /**
     * 是否宣告 + 宣告参数。默认关：[enabled] 为 false 或无副屏一律返回 null（不宣告）。
     * 宽高 pref 为 0（或非法）时用副屏实际尺寸；显式值钳制到合理区间。
     */
    fun declaration(
        enabled: Boolean,
        candidate: Candidate?,
        prefWidth: Int,
        prefHeight: Int,
        prefFps: Int,
    ): Declaration? {
        if (!enabled || candidate == null) return null
        val width = sanitizeDimension(prefWidth, candidate.width, MIN_WIDTH, MAX_WIDTH)
        val height = sanitizeDimension(prefHeight, candidate.height, MIN_HEIGHT, MAX_HEIGHT)
        return Declaration(candidate.displayId, width, height, sanitizeFps(prefFps))
    }

    fun sanitizeFps(value: Int): Int =
        if (value in MIN_FPS..MAX_FPS) value else DEFAULT_FPS

    private fun sanitizeDimension(pref: Int, actual: Int, min: Int, max: Int): Int {
        val chosen = if (pref > 0) pref else actual
        return chosen.coerceIn(min, max)
    }

    /**
     * 6 秒看门狗（纯状态判定，时钟由调用方注入）。
     *
     * 从主流（type 110）active 起算：[SURFACE_TIMEOUT_MS] 内副屏 Surface 已挂到第二路
     * 解码器且 alt 流（type 111）已 active，才算成功；任一缺失到点即失败降级镜像。
     * 只看 Surface 不够：Presentation 的 Surface 我们自己建，几乎必成；iPhone 若忽略
     * altScreen 宣告，副屏会一直黑着，必须靠 alt 流 active 这一条兜底。
     */
    class Watchdog(private val timeoutMs: Long = SURFACE_TIMEOUT_MS) {
        enum class Verdict { WAITING, OK, FAILED }

        private var startedAtMs: Long? = null
        private var surfaceReady = false
        private var altStreamActive = false
        private var settled: Verdict? = null

        /** 主流 active 时调用；重复调用不重置计时（重连走新一轮 prepare）。 */
        fun onMainStreamActive(nowMs: Long) {
            if (startedAtMs == null && settled == null) startedAtMs = nowMs
        }

        fun onSurfaceReady() {
            surfaceReady = true
        }

        fun onAltStreamActive() {
            altStreamActive = true
        }

        fun evaluate(nowMs: Long): Verdict {
            settled?.let { return it }
            if (surfaceReady && altStreamActive) {
                settled = Verdict.OK
                return Verdict.OK
            }
            val started = startedAtMs ?: return Verdict.WAITING
            if (nowMs - started >= timeoutMs) {
                settled = Verdict.FAILED
                return Verdict.FAILED
            }
            return Verdict.WAITING
        }

        /** 失败原因文案，给日志/诊断用。 */
        fun failureReason(): String = when {
            !surfaceReady && !altStreamActive -> "副屏 Surface 与仪表流均未就绪"
            !surfaceReady -> "副屏 Surface 未就绪"
            else -> "iPhone 未推仪表流（altScreen 被忽略或导航未开启）"
        }
    }
}

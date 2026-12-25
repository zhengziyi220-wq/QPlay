package com.andrerinas.openheadunit.cluster

/**
 * 仪表副屏选屏策略（纯函数，无 Android 类型，可 JVM 单测）。
 *
 * 原生仪表流（[CarPlayClusterNativeController.prepare]）与镜像投屏
 * （[ClusterProjectionController]）共用这一份策略，输入是全部 display 的快照
 * （name / 宽高 / flags），输出选中屏 + 命中的层级 + 理由（真机日志排查用）。
 *
 * 优先级（高 → 低），合并红旗 H5 包的选屏顺序与既有 BYD 命名顺序：
 *  1. [Tier.PINNED] 用户钉住的 displayId / 精确名称（设置逃生口，最高）；
 *  2. [Tier.H5_EXACT] `fission_bg_XDJAScreenProjection` 精确命名（H5 第一优先）；
 *  3. [Tier.H5_SUFFIX_0] 以 `_0` 结尾的投屏名（如 `shared_fission_bg_XDJAScreenProjection_0`）；
 *  4. [Tier.H5_VIRTUAL_SURFACE_1920] `fission_bg_xdjaVirtualSurface` 且 1920x720；
 *  5. [Tier.H5_PRESENTATION_SCREEN_1920] `PresentationScreen` 且 1920x720；
 *  6. [Tier.BYD_NAME] 既有 BYD 命名（[ClusterDisplayPolicy.isClusterDisplayName]，
 *     内部再按 [ClusterDisplayPolicy.rank] 分先后；非 1920x720 的
 *     `fission_bg_xdjaVirtualSurface` 也落到这一层）；
 *  7. [Tier.PRESENTATION] 任意 presentation 屏（flags 含 [FLAG_PRESENTATION]）；
 *  8. [Tier.LANDSCAPE_FALLBACK] 横屏兜底（宽 > 高）。
 *
 * 1920x720 是加分项：同一层级（且 BYD 层内同一 rank）内，1920x720 的屏优先；
 * 它不跨层级翻盘——命名对了但尺寸不对的屏仍胜过命名不对但尺寸对的屏。
 *
 * 不可选：主屏（displayId == 0）、宽高非正、以及竖屏且不命中以上任何命名的屏。
 * 没有可选屏返回 null，调用方按「功能不可用」处理，不要宣告/不要开窗。
 */
object ClusterDisplaySelection {

    /** `android.view.Display.FLAG_PRESENTATION` 的值，纯层不引 Android 类型故在此镜像。 */
    const val FLAG_PRESENTATION = 0x00000008

    /** `android.view.Display.FLAG_PRIVATE` 的值，仅用于日志描述，不参与选屏。 */
    const val FLAG_PRIVATE = 0x00000004

    /** H5 仪表虚拟面命名（1920x720 时命中 [Tier.H5_VIRTUAL_SURFACE_1920]）。 */
    const val VIRTUAL_SURFACE = "fission_bg_xdjaVirtualSurface"

    /** H5 呈现屏命名（1920x720 时命中 [Tier.H5_PRESENTATION_SCREEN_1920]）。 */
    const val PRESENTATION_SCREEN = "PresentationScreen"

    /** 一块 display 的纯快照；Android 侧由 [ClusterDisplayLocator] 从 `Display` 映射。 */
    data class DisplayInfo(
        val displayId: Int,
        val name: String,
        val width: Int,
        val height: Int,
        val flags: Int,
    ) {
        val isPresentation: Boolean get() = flags and FLAG_PRESENTATION != 0
        val isKnownClusterSize: Boolean
            get() = width == ClusterDisplayPolicy.KNOWN_WIDTH &&
                height == ClusterDisplayPolicy.KNOWN_HEIGHT
        val isLandscape: Boolean get() = width > height
    }

    /** 命中的优先级层级，声明顺序即优先级（ordinal 越小越优先）。 */
    enum class Tier {
        PINNED,
        H5_EXACT,
        H5_SUFFIX_0,
        H5_VIRTUAL_SURFACE_1920,
        H5_PRESENTATION_SCREEN_1920,
        BYD_NAME,
        PRESENTATION,
        LANDSCAPE_FALLBACK,
    }

    /** 选屏结果：选中屏、命中层级、给日志看的理由。 */
    data class Selection(val info: DisplayInfo, val tier: Tier, val reason: String)

    /**
     * 从 [displays] 里选仪表副屏。
     *
     * @param preferredName 用户钉住的精确名称，空/null 表示不钉；钉住的屏不在列表里则忽略。
     * @param explicitDisplayId 用户钉住的 displayId，-1 表示不钉；同上。
     *   两者都给时 displayId 先于名称（与既有镜像行为一致）。
     */
    fun select(
        displays: List<DisplayInfo>,
        preferredName: String? = null,
        explicitDisplayId: Int = -1,
    ): Selection? {
        val eligible = displays.filter { it.displayId != 0 && it.width > 0 && it.height > 0 }
        if (eligible.isEmpty()) return null

        if (explicitDisplayId >= 0) {
            eligible.firstOrNull { it.displayId == explicitDisplayId }?.let {
                return Selection(it, Tier.PINNED, "用户钉住 displayId=$explicitDisplayId")
            }
        }
        if (!preferredName.isNullOrEmpty()) {
            eligible.firstOrNull { it.name == preferredName }?.let {
                return Selection(it, Tier.PINNED, "用户钉住名称 $preferredName")
            }
        }

        return eligible.withIndex()
            .mapNotNull { (index, info) -> tierOf(info)?.let { tier -> Triple(index, info, tier) } }
            .minWithOrNull(
                compareBy<Triple<Int, DisplayInfo, Tier>> { it.third.ordinal }
                    .thenBy { subRank(it.second, it.third) }
                    // 1920x720 加分：只在同层级、同 subRank 内生效。
                    .thenBy { if (it.second.isKnownClusterSize) 0 else 1 }
                    .thenBy { it.first }
            )
            ?.let { (_, info, tier) -> Selection(info, tier, reasonOf(info, tier)) }
    }

    /** [info] 命中的层级；null 表示这块屏不可选（主屏/尺寸非法/竖屏无命名命中）。 */
    fun tierOf(info: DisplayInfo): Tier? {
        if (info.displayId == 0 || info.width <= 0 || info.height <= 0) return null
        return when {
            info.name == ClusterDisplayPolicy.BASE -> Tier.H5_EXACT
            isSuffix0ProjectionName(info.name) -> Tier.H5_SUFFIX_0
            info.name == VIRTUAL_SURFACE && info.isKnownClusterSize ->
                Tier.H5_VIRTUAL_SURFACE_1920
            info.name == PRESENTATION_SCREEN && info.isKnownClusterSize ->
                Tier.H5_PRESENTATION_SCREEN_1920
            ClusterDisplayPolicy.isClusterDisplayName(info.name) -> Tier.BYD_NAME
            info.isPresentation -> Tier.PRESENTATION
            info.isLandscape -> Tier.LANDSCAPE_FALLBACK
            else -> null
        }
    }

    /**
     * `_0` 结尾的投屏名：必须同时像投屏层命名，避免把任意 `foo_0` 虚拟屏抬到第二优先。
     * 覆盖 `shared_fission_bg_XDJAScreenProjection_0` 与 `fission_..._0` 一类。
     */
    fun isSuffix0ProjectionName(name: String): Boolean =
        name.endsWith("_0") &&
            (name.contains("ScreenProjection") ||
                name.startsWith("fission_") ||
                name.startsWith("shared_fission_"))

    /** BYD 层内部的既有 rank；其它层级无内部顺序。 */
    private fun subRank(info: DisplayInfo, tier: Tier): Int =
        if (tier == Tier.BYD_NAME) ClusterDisplayPolicy.rank(info.name) else 0

    private fun reasonOf(info: DisplayInfo, tier: Tier): String {
        val base = when (tier) {
            Tier.PINNED -> "用户钉住"
            Tier.H5_EXACT -> "H5 精确命名 ${ClusterDisplayPolicy.BASE}"
            Tier.H5_SUFFIX_0 -> "_0 结尾投屏名 ${info.name}"
            Tier.H5_VIRTUAL_SURFACE_1920 -> "$VIRTUAL_SURFACE 且 1920x720"
            Tier.H5_PRESENTATION_SCREEN_1920 -> "$PRESENTATION_SCREEN 且 1920x720"
            Tier.BYD_NAME -> "BYD 仪表命名 ${info.name} (rank=${ClusterDisplayPolicy.rank(info.name)})"
            Tier.PRESENTATION -> "任意 presentation 屏 ${info.name}"
            Tier.LANDSCAPE_FALLBACK -> "横屏兜底 ${info.name}"
        }
        val sizeBonus = info.isKnownClusterSize &&
            tier != Tier.H5_VIRTUAL_SURFACE_1920 && tier != Tier.H5_PRESENTATION_SCREEN_1920
        return if (sizeBonus) "$base +1920x720加分" else base
    }

    /**
     * 候选屏列表的一行描述（真机日志）：`id:name WxH flags=0x.. tier=..`，
     * 不可选的屏 tier 记为 `-`，方便对照为什么没选它。
     */
    fun describe(displays: List<DisplayInfo>): String {
        if (displays.isEmpty()) return "none"
        return displays.joinToString(",") { info ->
            val tier = tierOf(info)?.name ?: "-"
            "${info.displayId}:${info.name} ${info.width}x${info.height} " +
                "flags=0x${info.flags.toString(16)} tier=$tier"
        }
    }
}

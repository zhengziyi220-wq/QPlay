package com.shilapi.xcertplay.airplay

import android.content.Context
import androidx.core.content.edit

/**
 * CarPlay 显示相关设置（HEVC 开关 + 安全区），独立 SharedPreferences 封装，
 * 供设置 UI 与 CarPlayRuntime 共用。改动下一次连接（重新进入投屏）生效，
 * 不热更新已建立的会话——/info 只在握手时读一次。
 *
 * 键名（文件 [PREFS_FILE]）：
 * - [KEY_HEVC_ENABLED]：Boolean，默认 [DEFAULT_HEVC_ENABLED]（开）。
 *   注意与 CarLink 投屏的 `cast_hevc`（mi_auto_lowend 文件）是两个独立开关，
 *   互不影响。运行时还会叠加解码器探测：探测不到 HEVC 解码器自动关，
 *   见 com.shilapi.xcertplay.media.CarPlayHevcPolicy。
 * - `carplay_safe_area_<宽>x<高>`：String "left,top,right,bottom"，
 *   该分辨率下的安全区矩形（显示像素坐标）；无此键 = 全屏（默认）。
 * - `carplay_safe_area_draw_outside_<宽>x<高>`：Boolean，
 *   默认 [DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA]（开，与协议层缺省一致），
 *   对应 /info 的 drawUIOutsideSafeArea。
 * - [KEY_PHYSICAL_WIDTH_MM]：Int，主屏物理宽 mm，默认
 *   [DEFAULT_PHYSICAL_WIDTH_MM]（200），范围 50–400（H5 对齐），
 *   对应 /info 的 widthPhysical（物理高按宽高比推导）。
 * - [KEY_SCALE]：Float，主屏缩放倍率，默认 [DEFAULT_SCALE]（1.0），
 *   范围 0.3–2.0（H5 对齐）。缩放折算进宣告像素（见
 *   [applyMainDisplayParams]），不是 /info 的独立字段。
 * - [KEY_FPS]：Int，主屏帧率，默认 [DEFAULT_FPS]（60），范围 30–60，
 *   对应 /info 的 maxFPS。
 *
 * 安全区按分辨率存，口径统一到运行时：宽高是运行时实际宣告给 iPhone 的
 * 显示尺寸，即 Surface 尺寸经 [displayWidth]/[displayHeight] 下限夹取后的值。
 * 运行时每次启动把该尺寸记进 [KEY_RUNTIME_WIDTH]/[KEY_RUNTIME_HEIGHT]，
 * 设置页用 [settingsDisplaySize] 按同一尺寸读写。此前设置页用屏幕尺寸、
 * 运行时用 Surface 尺寸，设置页竖屏/投屏横屏时键名对不上，设了等于没设；
 * 旧口径存下的键（转置尺寸或屏幕估算尺寸）在读取时等比缩放迁移到运行时键。
 */
class CarPlayDisplayPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs =
        appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    /** 用户是否允许 CarPlay 宣告 HEVC。默认开；探测不到解码器时运行时自动关。 */
    var hevcEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEVC_ENABLED, DEFAULT_HEVC_ENABLED)
        set(value) = prefs.edit { putBoolean(KEY_HEVC_ENABLED, value) }

    /** 主屏物理宽（mm）。读时钳制，存量脏值也不会宣告出界。 */
    var physicalWidthMm: Int
        get() = clampPhysicalWidthMm(prefs.getInt(KEY_PHYSICAL_WIDTH_MM, DEFAULT_PHYSICAL_WIDTH_MM))
        set(value) = prefs.edit { putInt(KEY_PHYSICAL_WIDTH_MM, clampPhysicalWidthMm(value)) }

    /** 主屏缩放倍率。读时钳制；NaN/无穷按默认值处理。 */
    var scale: Float
        get() = clampScale(prefs.getFloat(KEY_SCALE, DEFAULT_SCALE))
        set(value) = prefs.edit { putFloat(KEY_SCALE, clampScale(value)) }

    /** 主屏帧率（/info maxFPS）。读时钳制。 */
    var fps: Int
        get() = clampFps(prefs.getInt(KEY_FPS, DEFAULT_FPS))
        set(value) = prefs.edit { putInt(KEY_FPS, clampFps(value)) }

    /** 一次读齐主屏三参数（已钳制）。 */
    fun mainDisplayParams(): MainDisplayParams =
        MainDisplayParams(physicalWidthMm = physicalWidthMm, scale = scale, fps = fps)

    /**
     * 把当前主屏参数套到 [display] 上：物理宽/fps 写入对应字段，缩放折算进
     * 像素与 view/safe insets（偶数尺寸），[AirPlayDisplayConfig.scale] 记录倍率。
     * 运行时应在构造 AirPlayConfig 前对主屏调用一次；解码 Surface 尺寸与
     * 安全区键名仍以缩放前的基准尺寸为准，宣告/触摸尺寸以返回值准。
     */
    fun applyMainDisplayParams(display: AirPlayDisplayConfig): AirPlayDisplayConfig =
        applyMainDisplayParams(display, mainDisplayParams())

    /** 运行时上次启动记录的 Surface 基准尺寸；从未连接过返回 null。 */
    fun runtimeDisplaySize(): Pair<Int, Int>? {
        val w = prefs.getInt(KEY_RUNTIME_WIDTH, 0)
        val h = prefs.getInt(KEY_RUNTIME_HEIGHT, 0)
        return if (w > 0 && h > 0) w to h else null
    }

    /** 运行时启动时记录本轮 Surface 基准尺寸，设置页据此同口径读写安全区。 */
    fun recordRuntimeDisplaySize(widthPixels: Int, heightPixels: Int) {
        if (widthPixels <= 0 || heightPixels <= 0) return
        if (runtimeDisplaySize() == widthPixels to heightPixels) return
        prefs.edit {
            putInt(KEY_RUNTIME_WIDTH, widthPixels)
            putInt(KEY_RUNTIME_HEIGHT, heightPixels)
        }
    }

    /**
     * 设置页读写安全区应使用的尺寸：优先运行时记录的真实 Surface 尺寸；
     * 从未连接过时按横屏估算屏幕尺寸（投屏默认横屏），首次连接后运行时
     * 读取时会把估算键迁移到真实键。返回 Pair(宽, 高)。
     */
    fun settingsDisplaySize(screenWidthPixels: Int, screenHeightPixels: Int): Pair<Int, Int> =
        settingsDisplaySize(screenWidthPixels, screenHeightPixels, runtimeDisplaySize())

    /**
     * 旧口径候选尺寸（见 companion 纯函数版）：转置、屏幕估算、原始屏幕
     * 尺寸及其转置/下限夹取变体、上次运行时尺寸。读取时命中即迁移。
     */
    private fun legacyCandidateSizes(
        widthPixels: Int,
        heightPixels: Int,
    ): List<Pair<Int, Int>> {
        val metrics = appContext.resources.displayMetrics
        return legacyCandidateSizes(
            widthPixels, heightPixels,
            metrics.widthPixels, metrics.heightPixels,
            runtimeDisplaySize(),
        )
    }

    /**
     * [widthPixels]x[heightPixels] 下保存的安全区矩形；
     * 未设置或存的值无效时返回 null（= 全屏）。
     * 精确键没有时兼容读旧口径键（见 [legacyCandidateSizes]），命中后
     * 等比缩放写入精确键。**不删旧键**：候选尺寸可能同时是另一块屏/
     * 另一分辨率的真实设置，读迁移删键是副作用丢数据；防复活靠
     * [SAFE_AREA_CLEARED] 墓碑（见 [setSafeArea]），不靠删键。
     */
    fun safeArea(widthPixels: Int, heightPixels: Int): SafeAreaRect? {
        val exact = prefs.getString(safeAreaKey(widthPixels, heightPixels), null)
        if (exact == SAFE_AREA_CLEARED) return null
        SafeAreaPolicy.decode(exact, widthPixels, heightPixels)?.let { return it }
        val candidates = legacyCandidateSizes(widthPixels, heightPixels)
        // 任一候选口径下用户明确清过（墓碑）就不迁移：候选被定义为同一块屏
        // 的旧口径，清除意图应跨口径生效，否则换个尺寸读就把旧值迁回来复活。
        if (candidates.any { (w, h) ->
                prefs.getString(safeAreaKey(w, h), null) == SAFE_AREA_CLEARED
            }
        ) {
            return null
        }
        for ((legacyW, legacyH) in candidates) {
            val legacyRect = SafeAreaPolicy.decode(
                prefs.getString(safeAreaKey(legacyW, legacyH), null), legacyW, legacyH,
            ) ?: continue
            val scaled = SafeAreaPolicy.scaleRect(
                legacyRect, legacyW, legacyH, widthPixels, heightPixels,
            ) ?: continue
            prefs.edit {
                putString(
                    safeAreaKey(widthPixels, heightPixels),
                    SafeAreaPolicy.encode(scaled, widthPixels, heightPixels),
                )
            }
            return scaled
        }
        return null
    }

    /**
     * 保存安全区矩形（会先夹到该分辨率内并校验最小尺寸）。
     * 传 null 清除（恢复全屏）：写 [SAFE_AREA_CLEARED] 墓碑而不是删键，
     * 这样兼容读不会把旧口径值迁回来复活，也不用连带删候选键
     * （那可能是别的分辨率的真实设置）。矩形无效时不写、返回 false。
     */
    fun setSafeArea(widthPixels: Int, heightPixels: Int, rect: SafeAreaRect?): Boolean {
        if (rect == null) {
            prefs.edit { putString(safeAreaKey(widthPixels, heightPixels), SAFE_AREA_CLEARED) }
            return true
        }
        val encoded = SafeAreaPolicy.encode(rect, widthPixels, heightPixels) ?: return false
        prefs.edit { putString(safeAreaKey(widthPixels, heightPixels), encoded) }
        return true
    }

    /** 该分辨率下是否允许 iPhone 在安全区外绘制 UI。默认开。旧口径键兼容迁移同 [safeArea]（不删旧键）。 */
    fun drawUiOutsideSafeArea(widthPixels: Int, heightPixels: Int): Boolean {
        val key = drawUiOutsideSafeAreaKey(widthPixels, heightPixels)
        if (prefs.contains(key)) {
            return prefs.getBoolean(key, DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA)
        }
        for ((legacyW, legacyH) in legacyCandidateSizes(widthPixels, heightPixels)) {
            val legacyKey = drawUiOutsideSafeAreaKey(legacyW, legacyH)
            if (!prefs.contains(legacyKey)) continue
            val value = prefs.getBoolean(legacyKey, DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA)
            prefs.edit { putBoolean(key, value) }
            return value
        }
        return DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA
    }

    fun setDrawUiOutsideSafeArea(widthPixels: Int, heightPixels: Int, value: Boolean) {
        // 只写精确键，不删候选键：精确键存在即阻断兼容迁移，无复活问题。
        prefs.edit { putBoolean(drawUiOutsideSafeAreaKey(widthPixels, heightPixels), value) }
    }

    /**
     * 清除该分辨率的安全区矩形与 drawUIOutsideSafeArea，恢复默认
     * （全屏 + 允许区外绘制）。写墓碑/默认值阻断迁移，不删候选键。
     */
    fun clearSafeAreaSettings(widthPixels: Int, heightPixels: Int) {
        prefs.edit {
            putString(safeAreaKey(widthPixels, heightPixels), SAFE_AREA_CLEARED)
            putBoolean(
                drawUiOutsideSafeAreaKey(widthPixels, heightPixels),
                DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA,
            )
        }
    }

    companion object {
        const val PREFS_FILE = "carplay_display"
        const val KEY_RUNTIME_WIDTH = "carplay_runtime_display_width"
        const val KEY_RUNTIME_HEIGHT = "carplay_runtime_display_height"
        const val KEY_HEVC_ENABLED = "carplay_hevc_enabled"
        const val DEFAULT_HEVC_ENABLED = true
        const val DEFAULT_DRAW_UI_OUTSIDE_SAFE_AREA = true

        /**
         * 安全区「用户明确清除」墓碑值。无键 = 从未设置（可兼容迁移旧口径），
         * 墓碑 = 明确恢复全屏（禁止迁移复活）。旧版本读到墓碑 decode 为
         * null 同样是全屏，向下兼容。
         */
        const val SAFE_AREA_CLEARED = "cleared"

        const val KEY_PHYSICAL_WIDTH_MM = "carplay_physical_width_mm"
        const val DEFAULT_PHYSICAL_WIDTH_MM = 200
        const val MIN_PHYSICAL_WIDTH_MM = 50
        const val MAX_PHYSICAL_WIDTH_MM = 400

        const val KEY_SCALE = "carplay_display_scale"
        const val DEFAULT_SCALE = 1.0f
        const val MIN_SCALE = 0.3f
        const val MAX_SCALE = 2.0f

        const val KEY_FPS = "carplay_display_fps"
        const val DEFAULT_FPS = 60
        const val MIN_FPS = 30
        const val MAX_FPS = 60

        fun clampPhysicalWidthMm(value: Int): Int =
            value.coerceIn(MIN_PHYSICAL_WIDTH_MM, MAX_PHYSICAL_WIDTH_MM)

        fun clampScale(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) DEFAULT_SCALE
            else value.coerceIn(MIN_SCALE, MAX_SCALE)

        fun clampFps(value: Int): Int = value.coerceIn(MIN_FPS, MAX_FPS)

        /** 纯函数版 [CarPlayDisplayPreferences.applyMainDisplayParams]，便于单测。 */
        fun applyMainDisplayParams(
            display: AirPlayDisplayConfig,
            params: MainDisplayParams,
        ): AirPlayDisplayConfig {
            val scale = clampScale(params.scale)
            fun pixels(value: Int): Int {
                val scaled = Math.round(value * scale).coerceAtLeast(2)
                return if (scaled % 2 == 0) scaled else scaled + 1
            }
            fun insets(value: AirPlayInsets?): AirPlayInsets? = value?.let {
                it.copy(
                    top = Math.round(it.top * scale),
                    bottom = Math.round(it.bottom * scale),
                    left = Math.round(it.left * scale),
                    right = Math.round(it.right * scale),
                )
            }
            return display.copy(
                widthPixels = pixels(display.widthPixels),
                heightPixels = pixels(display.heightPixels),
                widthPhysicalMm = clampPhysicalWidthMm(params.physicalWidthMm),
                // 物理高由 /info 按缩放后宽高比推导，避免旧高度与新物理宽矛盾。
                heightPhysicalMm = null,
                fps = clampFps(params.fps),
                scale = scale,
                viewArea = insets(display.viewArea),
                safeArea = insets(display.safeArea),
            )
        }

        /** 运行时宣告给 iPhone 的显示尺寸下限，设置 UI 读写安全区前用同一夹取。 */
        const val MIN_DISPLAY_WIDTH_PIXELS = 640
        const val MIN_DISPLAY_HEIGHT_PIXELS = 480

        fun displayWidth(widthPixels: Int): Int =
            widthPixels.coerceAtLeast(MIN_DISPLAY_WIDTH_PIXELS)

        fun displayHeight(heightPixels: Int): Int =
            heightPixels.coerceAtLeast(MIN_DISPLAY_HEIGHT_PIXELS)

        /**
         * 纯函数版 [CarPlayDisplayPreferences.settingsDisplaySize]：
         * 有运行时记录尺寸就用它（与运行时读键完全同口径）；没有则把屏幕
         * 尺寸按横屏归一化估算（宽取大边、高取小边，再过下限夹取）。
         */
        fun settingsDisplaySize(
            screenWidthPixels: Int,
            screenHeightPixels: Int,
            runtimeSize: Pair<Int, Int>?,
        ): Pair<Int, Int> {
            if (runtimeSize != null && runtimeSize.first > 0 && runtimeSize.second > 0) {
                return runtimeSize
            }
            return displayWidth(maxOf(screenWidthPixels, screenHeightPixels)) to
                displayHeight(minOf(screenWidthPixels, screenHeightPixels))
        }

        /**
         * 纯函数版旧口径候选尺寸，按可信顺序放宽（此前只有转置+估算两项，
         * 旧设置若存于原始屏幕尺寸/未夹下限的估算/上次运行时尺寸下就迁不回来）：
         * 转置 → 横屏估算（下限夹取）→ 原始屏幕尺寸及其转置 → 未夹下限的
         * 横屏估算 → 原始尺寸下限夹取及其转置 → 上次运行时尺寸及其转置。
         * 排除精确尺寸与非正尺寸，去重保序。候选只用于读迁移复制，
         * 永不作为删键清单（见 [CarPlayDisplayPreferences.safeArea]）。
         */
        fun legacyCandidateSizes(
            widthPixels: Int,
            heightPixels: Int,
            screenWidthPixels: Int,
            screenHeightPixels: Int,
            runtimeSize: Pair<Int, Int>?,
        ): List<Pair<Int, Int>> {
            val estimate = settingsDisplaySize(screenWidthPixels, screenHeightPixels, null)
            val rawLandscape = maxOf(screenWidthPixels, screenHeightPixels) to
                minOf(screenWidthPixels, screenHeightPixels)
            val candidates = mutableListOf(
                heightPixels to widthPixels,
                estimate,
                screenWidthPixels to screenHeightPixels,
                screenHeightPixels to screenWidthPixels,
                rawLandscape,
                displayWidth(screenWidthPixels) to displayHeight(screenHeightPixels),
                displayWidth(screenHeightPixels) to displayHeight(screenWidthPixels),
            )
            if (runtimeSize != null) {
                candidates += runtimeSize
                candidates += runtimeSize.second to runtimeSize.first
            }
            return candidates
                .filter { it.first > 0 && it.second > 0 }
                .filter { it != widthPixels to heightPixels }
                .distinct()
        }

        fun safeAreaKey(widthPixels: Int, heightPixels: Int): String {
            require(widthPixels > 0 && heightPixels > 0) { "Display size must be positive" }
            return "carplay_safe_area_${widthPixels}x$heightPixels"
        }

        fun drawUiOutsideSafeAreaKey(widthPixels: Int, heightPixels: Int): String {
            require(widthPixels > 0 && heightPixels > 0) { "Display size must be positive" }
            return "carplay_safe_area_draw_outside_${widthPixels}x$heightPixels"
        }
    }
}

/** 主屏显示参数快照（物理宽/缩放/fps），值域见 [CarPlayDisplayPreferences] 钳制函数。 */
data class MainDisplayParams(
    val physicalWidthMm: Int = CarPlayDisplayPreferences.DEFAULT_PHYSICAL_WIDTH_MM,
    val scale: Float = CarPlayDisplayPreferences.DEFAULT_SCALE,
    val fps: Int = CarPlayDisplayPreferences.DEFAULT_FPS,
)

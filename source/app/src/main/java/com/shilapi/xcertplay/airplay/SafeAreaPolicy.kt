package com.shilapi.xcertplay.airplay

/**
 * CarPlay 安全区（safeArea）的校验 / 序列化 / 转换（纯函数，可单测）。
 *
 * 安全区矩形以「当前 CarPlay 显示分辨率的像素坐标」存储
 * （left, top, right, bottom，right/bottom 为开区间，与 [SafeAreaRect] 一致），
 * 按分辨率分别持久化，见 [CarPlayDisplayPreferences]。运行时把矩形换算成
 * [AirPlayInsets] 传给 AirPlayDisplayConfig.safeArea，/info 里再展开成
 * safeArea 字典（含 drawUIOutsideSafeArea）。
 *
 * 未设置 / 存的值损坏 / 矩形退化时一律返回 null，运行时传 null 即全屏安全区，
 * 与改动前的行为一致，不会因为一条坏数据让 CarPlay 起不来。
 */
object SafeAreaPolicy {
    /** 安全区最小宽/高（像素）。比这还小 iPhone 侧 UI 无法排布，按无效处理。 */
    const val MIN_WIDTH_PIXELS = 64
    const val MIN_HEIGHT_PIXELS = 64

    /**
     * 把 [rect] 夹到 [widthPixels]x[heightPixels] 内并校验最小尺寸；
     * 分辨率本身不合法或夹完退化时返回 null。
     */
    fun validate(rect: SafeAreaRect, widthPixels: Int, heightPixels: Int): SafeAreaRect? {
        if (widthPixels < MIN_WIDTH_PIXELS || heightPixels < MIN_HEIGHT_PIXELS) return null
        val clamped = rect.clampTo(widthPixels, heightPixels)
        if (clamped.width < MIN_WIDTH_PIXELS || clamped.height < MIN_HEIGHT_PIXELS) return null
        return clamped
    }

    /** 序列化为 "left,top,right,bottom"（复用 [SafeAreaCodec] 的稳定格式）；无效矩形返回 null。 */
    fun encode(rect: SafeAreaRect, widthPixels: Int, heightPixels: Int): String? =
        validate(rect, widthPixels, heightPixels)?.let { SafeAreaCodec.encode(it) }

    /**
     * 解析存储字符串并按当前分辨率校验。容忍空白；格式不对、非数字、
     * 坐标退化或超出最小尺寸都返回 null（等同未设置）。
     */
    fun decode(value: String?, widthPixels: Int, heightPixels: Int): SafeAreaRect? {
        val parts = value?.split(',') ?: return null
        if (parts.size != 4) return null
        // 用 Long 解析再钳制：存量被写成超 Int 的大数（如 99999999999）时
        // toIntOrNull 直接判无效整条丢弃；这里把坐标钳到屏幕范围，
        // right/bottom 超界与 9999 的旧行为一致（夹到屏边），left/top
        // 超界钳完退化由 validate 返回 null。负数仍判无效，不钳成 0 冒充全屏。
        // 超 Long 的串 toLongOrNull 为 null，同样判无效，绝不抛异常。
        val numbers = parts.map { it.trim().toLongOrNull() ?: return null }
        if (numbers.any { it < 0 }) return null
        val rect = try {
            SafeAreaRect(
                numbers[0].coerceAtMost(widthPixels.toLong()).toInt(),
                numbers[1].coerceAtMost(heightPixels.toLong()).toInt(),
                numbers[2].coerceAtMost(widthPixels.toLong()).toInt(),
                numbers[3].coerceAtMost(heightPixels.toLong()).toInt(),
            )
        } catch (_: IllegalArgumentException) {
            return null
        }
        return validate(rect, widthPixels, heightPixels)
    }

    /**
     * 矩形 → AirPlayDisplayConfig.safeArea 的 insets。
     * 复用 [AirPlaySafeArea.toInsets] 做偶数尺寸对齐（与缩放路径同一套规则）；
     * 矩形无效返回 null（全屏）。
     */
    fun toInsets(rect: SafeAreaRect, widthPixels: Int, heightPixels: Int): AirPlayInsets? {
        val valid = validate(rect, widthPixels, heightPixels) ?: return null
        return AirPlaySafeArea.toInsets(
            valid, widthPixels, heightPixels, widthPixels, heightPixels,
        )
    }

    /** 设置页「左,上,右,下 留白」输入的解析结果。 */
    sealed interface InsetsInput {
        /** 留空 = 明确恢复全屏（只有留空才清除已有安全区）。 */
        data object Clear : InsetsInput

        /** 合法留白，已换算成安全区矩形。 */
        data class Valid(val rect: SafeAreaRect) : InsetsInput

        /** 非法输入：[reason] 给用户看，调用方保留旧值不写盘。 */
        data class Invalid(val reason: String) : InsetsInput
    }

    /**
     * 解析设置页留白输入。此前 UI 直接 `mapNotNull { toIntOrNull() }` 后构造
     * [SafeAreaRect]：负数/留白和超屏宽时 require 抛异常未捕获直接崩；
     * 非数字被 mapNotNull 吞掉后个数不足，又被当成留空静默清除了已有安全区。
     * 这里全部收口成 [InsetsInput]：只有真正留空才 [InsetsInput.Clear]，
     * 其余非法一律 [InsetsInput.Invalid] 带原因，旧值保留。
     */
    fun parseInsetsInput(raw: String, widthPixels: Int, heightPixels: Int): InsetsInput {
        if (widthPixels < MIN_WIDTH_PIXELS || heightPixels < MIN_HEIGHT_PIXELS) {
            return InsetsInput.Invalid("屏幕尺寸异常，无法设置安全区")
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return InsetsInput.Clear
        val parts = trimmed.split(',')
        if (parts.size != 4) {
            return InsetsInput.Invalid("格式不对：请填左,上,右,下四个留白像素，如 100,40,100,40")
        }
        // 用 Long 解析并先钳制再校验：此前 Int 解析下 left=right=Int.MAX_VALUE
        // 时 left+right 溢出成负数绕过「合计太大」检查，接着构造 SafeAreaRect
        // 因 right 坐标为负抛异常崩溃；超 Int 的大数则被误报「不是整数」。
        // 现在大数钳到屏尺寸量级后走正常合计校验，返回 Invalid 保留旧值。
        val parsed = parts.map { it.trim().toLongOrNull() }
        if (parsed.any { it == null }) {
            return InsetsInput.Invalid("留白必须是整数像素，不能有字母或小数")
        }
        val clampBound = maxOf(widthPixels, heightPixels).toLong()
        val insets = parsed.map { it!!.coerceIn(-1L, clampBound) }
        val left = insets[0]
        val top = insets[1]
        val right = insets[2]
        val bottom = insets[3]
        if (left < 0 || top < 0 || right < 0 || bottom < 0) {
            return InsetsInput.Invalid("留白不能是负数")
        }
        if (left + right > widthPixels - MIN_WIDTH_PIXELS) {
            return InsetsInput.Invalid(
                "左右留白合计太大：安全区宽度至少保留 ${MIN_WIDTH_PIXELS}px（当前屏宽 ${widthPixels}px）",
            )
        }
        if (top + bottom > heightPixels - MIN_HEIGHT_PIXELS) {
            return InsetsInput.Invalid(
                "上下留白合计太大：安全区高度至少保留 ${MIN_HEIGHT_PIXELS}px（当前屏高 ${heightPixels}px）",
            )
        }
        // 走到这里 left/right 已被合计校验 bound 在屏宽内，转 Int 安全。
        val rect = SafeAreaRect(
            left.toInt(), top.toInt(),
            (widthPixels - right).toInt(), (heightPixels - bottom).toInt(),
        )
        return validate(rect, widthPixels, heightPixels)
            ?.let { InsetsInput.Valid(it) }
            ?: InsetsInput.Invalid("安全区太小，未保存")
    }

    /**
     * 把按 [fromWidthPixels]x[fromHeightPixels] 存的安全区矩形等比缩放进
     * [toWidthPixels]x[toHeightPixels]（旧键迁移用：设置页旧口径与运行时
     * Surface 口径尺寸不同时按比例保住留白意图）。缩放后退化返回 null。
     */
    fun scaleRect(
        rect: SafeAreaRect,
        fromWidthPixels: Int,
        fromHeightPixels: Int,
        toWidthPixels: Int,
        toHeightPixels: Int,
    ): SafeAreaRect? {
        val source = validate(rect, fromWidthPixels, fromHeightPixels) ?: return null
        if (fromWidthPixels == toWidthPixels && fromHeightPixels == toHeightPixels) {
            return source
        }
        val scaled = runCatching {
            AirPlaySafeArea.scaleRect(
                source, fromWidthPixels, fromHeightPixels, toWidthPixels, toHeightPixels,
            )
        }.getOrNull() ?: return null
        return validate(scaled, toWidthPixels, toHeightPixels)
    }

    /** 是否等于全屏（设置 UI 判断「未裁剪」用；全屏矩形与未设置等价）。 */
    fun isFullScreen(rect: SafeAreaRect, widthPixels: Int, heightPixels: Int): Boolean =
        validate(rect, widthPixels, heightPixels) ==
            SafeAreaRect(0, 0, widthPixels, heightPixels)
}

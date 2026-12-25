package com.qplay.hicar

/**
 * HiCar 本地压低媒体音量的档位，与 CarPlay 的 NavDuckingLevel 对齐（存储值、百分比都一样）：
 * 安静剩 12%、标准剩 65%、响亮剩 40%。纯逻辑，可单测。
 *
 * 作用范围（与 CarPlay 不同，要说清）：HiCar 导航播报的压低是手机在自己混音时做的，车机这边
 * 不单独压媒体（见 platform AudioFocusPolicy：我们自己的导航申请引起的暂时可压低不理会）。
 * 本地真正下发「压低」档的只有两种情况：语音助手的声音单独走一路时压媒体、以及安卓 8.0 以下
 * 别的应用短暂出声时系统不会自动压低、由我们自己压。所以这个设置调的是这两种情况下媒体剩多少，
 * 不是导航播报时剩多少。
 *
 * 默认档：[STANDARD]（65%）。此前 HiCar 没有这个设置、本地压低写死剩 30%（platform 的
 * Level.DUCKED），没有旧存储值可迁移；新默认与 CarPlay 一致取 65%——CarPlay 也是从旧默认
 * 改到 65% 作为新默认，未存过值的用户直接用 65%。代价：语音助手单独分流时音乐压得比以前浅，
 * 觉得听不清助手回答的可以选安静档。
 */
enum class DuckingLevel(
    /** 存进设置里的文本，与 CarPlay 的 NavDuckingLevel.storageValue 一致，不能改。 */
    val storageValue: String,
    /** 压低时媒体保留的音量比例（0..1）。 */
    val gain: Float,
    /** 界面显示的百分比。 */
    val percent: Int,
) {
    QUIET("quiet", 0.12f, 12),
    STANDARD("standard_65", 0.65f, 65),
    LOUD("loud", 0.40f, 40),
    ;

    companion object {
        val DEFAULT = STANDARD

        /**
         * 解析存量值；没存过、认不出来（包括假想的旧写死档位文本如 "30"）一律按默认 [STANDARD]。
         * HiCar 此前从未存过这个键，所以不存在需要保留的旧选择。
         */
        fun parse(text: String?): DuckingLevel =
            entries.firstOrNull { it.storageValue == text } ?: DEFAULT

        /**
         * 把焦点策略下发的音量换成用户选的档位：只有「压低」那一档（platform 写死的
         * [PLATFORM_DUCKED_VOLUME]）被替换，正常（1）和静音（0）原样通过。
         */
        fun mapVolume(volume: Float, level: DuckingLevel): Float =
            if (volume == PLATFORM_DUCKED_VOLUME) level.gain else volume

        /** platform AudioFocusPolicy.Level.DUCKED 的写死音量（剩 30%），识别「压低」档的标记。 */
        const val PLATFORM_DUCKED_VOLUME = 0.3f
    }
}

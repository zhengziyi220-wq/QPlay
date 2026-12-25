package com.qplay.hicar

/**
 * HiCar 设置值的钳制/归一。纯逻辑，可单测；[AppSettings]、[AudioPreferences] 读写时都过这里，
 * 保证存进 SharedPreferences 的、和读出来消费的，永远是合法值（旧版本/手改 prefs 写进的怪值不带进连接）。
 */
object SettingsValues {

    /** 声明帧率上限：车机屏刷新率再高，声明超过这个数对手机编码只有负担。0 表示按屏幕刷新率。 */
    const val MAX_FPS = 120

    /** 帧率：0=自动（按屏幕刷新率）；负数按自动，超过 [MAX_FPS] 钳到 [MAX_FPS]。 */
    fun clampFps(value: Int): Int = value.coerceIn(0, MAX_FPS)

    /** 界面大小：只认 [DisplayPlan.UI_SCALE_CHOICES] 的档位，别的值按默认 100%。 */
    fun normalizeUiScale(value: Int): Int =
        value.takeIf { it in DisplayPlan.UI_SCALE_CHOICES } ?: DisplayPlan.DEFAULT_UI_SCALE

    /** 声音延后：只认 [choices]（AudioPreferences.DELAY_CHOICES）的档位，别的值按 0（最低缓冲）。 */
    fun normalizeDelayMillis(value: Int, choices: List<Int>): Int =
        value.takeIf { it in choices } ?: 0
}

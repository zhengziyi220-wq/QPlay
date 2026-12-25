package com.qplay.hicar

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsValuesTest {

    @Test
    fun `帧率钳制 0为自动 负数按自动 超上限钳到120`() {
        assertEquals(0, SettingsValues.clampFps(0))
        assertEquals(30, SettingsValues.clampFps(30))
        assertEquals(60, SettingsValues.clampFps(60))
        assertEquals(0, SettingsValues.clampFps(-30))
        assertEquals(120, SettingsValues.clampFps(120))
        assertEquals(120, SettingsValues.clampFps(1000))
    }

    @Test
    fun `界面大小只认档位 别的值按默认100`() {
        for (choice in DisplayPlan.UI_SCALE_CHOICES) {
            assertEquals(choice, SettingsValues.normalizeUiScale(choice))
        }
        assertEquals(100, SettingsValues.normalizeUiScale(90))
        assertEquals(100, SettingsValues.normalizeUiScale(0))
        assertEquals(100, SettingsValues.normalizeUiScale(-65))
        assertEquals(100, SettingsValues.normalizeUiScale(200))
    }

    @Test
    fun `声音延后只认档位 别的值按0`() {
        val choices = listOf(0, 50, 100, 150, 200, 300)
        for (choice in choices) {
            assertEquals(choice, SettingsValues.normalizeDelayMillis(choice, choices))
        }
        assertEquals(0, SettingsValues.normalizeDelayMillis(75, choices))
        assertEquals(0, SettingsValues.normalizeDelayMillis(-50, choices))
        assertEquals(0, SettingsValues.normalizeDelayMillis(1000, choices))
    }

    @Test
    fun `清晰度解析 没存过或认不出来按标准`() {
        assertEquals(VideoClarity.STANDARD, VideoClarity.parse(null))
        assertEquals(VideoClarity.STANDARD, VideoClarity.parse("ultra"))
        assertEquals(VideoClarity.HIGH, VideoClarity.parse("high"))
        assertEquals(VideoClarity.HIGHEST, VideoClarity.parse("highest"))
        // 各档声明码率在协议范围内，标准档不声明。
        assertEquals(null, VideoClarity.STANDARD.bitrate)
        for (clarity in VideoClarity.entries) {
            clarity.bitrate?.let {
                assertEquals(true, it in VideoClarity.MIN_BITRATE..VideoClarity.MAX_BITRATE)
            }
        }
    }
}

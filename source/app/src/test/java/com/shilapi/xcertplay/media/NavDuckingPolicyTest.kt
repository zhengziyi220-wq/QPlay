package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavDuckingPolicyTest {
    private val quiet = CarPlayAudioSettings(navDuckingLevel = NavDuckingLevel.QUIET)
    private val loud = CarPlayAudioSettings(navDuckingLevel = NavDuckingLevel.LOUD)

    @Test fun navigationAndEntertainmentClassification() {
        assertTrue(NavDuckingPolicy.isNavigationPrompt("alert", 100))
        assertTrue(NavDuckingPolicy.isNavigationPrompt("default", 100))
        assertTrue(NavDuckingPolicy.isNavigationPrompt("compatibility", 100))
        assertFalse(NavDuckingPolicy.isNavigationPrompt("media", 102))
        assertFalse(NavDuckingPolicy.isNavigationPrompt("telephony", 100))
        assertFalse(NavDuckingPolicy.isNavigationPrompt("speechRecognition", 100))

        assertTrue(NavDuckingPolicy.isEntertainment("media", 100))
        assertTrue(NavDuckingPolicy.isEntertainment("media", 102))
        assertFalse(NavDuckingPolicy.isEntertainment("default", 100))
        assertFalse(NavDuckingPolicy.isEntertainment("telephony", 102))
        assertFalse(NavDuckingPolicy.isEntertainment("speechRecognition", 102))
    }

    @Test fun duckGainLevels() {
        assertEquals(0.12f, NavDuckingPolicy.duckGain(NavDuckingLevel.QUIET), 0.001f)
        assertEquals(0.40f, NavDuckingPolicy.duckGain(NavDuckingLevel.LOUD), 0.001f)
        // H5 对齐档：保留 65% 音量。
        assertEquals(0.65f, NavDuckingPolicy.duckGain(NavDuckingLevel.STANDARD), 0.001f)
        assertTrue(
            NavDuckingPolicy.duckGain(NavDuckingLevel.LOUD) <
                NavDuckingPolicy.duckGain(NavDuckingLevel.STANDARD),
        )
        assertTrue(
            NavDuckingPolicy.duckGain(NavDuckingLevel.QUIET) <
                NavDuckingPolicy.duckGain(NavDuckingLevel.LOUD),
        )
    }

    @Test fun gainWhileNavigationPromptPlays() {
        assertEquals(
            NavDuckingPolicy.QUIET_GAIN,
            NavDuckingPolicy.entertainmentGain(quiet, true, -100, 500, focusDucked = false),
            0.001f,
        )
        assertEquals(
            NavDuckingPolicy.LOUD_GAIN,
            NavDuckingPolicy.entertainmentGain(loud, true, -100, 500, focusDucked = false),
            0.001f,
        )
    }

    @Test fun noDuckWhenDisabledOrNoNavigation() {
        val disabled = quiet.copy(navDuckingEnabled = false)
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(disabled, true, 0, 0, focusDucked = false),
            0.001f,
        )
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(quiet, false, 0, 0, focusDucked = false),
            0.001f,
        )
    }

    @Test fun safetyTimeoutRestoresWhenPacketsStop() {
        // 截止时刻已过（提示音播完+尾音余量，或无 PCM 的安全超时）：恢复。
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, 1, 5_000,
                focusDucked = false,
            ),
            0.001f,
        )
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(quiet, true, Long.MAX_VALUE, 0, focusDucked = false),
            0.001f,
        )
    }

    @Test fun maxDuckDurationHasRestoreWindow() {
        assertFalse(NavDuckingPolicy.inRestoreWindow(0))
        assertFalse(NavDuckingPolicy.inRestoreWindow(NavDuckingPolicy.MAX_DUCK_MS))
        assertTrue(NavDuckingPolicy.inRestoreWindow(NavDuckingPolicy.MAX_DUCK_MS + 1))
        assertTrue(
            NavDuckingPolicy.inRestoreWindow(
                NavDuckingPolicy.MAX_DUCK_MS + NavDuckingPolicy.RESTORE_WINDOW_MS - 1,
            ),
        )
        // 恢复窗口结束即重新 duck。
        assertFalse(
            NavDuckingPolicy.inRestoreWindow(
                NavDuckingPolicy.MAX_DUCK_MS + NavDuckingPolicy.RESTORE_WINDOW_MS,
            ),
        )
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, 0, NavDuckingPolicy.MAX_DUCK_MS + 1, focusDucked = false,
            ),
            0.001f,
        )
    }

    @Test fun focusDuckCombinesWithNavigationDuck() {
        assertEquals(
            NavDuckingPolicy.FOCUS_DUCK_GAIN,
            NavDuckingPolicy.entertainmentGain(quiet, false, Long.MAX_VALUE, 0, focusDucked = true),
            0.001f,
        )
        // 两者同时：取更低的那个。
        assertEquals(
            NavDuckingPolicy.QUIET_GAIN,
            NavDuckingPolicy.entertainmentGain(quiet, true, 0, 0, focusDucked = true),
            0.001f,
        )
        assertEquals(
            NavDuckingPolicy.FOCUS_DUCK_GAIN,
            NavDuckingPolicy.entertainmentGain(loud, true, 0, 0, focusDucked = true),
            0.001f,
        )
    }

    @Test fun focusGainKindPerChannel() {
        assertEquals(FocusGainKind.GAIN, NavDuckingPolicy.focusGainFor(AudioChannel.MEDIA))
        assertEquals(FocusGainKind.GAIN, NavDuckingPolicy.focusGainFor(AudioChannel.PHONE))
        assertEquals(
            FocusGainKind.GAIN_TRANSIENT,
            NavDuckingPolicy.focusGainFor(AudioChannel.NAVIGATION),
        )
        assertEquals(
            FocusGainKind.GAIN_TRANSIENT,
            NavDuckingPolicy.focusGainFor(AudioChannel.ASSISTANT),
        )
    }

    @Test fun settingsDefaultsAreOn() {
        val defaults = CarPlayAudioSettings()
        assertTrue(defaults.audioFocusEnabled)
        assertTrue(defaults.navDuckingEnabled)
        assertTrue(defaults.micSilenceCheckEnabled)
        assertEquals(100, defaults.micGainPercent)
        assertEquals(MicCodecPreference.AUTO, defaults.micCodecPreference)
        // H5 对齐新默认：ducking 65% 档、媒体缓冲 100ms、AAOS 总线映射关（现状）。
        assertEquals(NavDuckingLevel.STANDARD, defaults.navDuckingLevel)
        assertEquals(100, defaults.mediaBufferMs)
        assertFalse(defaults.automotiveBusMappingEnabled)
    }

    @Test fun duckingLevelStorageRoundTripAndFallback() {
        assertEquals(NavDuckingLevel.QUIET, NavDuckingLevel.fromStorage("quiet"))
        assertEquals(NavDuckingLevel.LOUD, NavDuckingLevel.fromStorage("loud"))
        assertEquals(NavDuckingLevel.STANDARD, NavDuckingLevel.fromStorage("standard_65"))
        // 未存过/无效值回新默认 STANDARD；已存 quiet/loud 的用户不受影响。
        assertEquals(NavDuckingLevel.STANDARD, NavDuckingLevel.fromStorage(null))
        assertEquals(NavDuckingLevel.STANDARD, NavDuckingLevel.fromStorage("garbage"))
    }

    @Test fun standardGainWhileNavigationPromptPlays() {
        val standard = CarPlayAudioSettings(navDuckingLevel = NavDuckingLevel.STANDARD)
        assertEquals(
            0.65f,
            NavDuckingPolicy.entertainmentGain(standard, true, -100, 500, focusDucked = false),
            0.001f,
        )
        // 外部焦点 duck 仍可把增益压到更低，取小逻辑不变。
        assertEquals(
            NavDuckingPolicy.FOCUS_DUCK_GAIN,
            NavDuckingPolicy.entertainmentGain(standard, true, -100, 500, focusDucked = true),
            0.001f,
        )
    }

    @Test fun timelineRestoresAfterPlaybackEndPlusTailNotPacketArrival() {
        val timeline = NavDuckingTimeline()
        // 整段 3 秒提示音在 t=1000 突发到达并解码入队：按包到达计时会在
        // t=3000（2 秒超时）恢复，此时提示音还在播；按播放进度应压到
        // 1000+3000+尾音余量。
        timeline.onPacket(1_000)
        repeat(30) { timeline.onPcmQueued(1_000, 100) }
        val deadline = 1_000L + 3_000L + NavDuckingPolicy.NAV_TAIL_MARGIN_MS
        assertEquals(deadline, timeline.deadlineMs())
        assertTrue(timeline.deadlineMs() > 1_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS)
        // 截止前仍 duck，截止后恢复。
        assertEquals(
            NavDuckingPolicy.QUIET_GAIN,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, 3_500 - timeline.deadlineMs(), 2_500, focusDucked = false,
            ),
            0.001f,
        )
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, deadline + 1 - timeline.deadlineMs(), 3_401, focusDucked = false,
            ),
            0.001f,
        )
    }

    @Test fun timelineRealtimePacketsExtendFromPlaybackEnd() {
        val timeline = NavDuckingTimeline()
        // 实时到达：每 100ms 一包 100ms PCM，播完时刻随包推进，不累积漂移。
        for (i in 0 until 10) {
            val now = 1_000L + i * 100L
            timeline.onPacket(now)
            timeline.onPcmQueued(now, 100)
        }
        assertEquals(
            2_000L + NavDuckingPolicy.NAV_TAIL_MARGIN_MS,
            timeline.deadlineMs(),
        )
    }

    @Test fun timelineWithoutPcmFallsBackToPacketTimeout() {
        val timeline = NavDuckingTimeline()
        assertEquals(0L, timeline.deadlineMs())
        timeline.onPacket(5_000)
        assertEquals(5_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS, timeline.deadlineMs())
        // 新一段播报（截止已过后包到达）清零重算，不带旧状态。
        timeline.onPcmQueued(5_100, 200)
        timeline.onPacket(20_000)
        assertEquals(20_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS, timeline.deadlineMs())
    }

    @Test fun shortPromptTailWaitKeepsTailDucked() {
        val timeline = NavDuckingTimeline()
        // 200ms 短提示 t=1000 入队，攒在预缓冲里尾等到 t=1500 才起播：
        // 按入队算截止 1000+200+400=1600，真实播完 1700，尾段会逃出 duck。
        timeline.onPacket(1_000)
        timeline.onPcmQueued(1_000, 200)
        assertEquals(1_600L, timeline.deadlineMs())
        timeline.onPlaybackStarted(1_500, queuedDurationMs = 200)
        assertEquals(1_500L + 200L + NavDuckingPolicy.NAV_TAIL_MARGIN_MS, timeline.deadlineMs())
        // 真实尾段（t=1650）仍压低，播完+尾音余量后恢复。
        assertEquals(
            NavDuckingPolicy.QUIET_GAIN,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, 1_650 - timeline.deadlineMs(), 650, focusDucked = false,
            ),
            0.001f,
        )
        assertEquals(
            1.0f,
            NavDuckingPolicy.entertainmentGain(
                quiet, true, timeline.deadlineMs() + 1 - timeline.deadlineMs(), 1_101,
                focusDucked = false,
            ),
            0.001f,
        )
    }

    @Test fun playbackStartedNeverShortensDeadline() {
        val timeline = NavDuckingTimeline()
        // 整段 3 秒已入队、起播时队列里只有预缓冲部分：截止保持入队累加值。
        timeline.onPacket(1_000)
        repeat(30) { timeline.onPcmQueued(1_000, 100) }
        timeline.onPlaybackStarted(1_100, queuedDurationMs = 500)
        assertEquals(
            1_000L + 3_000L + NavDuckingPolicy.NAV_TAIL_MARGIN_MS,
            timeline.deadlineMs(),
        )
        // 零时长起播通知不推截止（没播的 PCM 不算）。
        val empty = NavDuckingTimeline()
        empty.onPacket(1_000)
        empty.onPlaybackStarted(1_500, queuedDurationMs = 0)
        assertEquals(1_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS, empty.deadlineMs())
    }

    @Test fun packetsWithoutPcmDoNotKeepPushingDeadline() {
        val timeline = NavDuckingTimeline()
        // 包一直到、PCM 一直没播出来（解码死/丢包）：截止只认第一个包
        // 的安全超时，后续包不许把 duck 无限往后推。
        timeline.onPacket(1_000)
        for (i in 1..50) timeline.onPacket(1_000L + i * 100L)
        assertEquals(1_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS, timeline.deadlineMs())
        // 截止过后新包是新一段，重新定安全超时。
        timeline.onPacket(10_000)
        assertEquals(10_000L + NavDuckingPolicy.NAV_PACKET_TIMEOUT_MS, timeline.deadlineMs())
    }

    @Test fun focusChangeActions() {
        assertEquals(
            NavDuckingPolicy.FocusChangeAction.DUCK,
            NavDuckingPolicy.focusChangeAction(NavDuckingPolicy.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK),
        )
        assertEquals(
            NavDuckingPolicy.FocusChangeAction.CLEAR_DUCK,
            NavDuckingPolicy.focusChangeAction(NavDuckingPolicy.AUDIOFOCUS_GAIN),
        )
        assertEquals(
            NavDuckingPolicy.FocusChangeAction.KEEP_REQUEST,
            NavDuckingPolicy.focusChangeAction(NavDuckingPolicy.AUDIOFOCUS_LOSS_TRANSIENT),
        )
        // 永久丢失必须 abandon 旧请求，不能只删本地记录泄漏。
        assertEquals(
            NavDuckingPolicy.FocusChangeAction.ABANDON_REQUEST,
            NavDuckingPolicy.focusChangeAction(NavDuckingPolicy.AUDIOFOCUS_LOSS),
        )
    }
}

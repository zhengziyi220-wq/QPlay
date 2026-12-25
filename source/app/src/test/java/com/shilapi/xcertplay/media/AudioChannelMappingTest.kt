package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioChannelMappingTest {
    @Test fun busSwitchSelectsMode() {
        assertEquals(
            AudioChannelMappingMode.MOBILE_COMPATIBLE,
            AudioChannelMapper.modeFor(automotiveBusMappingEnabled = false),
        )
        assertEquals(
            AudioChannelMappingMode.AUTOMOTIVE_BUS,
            AudioChannelMapper.modeFor(automotiveBusMappingEnabled = true),
        )
    }

    @Test fun mobileCompatibleKeepsLegacyRouting() {
        val mode = AudioChannelMapper.modeFor(false)
        assertEquals(AudioChannel.MEDIA, AudioChannelMapper.map("media", 102, mode).channel)
        assertEquals(AudioChannel.NAVIGATION, AudioChannelMapper.map("default", 100, mode).channel)
        assertEquals(AudioChannel.NAVIGATION, AudioChannelMapper.map("compatibility", 100, mode).channel)
        assertEquals(AudioChannel.NAVIGATION, AudioChannelMapper.map("alert", 100, mode).channel)
        assertEquals(AudioChannel.PHONE, AudioChannelMapper.map("telephony", 100, mode).channel)
        assertEquals(AudioChannel.ASSISTANT, AudioChannelMapper.map("speechRecognition", 100, mode).channel)
    }

    @Test fun automotiveBusRoutesGenericStreamsToMediaBus() {
        val mode = AudioChannelMapper.modeFor(true)
        assertEquals(AudioChannel.MEDIA, AudioChannelMapper.map("media", 102, mode).channel)
        // 与手机兼容模式的唯一差别：default/compatibility 上媒体总线，alert 仍走导航。
        assertEquals(AudioChannel.MEDIA, AudioChannelMapper.map("default", 100, mode).channel)
        assertEquals(AudioChannel.MEDIA, AudioChannelMapper.map("compatibility", 100, mode).channel)
        assertEquals(AudioChannel.NAVIGATION, AudioChannelMapper.map("alert", 100, mode).channel)
        assertEquals(AudioContentType.MUSIC, AudioChannelMapper.map("default", 100, mode).contentType)
        assertEquals(AudioChannel.PHONE, AudioChannelMapper.map("telephony", 100, mode).channel)
    }

    @Test fun builtinMicIsPreferredWhenPresent() {
        val builtin = 15 // AudioDeviceInfo.TYPE_BUILTIN_MIC 的值，纯函数不依赖 Android 常量。
        assertEquals(1, MicrophoneDevicePolicy.preferredBuiltinMicIndex(listOf(7, builtin, 22), builtin))
        assertEquals(0, MicrophoneDevicePolicy.preferredBuiltinMicIndex(listOf(builtin, builtin), builtin))
        assertNull(MicrophoneDevicePolicy.preferredBuiltinMicIndex(listOf(7, 22), builtin))
        assertNull(MicrophoneDevicePolicy.preferredBuiltinMicIndex(emptyList(), builtin))
    }
}

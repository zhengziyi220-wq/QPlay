package com.shilapi.xcertplay.media

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], manifest = Config.NONE)
class CarPlayAudioPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val rawPrefs
        get() = context.getSharedPreferences(CarPlayAudioPreferenceKeys.FILE, Context.MODE_PRIVATE)
    private val prefs get() = CarPlayAudioPreferences(context)

    @Before fun reset() {
        rawPrefs.edit().clear().commit()
    }

    @Test fun defaultsAlignWithH5AndKeepBusMappingOff() {
        assertEquals(100, prefs.mediaBufferMs)
        assertFalse(prefs.automotiveBusMappingEnabled)
        assertEquals(NavDuckingLevel.STANDARD, prefs.navDuckingLevel)
        val snapshot = prefs.snapshot()
        assertEquals(100, snapshot.mediaBufferMs)
        assertFalse(snapshot.automotiveBusMappingEnabled)
        assertEquals(NavDuckingLevel.STANDARD, snapshot.navDuckingLevel)
        // 默认值不落盘。
        assertFalse(rawPrefs.contains(CarPlayAudioPreferenceKeys.KEY_MEDIA_BUFFER_MS))
    }

    @Test fun mediaBufferPersistsAndClamps() {
        prefs.mediaBufferMs = 250
        assertEquals(250, prefs.mediaBufferMs)
        assertEquals(
            250,
            rawPrefs.getInt(CarPlayAudioPreferenceKeys.KEY_MEDIA_BUFFER_MS, -1),
        )
        prefs.mediaBufferMs = 10
        assertEquals(50, prefs.mediaBufferMs)
        prefs.mediaBufferMs = 9999
        assertEquals(500, prefs.mediaBufferMs)
        // 存量脏值读时钳住。
        rawPrefs.edit()
            .putInt(CarPlayAudioPreferenceKeys.KEY_MEDIA_BUFFER_MS, 1)
            .commit()
        assertEquals(50, prefs.mediaBufferMs)
        assertEquals(50, prefs.snapshot().mediaBufferMs)
    }

    @Test fun automotiveBusMappingPersists() {
        prefs.automotiveBusMappingEnabled = true
        assertTrue(prefs.automotiveBusMappingEnabled)
        assertTrue(prefs.snapshot().automotiveBusMappingEnabled)
        assertEquals(
            "automotive_bus_mapping_enabled",
            CarPlayAudioPreferenceKeys.KEY_AUTOMOTIVE_BUS_MAPPING_ENABLED,
        )
    }

    @Test fun storedDuckingLevelSurvivesNewDefault() {
        rawPrefs.edit()
            .putString(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_LEVEL, "quiet")
            .commit()
        assertEquals(NavDuckingLevel.QUIET, prefs.navDuckingLevel)
        prefs.navDuckingLevel = NavDuckingLevel.STANDARD
        assertEquals(
            "standard_65",
            rawPrefs.getString(CarPlayAudioPreferenceKeys.KEY_NAV_DUCKING_LEVEL, null),
        )
        assertEquals(NavDuckingLevel.STANDARD, prefs.navDuckingLevel)
    }
}

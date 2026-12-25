package com.shilapi.xcertplay.airplay

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class CarPlayDisplayPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val rawPrefs
        get() = context.getSharedPreferences(
            CarPlayDisplayPreferences.PREFS_FILE, Context.MODE_PRIVATE,
        )
    private val prefs get() = CarPlayDisplayPreferences(context)

    @Before fun reset() {
        rawPrefs.edit().clear().commit()
    }

    @Test fun defaultsAreHevcOnFullScreenDrawOutside() {
        assertTrue(prefs.hevcEnabled)
        assertNull(prefs.safeArea(1920, 720))
        assertTrue(prefs.drawUiOutsideSafeArea(1920, 720))
        // 默认值不落盘：没存过键，靠默认值。
        assertFalse(rawPrefs.contains(CarPlayDisplayPreferences.KEY_HEVC_ENABLED))
    }

    @Test fun hevcTogglePersistsUnderItsOwnKey() {
        prefs.hevcEnabled = false
        assertFalse(prefs.hevcEnabled)
        assertEquals(
            false,
            rawPrefs.getBoolean(CarPlayDisplayPreferences.KEY_HEVC_ENABLED, true),
        )
        // 与 CarLink 投屏的 cast_hevc 键名不同，不会互相串。
        assertEquals("carplay_hevc_enabled", CarPlayDisplayPreferences.KEY_HEVC_ENABLED)
    }

    @Test fun safeAreaIsStoredPerResolution() {
        val rect = SafeAreaRect(100, 40, 1820, 680)
        assertTrue(prefs.setSafeArea(1920, 720, rect))
        assertEquals(rect, prefs.safeArea(1920, 720))
        assertEquals(
            "100,40,1820,680",
            rawPrefs.getString(CarPlayDisplayPreferences.safeAreaKey(1920, 720), null),
        )
        // 另一个分辨率互不影响，仍是全屏默认。
        assertNull(prefs.safeArea(1280, 720))
        assertTrue(prefs.drawUiOutsideSafeArea(1280, 720))
    }

    @Test fun drawOutsideIsStoredPerResolution() {
        prefs.setDrawUiOutsideSafeArea(1920, 720, false)
        assertFalse(prefs.drawUiOutsideSafeArea(1920, 720))
        assertTrue(prefs.drawUiOutsideSafeArea(1280, 720))
    }

    @Test fun invalidRectIsNotStored() {
        assertFalse(prefs.setSafeArea(1920, 720, SafeAreaRect(0, 0, 32, 720)))
        assertNull(prefs.safeArea(1920, 720))
    }

    @Test fun corruptStoredValueReadsAsFullScreen() {
        rawPrefs.edit()
            .putString(CarPlayDisplayPreferences.safeAreaKey(1920, 720), "garbage")
            .commit()
        assertNull(prefs.safeArea(1920, 720))
    }

    @Test fun clearingRestoresDefaultsForThatResolutionOnly() {
        prefs.setSafeArea(1920, 720, SafeAreaRect(100, 40, 1820, 680))
        prefs.setDrawUiOutsideSafeArea(1920, 720, false)
        prefs.setSafeArea(1280, 720, SafeAreaRect(50, 20, 1230, 700))

        prefs.clearSafeAreaSettings(1920, 720)

        assertNull(prefs.safeArea(1920, 720))
        assertTrue(prefs.drawUiOutsideSafeArea(1920, 720))
        assertEquals(SafeAreaRect(50, 20, 1230, 700), prefs.safeArea(1280, 720))
    }

    @Test fun settingNullRectClearsIt() {
        prefs.setSafeArea(1920, 720, SafeAreaRect(100, 40, 1820, 680))
        assertTrue(prefs.setSafeArea(1920, 720, null))
        assertNull(prefs.safeArea(1920, 720))
    }

    @Test fun keyNamesAndDisplaySizeFloorAreStable() {
        assertEquals("carplay_display", CarPlayDisplayPreferences.PREFS_FILE)
        assertEquals(
            "carplay_safe_area_1920x720",
            CarPlayDisplayPreferences.safeAreaKey(1920, 720),
        )
        assertEquals(
            "carplay_safe_area_draw_outside_1920x720",
            CarPlayDisplayPreferences.drawUiOutsideSafeAreaKey(1920, 720),
        )
        assertEquals(640, CarPlayDisplayPreferences.displayWidth(320))
        assertEquals(1920, CarPlayDisplayPreferences.displayWidth(1920))
        assertEquals(480, CarPlayDisplayPreferences.displayHeight(240))
        assertEquals(720, CarPlayDisplayPreferences.displayHeight(720))
    }

    @Test fun mainDisplayParamsDefaultToH5Values() {
        assertEquals(200, prefs.physicalWidthMm)
        assertEquals(1.0f, prefs.scale, 0.001f)
        assertEquals(60, prefs.fps)
        assertEquals(MainDisplayParams(200, 1.0f, 60), prefs.mainDisplayParams())
        assertFalse(rawPrefs.contains(CarPlayDisplayPreferences.KEY_PHYSICAL_WIDTH_MM))
    }

    @Test fun mainDisplayParamsPersistAndClampOnWriteAndRead() {
        prefs.physicalWidthMm = 320
        prefs.scale = 1.5f
        prefs.fps = 45
        assertEquals(320, prefs.physicalWidthMm)
        assertEquals(1.5f, prefs.scale, 0.001f)
        assertEquals(45, prefs.fps)

        prefs.physicalWidthMm = 10
        prefs.scale = 9.0f
        prefs.fps = 120
        assertEquals(50, prefs.physicalWidthMm)
        assertEquals(2.0f, prefs.scale, 0.001f)
        assertEquals(60, prefs.fps)

        // 存量脏值（绕过 setter 直接写）读时也要钳住。
        rawPrefs.edit()
            .putInt(CarPlayDisplayPreferences.KEY_PHYSICAL_WIDTH_MM, 9999)
            .putFloat(CarPlayDisplayPreferences.KEY_SCALE, Float.NaN)
            .putInt(CarPlayDisplayPreferences.KEY_FPS, 5)
            .commit()
        assertEquals(400, prefs.physicalWidthMm)
        assertEquals(1.0f, prefs.scale, 0.001f)
        assertEquals(30, prefs.fps)
    }

    @Test fun clampPureFunctions() {
        assertEquals(50, CarPlayDisplayPreferences.clampPhysicalWidthMm(0))
        assertEquals(400, CarPlayDisplayPreferences.clampPhysicalWidthMm(401))
        assertEquals(200, CarPlayDisplayPreferences.clampPhysicalWidthMm(200))
        assertEquals(0.3f, CarPlayDisplayPreferences.clampScale(0.1f), 0.001f)
        assertEquals(2.0f, CarPlayDisplayPreferences.clampScale(2.5f), 0.001f)
        assertEquals(1.0f, CarPlayDisplayPreferences.clampScale(Float.POSITIVE_INFINITY), 0.001f)
        assertEquals(30, CarPlayDisplayPreferences.clampFps(24))
        assertEquals(47, CarPlayDisplayPreferences.clampFps(47))
        assertEquals(60, CarPlayDisplayPreferences.clampFps(90))
    }

    @Test fun applyMainDisplayParamsScalesPixelsInsetsAndWritesFields() {
        val base = AirPlayDisplayConfig(
            widthPixels = 1920, heightPixels = 720,
            safeArea = AirPlayInsets(top = 10, bottom = 20, left = 30, right = 40),
        )
        val applied = CarPlayDisplayPreferences.applyMainDisplayParams(
            base, MainDisplayParams(physicalWidthMm = 320, scale = 0.5f, fps = 45),
        )
        assertEquals(960, applied.widthPixels)
        assertEquals(360, applied.heightPixels)
        assertEquals(320, applied.widthPhysicalMm)
        assertNull(applied.heightPhysicalMm)
        assertEquals(45, applied.fps)
        assertEquals(0.5f, applied.scale, 0.001f)
        assertEquals(AirPlayInsets(5, 10, 15, 20), applied.safeArea)

        // 默认参数 = 原样（物理宽显式写 200，与 /info 旧缺省一致）。
        val identity = CarPlayDisplayPreferences.applyMainDisplayParams(base, MainDisplayParams())
        assertEquals(1920, identity.widthPixels)
        assertEquals(720, identity.heightPixels)
        assertEquals(200, identity.widthPhysicalMm)
        assertEquals(60, identity.fps)
    }

    @Test fun settingsDisplaySizePrefersRuntimeRecord() {
        // 有运行时记录：设置页与运行时同口径；没有：横屏估算（宽取大边）。
        assertEquals(
            2280 to 1080,
            CarPlayDisplayPreferences.settingsDisplaySize(1080, 2400, 2280 to 1080),
        )
        assertEquals(
            2400 to 1080,
            CarPlayDisplayPreferences.settingsDisplaySize(1080, 2400, null),
        )
        assertEquals(
            1920 to 720,
            CarPlayDisplayPreferences.settingsDisplaySize(1920, 720, null),
        )
        assertNull(prefs.runtimeDisplaySize())
        prefs.recordRuntimeDisplaySize(2280, 1080)
        assertEquals(2280 to 1080, prefs.runtimeDisplaySize())
        assertEquals(2280 to 1080, prefs.settingsDisplaySize(1080, 2400))
    }

    @Test fun legacyTransposedSafeAreaMigratesToRuntimeKey() {
        // 旧设置页竖屏口径存 720x1920，运行时横屏 1920x720 读：等比迁移。
        rawPrefs.edit()
            .putString(CarPlayDisplayPreferences.safeAreaKey(720, 1920), "72,192,648,1728")
            .commit()
        assertEquals(SafeAreaRect(192, 72, 1728, 648), prefs.safeArea(1920, 720))
        // 已写入运行时键；旧键保留（读迁移不删键，候选尺寸可能是别的
        // 分辨率的真实设置），之后精确键优先。
        assertEquals(
            "192,72,1728,648",
            rawPrefs.getString(CarPlayDisplayPreferences.safeAreaKey(1920, 720), null),
        )
        assertTrue(rawPrefs.contains(CarPlayDisplayPreferences.safeAreaKey(720, 1920)))
        assertEquals(SafeAreaRect(192, 72, 1728, 648), prefs.safeArea(1920, 720))
    }

    @Test fun clearingSafeAreaDoesNotResurrectLegacyKey() {
        rawPrefs.edit()
            .putString(CarPlayDisplayPreferences.safeAreaKey(720, 1920), "72,192,648,1728")
            .commit()
        assertTrue(prefs.setSafeArea(1920, 720, null))
        assertNull(prefs.safeArea(1920, 720))
        // 防复活靠墓碑，不靠删旧键：旧口径键原样保留。
        assertEquals(
            "72,192,648,1728",
            rawPrefs.getString(CarPlayDisplayPreferences.safeAreaKey(720, 1920), null),
        )
        assertEquals(
            CarPlayDisplayPreferences.SAFE_AREA_CLEARED,
            rawPrefs.getString(CarPlayDisplayPreferences.safeAreaKey(1920, 720), null),
        )
    }

    @Test fun legacyCandidateSizesWidenedAndDeduped() {
        // 候选放宽：转置/估算/原始屏幕/未夹下限估算/夹取变体/上次运行时尺寸。
        val candidates = CarPlayDisplayPreferences.legacyCandidateSizes(
            1920, 720, 1080, 2400, 2280 to 1080,
        )
        assertEquals(720 to 1920, candidates.first())
        assertTrue(candidates.contains(2400 to 1080))
        assertTrue(candidates.contains(1080 to 2400))
        assertTrue(candidates.contains(2280 to 1080))
        assertTrue(candidates.contains(1080 to 2280))
        assertFalse(candidates.contains(1920 to 720))
        assertEquals(candidates.distinct(), candidates)
        // 精确尺寸本身不进候选，非正尺寸过滤。
        assertFalse(
            CarPlayDisplayPreferences.legacyCandidateSizes(2400, 1080, 1080, 2400, null)
                .contains(2400 to 1080),
        )
    }

    @Test fun safeAreaMigratesFromPreviousRuntimeSizeWithoutDeleting() {
        // 上次运行时尺寸下存的安全区（换 Surface 尺寸后）也能迁回来。
        prefs.recordRuntimeDisplaySize(2280, 1080)
        rawPrefs.edit()
            .putString(CarPlayDisplayPreferences.safeAreaKey(2280, 1080), "228,108,2052,972")
            .commit()
        assertEquals(SafeAreaRect(192, 72, 1728, 648), prefs.safeArea(1920, 720))
        assertTrue(rawPrefs.contains(CarPlayDisplayPreferences.safeAreaKey(2280, 1080)))
    }

    @Test fun legacyDrawOutsideMigrates() {
        rawPrefs.edit()
            .putBoolean(CarPlayDisplayPreferences.drawUiOutsideSafeAreaKey(720, 1920), false)
            .commit()
        assertFalse(prefs.drawUiOutsideSafeArea(1920, 720))
        // 迁移复制不删旧键。
        assertTrue(rawPrefs.contains(
            CarPlayDisplayPreferences.drawUiOutsideSafeAreaKey(720, 1920)))
    }
}

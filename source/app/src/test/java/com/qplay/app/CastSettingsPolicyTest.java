package com.qplay.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 帧率/HEVC 生效判定（0.12.0 审计 #11）：偏好漂移触发 deInit 重读；
 * HEVC 无硬解自动退 H.264（只有软解也不宣告）。
 */
public class CastSettingsPolicyTest {

    @Test
    public void hevcNeedsUserOnAndHardware() {
        assertEquals(CastSettingsPolicy.HevcDecision.ENABLED_HARDWARE,
                CastSettingsPolicy.hevcDecision(true, true, false));
        assertTrue(CastSettingsPolicy.hevcDecision(true, true, true).enabled);
    }

    @Test
    public void hevcSoftwareOnlyFallsBackToH264() {
        CastSettingsPolicy.HevcDecision d = CastSettingsPolicy.hevcDecision(true, false, true);
        assertEquals(CastSettingsPolicy.HevcDecision.DISABLED_SOFTWARE_ONLY, d);
        assertFalse(d.enabled);
    }

    @Test
    public void hevcNoDecoderFallsBackToH264() {
        assertEquals(CastSettingsPolicy.HevcDecision.DISABLED_NO_DECODER,
                CastSettingsPolicy.hevcDecision(true, false, false));
    }

    @Test
    public void hevcUserOffStaysOffEvenWithHardware() {
        assertEquals(CastSettingsPolicy.HevcDecision.DISABLED_BY_USER,
                CastSettingsPolicy.hevcDecision(false, true, true));
    }

    @Test
    public void unchangedSettingsAreNotStale() {
        assertFalse(CastSettingsPolicy.isStale(60, 1, 60, true));
        assertFalse(CastSettingsPolicy.isStale(30, 0, 30, false));
    }

    @Test
    public void fpsChangeIsStale() {
        assertTrue(CastSettingsPolicy.isStale(60, 1, 30, true));
        assertTrue(CastSettingsPolicy.isStale(30, 1, 60, true));
    }

    @Test
    public void hevcPrefChangeIsStale() {
        assertTrue(CastSettingsPolicy.isStale(60, 1, 60, false));
        assertTrue(CastSettingsPolicy.isStale(60, 0, 60, true));
    }

    @Test
    public void neverInitializedIsNotStale() {
        // 从未 init 时新链路自然读新偏好，不需要先拆一遍。
        assertFalse(CastSettingsPolicy.isStale(0, -1, 30, false));
    }

    @Test
    public void fpsClampsToSdkRange() {
        assertEquals(15, CastSettingsPolicy.clampFps(1));
        assertEquals(60, CastSettingsPolicy.clampFps(120));
        assertEquals(30, CastSettingsPolicy.clampFps(30));
        // 偏好写了越界值时按钳制后比对，不误判漂移反复拆 SDK。
        assertFalse(CastSettingsPolicy.isStale(60, 1, 120, true));
    }
}

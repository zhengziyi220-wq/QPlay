package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeAreaPolicyTest {
    private val w = 1920
    private val h = 720

    @Test fun encodeDecodeRoundTrip() {
        val rect = SafeAreaRect(100, 40, 1820, 680)
        val encoded = SafeAreaPolicy.encode(rect, w, h)
        assertEquals("100,40,1820,680", encoded)
        assertEquals(rect, SafeAreaPolicy.decode(encoded, w, h))
    }

    @Test fun decodeToleratesWhitespace() {
        assertEquals(
            SafeAreaRect(100, 40, 1820, 680),
            SafeAreaPolicy.decode(" 100, 40, 1820, 680 ", w, h),
        )
    }

    @Test fun decodeRejectsMalformedValues() {
        for (bad in listOf(null, "", "1,2,3", "1,2,3,4,5", "a,b,c,d", "100;40;1820;680")) {
            assertNull(bad, SafeAreaPolicy.decode(bad, w, h))
        }
    }

    @Test fun decodeRejectsDegenerateRectangles() {
        // right <= left / bottom <= top 构造期就非法。
        assertNull(SafeAreaPolicy.decode("500,40,500,680", w, h))
        assertNull(SafeAreaPolicy.decode("500,40,400,680", w, h))
        assertNull(SafeAreaPolicy.decode("-1,40,1820,680", w, h))
        // 尺寸小于最小安全区。
        assertNull(SafeAreaPolicy.decode("100,40,140,680", w, h))
        assertNull(SafeAreaPolicy.decode("100,40,1820,80", w, h))
    }

    @Test fun rectBeyondDisplayIsClamped() {
        assertEquals(
            SafeAreaRect(100, 40, w, h),
            SafeAreaPolicy.decode("100,40,9999,9999", w, h),
        )
        assertEquals(
            SafeAreaRect(100, 40, w, h),
            SafeAreaPolicy.validate(SafeAreaRect(100, 40, 9999, 9999), w, h),
        )
    }

    @Test fun encodeRejectsTooSmallRect() {
        assertNull(SafeAreaPolicy.encode(SafeAreaRect(0, 0, 32, 720), w, h))
    }

    @Test fun invalidDisplaySizeYieldsNull() {
        assertNull(SafeAreaPolicy.decode("0,0,640,480", 0, 480))
        assertNull(SafeAreaPolicy.validate(SafeAreaRect(0, 0, 64, 64), 32, 32))
    }

    @Test fun toInsetsConvertsRectToMargins() {
        val insets = SafeAreaPolicy.toInsets(SafeAreaRect(100, 40, 1820, 680), w, h)
        assertEquals(AirPlayInsets(top = 40, bottom = 40, left = 100, right = 100), insets)
    }

    @Test fun toInsetsAlignsSafeSizeToEven() {
        // 宽 1721（奇数）：右界 +1 对齐到偶数，right inset 少 1。
        val insets = SafeAreaPolicy.toInsets(SafeAreaRect(100, 40, 1821, 680), w, h)
        assertEquals(AirPlayInsets(top = 40, bottom = 40, left = 100, right = 98), insets)
    }

    @Test fun fullScreenRectGivesZeroInsets() {
        val full = SafeAreaRect(0, 0, w, h)
        assertTrue(SafeAreaPolicy.isFullScreen(full, w, h))
        assertEquals(AirPlayInsets(), SafeAreaPolicy.toInsets(full, w, h))
        assertFalse(SafeAreaPolicy.isFullScreen(SafeAreaRect(1, 0, w, h), w, h))
    }

    @Test fun safeAreaFlowsIntoInfoPlist() {
        val rect = SafeAreaRect(100, 40, 1820, 680)
        val config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:02",
            sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(
                widthPixels = w,
                heightPixels = h,
                safeArea = SafeAreaPolicy.toInsets(rect, w, h),
                safeAreaDrawOutside = false,
            ),
            hevc = true,
        )
        val info = AirPlayInfoPlist.build(config)
        assertEquals(emptyMap<String, Any?>(), info["hevcInfo"])
        val display = (info["displays"] as List<*>).single() as Map<*, *>
        val viewArea = (display["viewAreas"] as List<*>).single() as Map<*, *>
        val safeArea = viewArea["safeArea"] as Map<*, *>
        assertEquals(1720, safeArea["widthPixels"])
        assertEquals(640, safeArea["heightPixels"])
        assertEquals(100, safeArea["originXPixels"])
        assertEquals(40, safeArea["originYPixels"])
        assertEquals(false, safeArea["drawUIOutsideSafeArea"])
    }

    @Test fun parseInsetsInputBlankClearsOnly() {
        assertEquals(
            SafeAreaPolicy.InsetsInput.Clear,
            SafeAreaPolicy.parseInsetsInput("", w, h),
        )
        assertEquals(
            SafeAreaPolicy.InsetsInput.Clear,
            SafeAreaPolicy.parseInsetsInput("   ", w, h),
        )
    }

    @Test fun parseInsetsInputValidConvertsMargins() {
        assertEquals(
            SafeAreaPolicy.InsetsInput.Valid(SafeAreaRect(100, 40, 1820, 680)),
            SafeAreaPolicy.parseInsetsInput("100,40,100,40", w, h),
        )
        assertEquals(
            SafeAreaPolicy.InsetsInput.Valid(SafeAreaRect(100, 40, 1820, 680)),
            SafeAreaPolicy.parseInsetsInput(" 100 , 40 , 100 , 40 ", w, h),
        )
    }

    @Test fun parseInsetsInputRejectsInsteadOfCrashingOrClearing() {
        // 负数、留白和超屏、非数字、个数不对：全部 Invalid（保留旧值），不崩不清除。
        for (bad in listOf(
            "-1,40,100,40", "100,-40,100,40",
            "1000,40,1000,40", "100,400,100,400",
            "1920,0,0,0", "0,720,0,0",
            "a,40,100,40", "100,40,100,x", "1.5,40,100,40",
            "100,40,100", "100,40,100,40,5", "100;40;100;40",
        )) {
            val result = SafeAreaPolicy.parseInsetsInput(bad, w, h)
            assertTrue(bad, result is SafeAreaPolicy.InsetsInput.Invalid)
        }
    }

    @Test fun parseInsetsInputHugeValuesInvalidNotCrash() {
        // Int.MAX+Int.MAX 此前溢出成负数绕过合计校验并在构造矩形时崩溃；
        // 超 Int / 超 Long 的大数同样只能 Invalid（保留旧值），不崩不清除。
        for (bad in listOf(
            "${Int.MAX_VALUE},40,${Int.MAX_VALUE},40",
            "100,${Int.MAX_VALUE},100,${Int.MAX_VALUE}",
            "99999999999,40,100,40",
            "100,40,99999999999999999999999,40",
            "-99999999999,40,100,40",
            "${Int.MAX_VALUE},0,0,0",
        )) {
            val result = SafeAreaPolicy.parseInsetsInput(bad, w, h)
            assertTrue(bad, result is SafeAreaPolicy.InsetsInput.Invalid)
        }
        // 边界合法值不受钳制影响：左右合计恰好留 64px。
        assertTrue(
            SafeAreaPolicy.parseInsetsInput("928,40,928,40", w, h)
                is SafeAreaPolicy.InsetsInput.Valid,
        )
    }

    @Test fun decodeHugeCoordinatesClampedNotDropped() {
        // 超 Int 的 right/bottom 钳到屏边（与 9999 同口径），不整条丢弃。
        assertEquals(
            SafeAreaRect(100, 40, w, h),
            SafeAreaPolicy.decode("100,40,99999999999,99999999999", w, h),
        )
        // left 超屏钳完退化、负数、超 Long：无效返回 null，不抛异常。
        assertNull(SafeAreaPolicy.decode("99999999999,40,99999999999,680", w, h))
        assertNull(SafeAreaPolicy.decode("-99999999999,40,1820,680", w, h))
        assertNull(SafeAreaPolicy.decode("100,40,99999999999999999999999,680", w, h))
    }

    @Test fun scaleRectCarriesMarginsAcrossSizes() {
        // 竖屏旧口径 720x1920 的留白迁到横屏 1920x720：按轴等比。
        val scaled = SafeAreaPolicy.scaleRect(
            SafeAreaRect(72, 192, 648, 1728), 720, 1920, w, h,
        )
        assertEquals(SafeAreaRect(192, 72, 1728, 648), scaled)
        assertEquals(
            SafeAreaRect(100, 40, 1820, 680),
            SafeAreaPolicy.scaleRect(SafeAreaRect(100, 40, 1820, 680), w, h, w, h),
        )
        assertNull(SafeAreaPolicy.scaleRect(SafeAreaRect(0, 0, 32, 720), w, h, 1280, 720))
    }
}

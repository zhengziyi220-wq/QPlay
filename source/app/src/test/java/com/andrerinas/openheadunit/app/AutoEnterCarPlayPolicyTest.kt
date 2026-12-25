package com.andrerinas.openheadunit.app

import com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy.Reason
import com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEnterCarPlayPolicyTest {

    private fun decide(
        enabled: Boolean = true,
        lastModeName: String? = "CARPLAY",
        action: String? = "android.intent.action.BOOT_COMPLETED",
        userUnlocked: Boolean = true,
        bootLoopStrikes: Int = 0,
        nowElapsedMs: Long = 60_000L,
        bootCount: Int = 7,
        lastLaunchElapsedMs: Long? = null,
        lastLaunchBootCount: Int = -1,
    ) = AutoEnterCarPlayPolicy.decide(
        enabled, lastModeName, action, userUnlocked, bootLoopStrikes,
        nowElapsedMs, bootCount, lastLaunchElapsedMs, lastLaunchBootCount,
    )

    // ---- 开关 × 上次模式 ----

    @Test
    fun `switch off never enters even when last mode is CarPlay`() {
        val d = decide(enabled = false)
        assertFalse(d.enter)
        assertEquals(Reason.DISABLED, d.reason)
    }

    @Test
    fun `switch on and last mode CarPlay enters on boot`() {
        val d = decide()
        assertTrue(d.enter)
        assertEquals(Reason.ENTER, d.reason)
        assertEquals(Trigger.BOOT, d.trigger)
    }

    @Test
    fun `switch on but last mode not CarPlay does not enter`() {
        for (mode in listOf("CARLINK", "CARLIFE", null, "", "carplay")) {
            val d = decide(lastModeName = mode)
            assertFalse("mode=$mode", d.enter)
            assertEquals("mode=$mode", Reason.LAST_MODE_NOT_CARPLAY, d.reason)
        }
    }

    // ---- 触发源 ----

    @Test
    fun `every listened boot action is a boot trigger`() {
        val bootActions = listOf(
            "android.intent.action.BOOT_COMPLETED",
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            "android.intent.action.USER_UNLOCKED",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.mediatek.intent.action.QUICKBOOT_POWERON",
            "com.mediatek.intent.action.BOOT_IPO",
        )
        for (action in bootActions) {
            assertEquals(action, Trigger.BOOT, AutoEnterCarPlayPolicy.triggerOf(action))
            assertTrue(action, decide(action = action).enter)
        }
    }

    @Test
    fun `every listened ACC action is an ACC wake trigger and enters`() {
        val accActions = listOf(
            "com.fyt.boot.ACCON",
            "com.glsx.boot.ACCON",
            "android.intent.action.ACTION_MT_COMMAND_SLEEP_OUT",
            "com.cayboy.action.ACC_ON",
            "com.carboy.action.ACC_ON",
        )
        for (action in accActions) {
            assertEquals(action, Trigger.ACC_WAKE, AutoEnterCarPlayPolicy.triggerOf(action))
            val d = decide(action = action, nowElapsedMs = 3_600_000L)
            assertTrue(action, d.enter)
            // ACC 点火不是系统崩溃重启，不记 boot-loop strike。
            assertFalse(action, d.takeBootLoopStrike)
        }
    }

    @Test
    fun `unrelated or missing action does not enter`() {
        for (action in listOf(null, "", "android.intent.action.SCREEN_ON", "com.example.ACC_ON")) {
            val d = decide(action = action)
            assertFalse("action=$action", d.enter)
            assertEquals("action=$action", Reason.NOT_BOOT_OR_ACC, d.reason)
            assertEquals("action=$action", Trigger.OTHER, d.trigger)
        }
    }

    @Test
    fun `all actions set is exactly the boot plus ACC actions`() {
        assertEquals(12, AutoEnterCarPlayPolicy.ALL_ACTIONS.size)
    }

    // ---- 锁屏 ----

    @Test
    fun `locked device waits instead of entering`() {
        val d = decide(action = "android.intent.action.LOCKED_BOOT_COMPLETED", userUnlocked = false)
        assertFalse(d.enter)
        assertEquals(Reason.LOCKED, d.reason)
    }

    // ---- 防重复拉起 ----

    @Test
    fun `second broadcast in the same boot within the window is a duplicate`() {
        // LOCKED_BOOT_COMPLETED 先进，几秒后 BOOT_COMPLETED / USER_UNLOCKED 连发。
        val d = decide(nowElapsedMs = 65_000L, lastLaunchElapsedMs = 60_000L, lastLaunchBootCount = 7)
        assertFalse(d.enter)
        assertEquals(Reason.DUPLICATE, d.reason)
    }

    @Test
    fun `same boot after the window enters again - ACC off and on`() {
        val d = decide(
            action = "com.fyt.boot.ACCON",
            nowElapsedMs = 60_000L + AutoEnterCarPlayPolicy.DUPLICATE_WINDOW_MS,
            lastLaunchElapsedMs = 60_000L,
            lastLaunchBootCount = 7,
        )
        assertTrue(d.enter)
    }

    @Test
    fun `new boot count is never a duplicate even inside the window`() {
        // 快速重启：elapsedRealtime 撞在冷却窗内，但开机次数变了，是新的一次开机。
        val d = decide(nowElapsedMs = 62_000L, bootCount = 8, lastLaunchElapsedMs = 60_000L, lastLaunchBootCount = 7)
        assertTrue(d.enter)
    }

    @Test
    fun `without boot count a backwards elapsed clock means a reboot happened`() {
        val d = decide(nowElapsedMs = 30_000L, bootCount = -1, lastLaunchElapsedMs = 3_600_000L, lastLaunchBootCount = -1)
        assertTrue(d.enter)
    }

    @Test
    fun `without boot count the window still dedupes a broadcast burst`() {
        val d = decide(nowElapsedMs = 61_000L, bootCount = -1, lastLaunchElapsedMs = 60_000L, lastLaunchBootCount = -1)
        assertFalse(d.enter)
        assertEquals(Reason.DUPLICATE, d.reason)
    }

    // ---- boot loop ----

    @Test
    fun `fresh boot entry takes a strike`() {
        assertTrue(decide(nowElapsedMs = 60_000L).takeBootLoopStrike)
        assertTrue(decide(nowElapsedMs = AutoEnterCarPlayPolicy.FRESH_BOOT_LIMIT_MS - 1).takeBootLoopStrike)
    }

    @Test
    fun `boot broadcast re-sent long after boot takes no strike`() {
        // 熄火不关机的车机点火重发 BOOT_COMPLETED：照样进，但不记 strike，
        // 否则每次点火记一笔又没人清，几次后被误判 boot loop。
        val d = decide(nowElapsedMs = AutoEnterCarPlayPolicy.FRESH_BOOT_LIMIT_MS)
        assertTrue(d.enter)
        assertFalse(d.takeBootLoopStrike)
    }

    @Test
    fun `strikes at the pause threshold stop auto entry`() {
        val d = decide(bootLoopStrikes = AutoEnterCarPlayPolicy.STRIKES_BEFORE_PAUSE)
        assertFalse(d.enter)
        assertEquals(Reason.BOOT_LOOP_PAUSED, d.reason)
        assertTrue(decide(bootLoopStrikes = AutoEnterCarPlayPolicy.STRIKES_BEFORE_PAUSE - 1).enter)
    }

    @Test
    fun `crash loop replay pauses on the fourth boot`() {
        // 每轮：判定（用现有 strike）→ 进入则记一笔 → 系统在清 strike 前死掉。
        var strikes = 0
        val entered = mutableListOf<Boolean>()
        repeat(4) {
            val d = decide(bootLoopStrikes = strikes, bootCount = 10 + it)
            entered += d.enter
            if (d.enter && d.takeBootLoopStrike) strikes += 1
        }
        assertEquals(listOf(true, true, true, false), entered)
    }
}

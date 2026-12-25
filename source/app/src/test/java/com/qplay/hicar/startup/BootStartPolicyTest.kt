package com.qplay.hicar.startup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootStartPolicyTest {

    @Test
    fun `接收器启用只看统一开关`() {
        assertTrue(BootStartPolicy.receiverShouldBeEnabled(unifiedAutoEnterEnabled = true))
        assertFalse(BootStartPolicy.receiverShouldBeEnabled(unifiedAutoEnterEnabled = false))
    }

    @Test
    fun `开机拉起只有一个入口 HiCar 接收器永不自己拉界面`() {
        for (enabled in listOf(true, false)) {
            for (hiCar in listOf(true, false)) {
                assertFalse(
                    BootStartPolicy.shouldLaunchOnBoot(
                        unifiedAutoEnterEnabled = enabled,
                        lastProtocolIsHiCar = hiCar,
                    ),
                )
            }
        }
    }

    @Test
    fun `waitForCable 看档位 有线档恒等插线 无线档开机无线回连`() {
        // 有线档恒等插线。
        assertTrue(
            BootStartPolicy.waitForCable(
                phonePlugged = false, wirelessWanted = false, hicarWired = true,
            ),
        )
        // 无线档没插线：不等插线，无线回连（「插线时不再弹窗」开没开都不挡）。
        assertFalse(
            BootStartPolicy.waitForCable(
                phonePlugged = false, wirelessWanted = true, hicarWired = false,
            ),
        )
        // 无线档但已插着手机：等插线（不会再有接入广播）。
        assertTrue(
            BootStartPolicy.waitForCable(
                phonePlugged = true, wirelessWanted = true, hicarWired = false,
            ),
        )
        // 不做无线：等插线。
        assertTrue(
            BootStartPolicy.waitForCable(
                phonePlugged = false, wirelessWanted = false, hicarWired = false,
            ),
        )
    }

    @Test
    fun `wirelessWanted 按档位推导`() {
        assertTrue(BootStartPolicy.wirelessWanted(hicarWired = false))
        assertFalse(BootStartPolicy.wirelessWanted(hicarWired = true))
    }
}

package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Test

/** 0.9.0 双模自动策略：档位 × 授权状态 → 实际模式；及旧选择迁移。 */
class WiredNetworkDecisionPolicyTest {

    @Test
    fun `auto prefers TUN when vpn already authorized`() {
        val d = WiredNetworkDecisionPolicy.decide(CarPlayWiredNetworkMode.AUTO, true, false)
        assertEquals(ActualWiredNetwork.TUN, d.actual)
    }

    @Test
    fun `auto prefers TUN when hidden prepareVpn succeeded`() {
        val d = WiredNetworkDecisionPolicy.decide(CarPlayWiredNetworkMode.AUTO, false, true)
        assertEquals(ActualWiredNetwork.TUN, d.actual)
    }

    @Test
    fun `auto falls back to lwIP without authorization or privilege`() {
        // 普通安装预期路径：不弹窗、静默降级。
        val d = WiredNetworkDecisionPolicy.decide(CarPlayWiredNetworkMode.AUTO, false, false)
        assertEquals(ActualWiredNetwork.LWIP, d.actual)
    }

    @Test
    fun `manual user stack never touches VPN`() {
        for (auth in listOf(true, false)) for (hidden in listOf(true, false)) {
            val d = WiredNetworkDecisionPolicy.decide(
                CarPlayWiredNetworkMode.USER_STACK, auth, hidden,
            )
            assertEquals(ActualWiredNetwork.LWIP, d.actual)
        }
    }

    @Test
    fun `manual TUN stays TUN regardless`() {
        for (auth in listOf(true, false)) for (hidden in listOf(true, false)) {
            val d = WiredNetworkDecisionPolicy.decide(CarPlayWiredNetworkMode.TUN, auth, hidden)
            assertEquals(ActualWiredNetwork.TUN, d.actual)
        }
    }

    @Test
    fun `migration keeps stored choice and defaults new users to auto`() {
        assertEquals(CarPlayWiredNetworkMode.USER_STACK, CarPlayWiredNetworkMode.fromStorage("user_stack"))
        assertEquals(CarPlayWiredNetworkMode.TUN, CarPlayWiredNetworkMode.fromStorage("tun"))
        assertEquals(CarPlayWiredNetworkMode.AUTO, CarPlayWiredNetworkMode.fromStorage("auto"))
        assertEquals(CarPlayWiredNetworkMode.AUTO, CarPlayWiredNetworkMode.fromStorage(null))
        assertEquals(CarPlayWiredNetworkMode.AUTO, CarPlayWiredNetworkMode.fromStorage("garbage"))
    }
}

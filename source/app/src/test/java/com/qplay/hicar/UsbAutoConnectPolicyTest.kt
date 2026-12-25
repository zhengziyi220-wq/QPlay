package com.qplay.hicar

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAutoConnectPolicyTest {

    @Test
    fun `default component state falls back to manifest`() {
        // 清单里 USB 别名默认 enabled=true：没切换过（DEFAULT）就是开。
        assertTrue(
            UsbAutoConnectPolicy.componentEnabled(
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                manifestDefaultEnabled = true,
            ),
        )
        assertFalse(
            UsbAutoConnectPolicy.componentEnabled(
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                manifestDefaultEnabled = false,
            ),
        )
    }

    @Test
    fun `explicit component states win over manifest`() {
        assertTrue(
            UsbAutoConnectPolicy.componentEnabled(
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                manifestDefaultEnabled = false,
            ),
        )
        assertFalse(
            UsbAutoConnectPolicy.componentEnabled(
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                manifestDefaultEnabled = true,
            ),
        )
        assertFalse(
            UsbAutoConnectPolicy.componentEnabled(
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                manifestDefaultEnabled = true,
            ),
        )
    }

    @Test
    fun `permission grace only when enabled and attach accepted`() {
        assertEquals(
            UsbAutoConnectPolicy.PERMISSION_GRACE_MS,
            UsbAutoConnectPolicy.permissionGraceMs(enabled = true, attachAccepted = true),
        )
        assertEquals(0L, UsbAutoConnectPolicy.permissionGraceMs(enabled = false, attachAccepted = true))
        assertEquals(0L, UsbAutoConnectPolicy.permissionGraceMs(enabled = true, attachAccepted = false))
    }
}

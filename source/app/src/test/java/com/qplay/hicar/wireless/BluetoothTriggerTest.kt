package com.qplay.hicar.wireless

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothTriggerTest {

    @Test
    fun `disable writes explicit disabled not default`() {
        // 清单里接收器 enabled=true，写 DEFAULT 会回落成启用，停用等于没停。
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            BluetoothTrigger.componentState(enabled = false),
        )
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            BluetoothTrigger.componentState(enabled = true),
        )
    }

    @Test
    fun `only phone major class triggers`() {
        assertTrue(BluetoothTrigger.isPhone(BluetoothTrigger.MAJOR_PHONE))
        assertFalse(BluetoothTrigger.isPhone(0x0400))
        assertFalse(BluetoothTrigger.isPhone(null))
    }

    @Test
    fun `wireless restart policy rechecks protocol gear and wired`() {
        fun restart(
            pending: Boolean = true,
            hiCar: Boolean = true,
            wiredGear: Boolean = false,
            wiredActive: Boolean = false,
        ) = WirelessRestartPolicy.shouldRestart(pending, hiCar, wiredGear, wiredActive)
        assertTrue(restart())
        assertFalse(restart(pending = false))
        assertFalse(restart(hiCar = false))
        assertFalse(restart(wiredGear = true))
        assertFalse(restart(wiredActive = true))
    }
}

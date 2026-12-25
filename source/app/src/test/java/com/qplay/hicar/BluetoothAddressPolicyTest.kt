package com.qplay.hicar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BluetoothAddressPolicyTest {

    private fun candidate(channel: BluetoothAutoChannel, detail: String, value: String?) =
        BluetoothCandidate(channel, detail, value)

    @Test
    fun `渠道优先级 系统设置优先于属性与适配器`() {
        val resolved = BluetoothAddressPolicy.resolveAuto(
            listOf(
                candidate(BluetoothAutoChannel.SECURE_SETTING, "Settings.Secure bluetooth_address", "AA:BB:CC:DD:EE:01"),
                candidate(BluetoothAutoChannel.SYSTEM_PROPERTY, "persist.sys.bt_addr", "AA:BB:CC:DD:EE:02"),
                candidate(BluetoothAutoChannel.VENDOR_PROPERTY, "persist.zj.BTmac", "AA:BB:CC:DD:EE:03"),
                candidate(BluetoothAutoChannel.ADAPTER, "BluetoothAdapter.address", "AA:BB:CC:DD:EE:04"),
            ),
        )
        assertEquals("AA:BB:CC:DD:EE:01", resolved?.address)
        assertEquals(BluetoothAutoChannel.SECURE_SETTING, resolved?.channel)
    }

    @Test
    fun `前面的渠道读不到时逐级降级到厂商属性`() {
        val resolved = BluetoothAddressPolicy.resolveAuto(
            listOf(
                candidate(BluetoothAutoChannel.SECURE_SETTING, "Settings.Secure bluetooth_address", null),
                candidate(BluetoothAutoChannel.SYSTEM_PROPERTY, "persist.sys.bt_addr", ""),
                candidate(BluetoothAutoChannel.SYSTEM_PROPERTY, "persist.vehicle.bt.mac_addr", "not-a-mac"),
                candidate(BluetoothAutoChannel.VENDOR_PROPERTY, "persist.sys.bt.mac", null),
                candidate(BluetoothAutoChannel.VENDOR_PROPERTY, "persist.zj.BTmac", "aabbccddeeff"),
                candidate(BluetoothAutoChannel.ADAPTER, "BluetoothAdapter.address", "AA:BB:CC:DD:EE:04"),
            ),
        )
        assertEquals("AA:BB:CC:DD:EE:FF", resolved?.address)
        assertEquals(BluetoothAutoChannel.VENDOR_PROPERTY, resolved?.channel)
        assertEquals("persist.zj.BTmac", resolved?.detail)
    }

    @Test
    fun `假地址全部过滤 适配器假地址不算读到`() {
        assertNull(
            BluetoothAddressPolicy.resolveAuto(
                listOf(
                    candidate(BluetoothAutoChannel.SECURE_SETTING, "Settings.Secure bluetooth_address", "02:00:00:00:00:00"),
                    candidate(BluetoothAutoChannel.SYSTEM_PROPERTY, "persist.sys.bt_addr", "00:00:00:00:00:00"),
                    candidate(BluetoothAutoChannel.VENDOR_PROPERTY, "sys.bt.mac", "FF:FF:FF:FF:FF:FF"),
                    candidate(BluetoothAutoChannel.ADAPTER, "BluetoothAdapter.address", "02:00:00:00:00:00"),
                ),
            ),
        )
    }

    @Test
    fun `适配器真地址可用 且整理成大写冒号分隔`() {
        val resolved = BluetoothAddressPolicy.resolveAuto(
            listOf(
                candidate(BluetoothAutoChannel.ADAPTER, "BluetoothAdapter.address", "aa-bb-cc-dd-ee-05"),
            ),
        )
        assertEquals("AA:BB:CC:DD:EE:05", resolved?.address)
        assertEquals(BluetoothAutoChannel.ADAPTER, resolved?.channel)
    }

    @Test
    fun `权限异常降级等价于候选为空 不影响后续渠道`() {
        // DeviceInfo 读适配器抛 SecurityException 时把候选值置 null，这里验证 null 候选被跳过。
        val resolved = BluetoothAddressPolicy.resolveAuto(
            listOf(
                candidate(BluetoothAutoChannel.ADAPTER, "BluetoothAdapter.address", null),
            ),
        )
        assertNull(resolved)
    }

    @Test
    fun `厂商属性全表与 BluetoothHelper 清单一致且不与已知属性重复`() {
        assertEquals(
            listOf(
                "persist.sys.bt.mac",
                "persist.sys.btmac",
                "persist.vendor.bt.mac",
                "sys.bt.mac",
                "persist.sys.bluetooth.mac",
                "ro.boot.btmacaddr",
                "vendor.bt.bdaddr",
                "persist.zj.BTmac",
                "persist.zlink.carplay.mac",
                "sys.bt.bdaddr",
            ),
            BluetoothAddressPolicy.VENDOR_PROPERTY_KEYS,
        )
        assertEquals(
            emptyList<String>(),
            BluetoothAddressPolicy.VENDOR_PROPERTY_KEYS.intersect(BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.toSet()).toList(),
        )
    }

    @Test
    fun `无线系统优先有线手填优先语义不变`() {
        val wireless = BluetoothAddressPolicy.chooseForWireless("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02")
        assertEquals("AA:BB:CC:DD:EE:01", wireless.address)
        assertEquals(BluetoothSource.SYSTEM_PROPERTY, wireless.source)
        val wired = BluetoothAddressPolicy.choose("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02")
        assertEquals("AA:BB:CC:DD:EE:02", wired.address)
        assertEquals(BluetoothSource.MANUAL, wired.source)
    }
}

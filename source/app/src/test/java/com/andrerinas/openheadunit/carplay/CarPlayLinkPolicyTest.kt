package com.andrerinas.openheadunit.carplay

import com.qplay.hicar.AutoBluetoothAddress
import com.qplay.hicar.BluetoothAutoChannel
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CarPlay 有线适配（子任务 A）纯函数：transport 决策、identification 组装、
 * 身份预设、蓝牙地址选择、USB 插线路由。
 */
class CarPlayLinkPolicyTest {

    // ---------------------------------------------------------- transport

    @Test
    fun `default preference is wireless keeping old behavior`() {
        assertFalse(CarPlayLinkPreferences.DEFAULT_TRANSPORT_WIRED)
        assertEquals(
            CarPlayTransport.WIRELESS,
            CarPlayLinkPolicy.transportFor(CarPlayLinkPreferences.DEFAULT_TRANSPORT_WIRED),
        )
        assertEquals(CarPlayTransport.WIRED, CarPlayLinkPolicy.transportFor(true))
        assertEquals(CarPlayTransport.WIRELESS, CarPlayLinkPolicy.transportFor(false))
    }

    @Test
    fun `usb interface number is 3 wired and legacy 0 wireless`() {
        assertEquals(3, CarPlayLinkPolicy.usbInterfaceNumberFor(true))
        assertEquals(0, CarPlayLinkPolicy.usbInterfaceNumberFor(false))
    }

    // ----------------------------------------------------- identification

    @Test
    fun `wired identification drops wireless component and uses interface 3`() {
        val id = CarPlayLinkPolicy.buildIdentification(
            preset = CarPlayIdentityPreset.HONGQI_H5,
            wired = true,
            serialNumber = "ABC123",
            btMac = "AA:BB:CC:DD:EE:FF",
            ssid = "QPlay-CarPlay",
            vehicleStatusEnabled = false,
        )
        assertNull(id.wireless)
        assertEquals(3, id.carPlayUsbInterfaceNumber)
        assertEquals("红旗 H5", id.name)
        assertEquals("一汽红旗", id.manufacturer)
        assertEquals("HongqiH5,1", id.modelIdentifier)
        assertEquals("ABC123", id.serialNumber)
        assertFalse(id.vehicleStatusEnabled)
    }

    @Test
    fun `wireless identification keeps wireless component and interface 0`() {
        val id = CarPlayLinkPolicy.buildIdentification(
            preset = CarPlayIdentityPreset.QPLAY,
            wired = false,
            serialNumber = "ABC123",
            btMac = "AA:BB:CC:DD:EE:FF",
            ssid = "QPlay-CarPlay",
            vehicleStatusEnabled = true,
        )
        assertNotNull(id.wireless)
        assertEquals("AA:BB:CC:DD:EE:FF", id.wireless!!.bluetoothMac)
        assertEquals("QPlay-CarPlay", id.wireless!!.ssid)
        assertEquals(0, id.carPlayUsbInterfaceNumber)
        assertEquals("QPlay", id.name)
        assertEquals("QPlay", id.manufacturer)
        assertEquals("QPlay1,1", id.modelIdentifier)
        assertTrue(id.vehicleStatusEnabled)
    }

    // ------------------------------------------------------ identity preset

    @Test
    fun `default identity preset is hongqi h5 with coherent fields`() {
        assertEquals(
            CarPlayIdentityPreset.HONGQI_H5,
            CarPlayLinkPreferences.DEFAULT_IDENTITY_PRESET,
        )
        val preset = CarPlayIdentityPreset.HONGQI_H5
        assertEquals("红旗 H5", preset.identificationName)
        assertEquals("一汽红旗", preset.manufacturer)
        assertEquals("HongqiH5,1", preset.modelIdentifier)
        assertEquals("红旗 H5", preset.label)
        assertEquals("红旗 H5", preset.deviceName)
        assertTrue(preset.hostName.isNotBlank())
    }

    @Test
    fun `qplay preset preserves legacy identity values`() {
        val preset = CarPlayIdentityPreset.QPLAY
        assertEquals("QPlay", preset.identificationName)
        assertEquals("QPlay", preset.manufacturer)
        assertEquals("QPlay1,1", preset.modelIdentifier)
        assertEquals("QPlay", preset.label)
        assertEquals("QPlay", preset.hostName)
        assertEquals("QPlay", preset.deviceName)
    }

    @Test
    fun `stored preset parsing falls back to default on unknown values`() {
        assertEquals(
            CarPlayIdentityPreset.HONGQI_H5,
            CarPlayIdentityPreset.fromStored("hongqi_h5"),
        )
        assertEquals(CarPlayIdentityPreset.QPLAY, CarPlayIdentityPreset.fromStored("qplay"))
        assertEquals(CarPlayIdentityPreset.QPLAY, CarPlayIdentityPreset.fromStored(" QPLAY "))
        assertEquals(
            CarPlayIdentityPreset.HONGQI_H5,
            CarPlayIdentityPreset.fromStored(null),
        )
        assertEquals(
            CarPlayIdentityPreset.HONGQI_H5,
            CarPlayIdentityPreset.fromStored(""),
        )
        assertEquals(
            CarPlayIdentityPreset.HONGQI_H5,
            CarPlayIdentityPreset.fromStored("unknown_car"),
        )
    }

    @Test
    fun `preset stored values round trip`() {
        CarPlayIdentityPreset.entries.forEach { preset ->
            assertEquals(preset, CarPlayIdentityPreset.fromStored(preset.storedValue))
        }
    }

    // --------------------------------------------------------- bt mac choice

    private fun auto(address: String) = AutoBluetoothAddress(
        address = address,
        channel = BluetoothAutoChannel.SECURE_SETTING,
        detail = "Settings.Secure bluetooth_address",
    )

    @Test
    fun `auto channel real address wins and refreshes legacy fake stored value`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:FF"),
            manual = "11:22:33:44:55:66",
            stored = "02:00:00:00:00:02",
        )
        assertEquals("AA:BB:CC:DD:EE:FF", choice.address)
        assertEquals(CarPlayBtMacSource.AUTO, choice.source)
        assertTrue(choice.detail.contains("SECURE_SETTING"))
        assertTrue(choice.needsPersist)
    }

    @Test
    fun `manual address used when auto channel finds nothing`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = null,
            manual = "11:22:33:44:55:66",
            stored = "02:00:00:00:00:02",
        )
        assertEquals("11:22:33:44:55:66", choice.address)
        assertEquals(CarPlayBtMacSource.MANUAL, choice.source)
        assertTrue(choice.needsPersist)
    }

    @Test
    fun `stored real address kept for stability when nothing else readable`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = null,
            manual = null,
            stored = "aa:bb:cc:dd:ee:ff",
        )
        assertEquals("AA:BB:CC:DD:EE:FF", choice.address)
        assertEquals(CarPlayBtMacSource.STORED, choice.source)
        assertFalse(choice.needsPersist)
    }

    @Test
    fun `legacy fake stored address is discarded and falls back to fake placeholder`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = null,
            manual = null,
            stored = "02:00:00:00:00:02",
        )
        assertEquals(CarPlayLinkPolicy.FALLBACK_BT_MAC, choice.address)
        assertEquals(CarPlayBtMacSource.FALLBACK_FAKE, choice.source)
        // 已是假地址占位，不必重复写 prefs；来源标注必须说清是回退。
        assertFalse(choice.needsPersist)
        assertTrue(choice.detail.contains("回退假地址"))
    }

    @Test
    fun `empty stored value falls back and asks to persist placeholder`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(auto = null, manual = null, stored = null)
        assertEquals(CarPlayLinkPolicy.FALLBACK_BT_MAC, choice.address)
        assertEquals(CarPlayBtMacSource.FALLBACK_FAKE, choice.source)
        assertTrue(choice.needsPersist)
    }

    @Test
    fun `fake values from auto or manual channels are rejected`() {
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("02:00:00:00:00:00"),
            manual = "02:00:00:00:00:02",
            stored = "AA:BB:CC:DD:EE:FF",
        )
        assertEquals("AA:BB:CC:DD:EE:FF", choice.address)
        assertEquals(CarPlayBtMacSource.STORED, choice.source)
    }

    @Test
    fun `same auto address as stored only upgrades source tag`() {
        // 地址不变；旧存量无来源标记时落一次标记，堵住后续低渠道漂移。
        val choice = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:FF"),
            manual = null,
            stored = "AA:BB:CC:DD:EE:FF",
        )
        assertEquals(CarPlayBtMacSource.AUTO, choice.source)
        assertEquals("AA:BB:CC:DD:EE:FF", choice.address)
        assertTrue(choice.needsPersist)
        assertEquals("AUTO:SECURE_SETTING", choice.persistSource)
        // 标记已是同渠道时不再重复落盘。
        val settled = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:FF"),
            manual = null,
            stored = "AA:BB:CC:DD:EE:FF",
            storedSource = "AUTO:SECURE_SETTING",
        )
        assertFalse(settled.needsPersist)
    }

    @Test
    fun `bt mac does not flip flop when auto channel comes and goes`() {
        // 第 1 轮：系统设置渠道读到 A，落盘并标源。
        val first = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:01"), manual = "11:22:33:44:55:66", stored = null,
        )
        assertEquals("AA:BB:CC:DD:EE:01", first.address)
        // 第 2 轮：高渠道读不到，只剩适配器给 B + 手填 M —— 都不许覆盖 A。
        val adapterOnly = AutoBluetoothAddress(
            address = "AA:BB:CC:DD:EE:02",
            channel = com.qplay.hicar.BluetoothAutoChannel.ADAPTER,
            detail = "BluetoothAdapter",
        )
        val second = CarPlayLinkPolicy.chooseBtMac(
            auto = adapterOnly, manual = "11:22:33:44:55:66",
            stored = first.address, storedSource = first.persistSource,
        )
        assertEquals("AA:BB:CC:DD:EE:01", second.address)
        assertFalse(second.needsPersist)
        // 第 3 轮：自动全读不到，手填仍不许把身份切到 M。
        val third = CarPlayLinkPolicy.chooseBtMac(
            auto = null, manual = "11:22:33:44:55:66",
            stored = first.address, storedSource = first.persistSource,
        )
        assertEquals("AA:BB:CC:DD:EE:01", third.address)
        // 第 4 轮：高渠道回来仍是 A，稳定。
        val fourth = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:01"), manual = null,
            stored = first.address, storedSource = first.persistSource,
        )
        assertEquals("AA:BB:CC:DD:EE:01", fourth.address)
        assertFalse(fourth.needsPersist)
    }

    @Test
    fun `higher trust channel corrects stored and manual yields to auto`() {
        // 存量来自适配器，系统设置渠道给出不同地址：更高可信，纠正。
        val corrected = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:09"), manual = null,
            stored = "AA:BB:CC:DD:EE:02", storedSource = "AUTO:ADAPTER",
        )
        assertEquals("AA:BB:CC:DD:EE:09", corrected.address)
        assertTrue(corrected.needsPersist)
        // 存量来自手填，自动真实地址出现即换；换完手填不再覆盖。
        val fromManual = CarPlayLinkPolicy.chooseBtMac(
            auto = auto("AA:BB:CC:DD:EE:09"), manual = "11:22:33:44:55:66",
            stored = "11:22:33:44:55:66", storedSource = "MANUAL",
        )
        assertEquals("AA:BB:CC:DD:EE:09", fromManual.address)
        // 无自动时手填改动生效（存量本就来自手填）。
        val manualEdit = CarPlayLinkPolicy.chooseBtMac(
            auto = null, manual = "11:22:33:44:55:77",
            stored = "11:22:33:44:55:66", storedSource = "MANUAL",
        )
        assertEquals("11:22:33:44:55:77", manualEdit.address)
        // 旧存量无标记：适配器漂移不换，属性级渠道才纠正。
        val adapterDrift = CarPlayLinkPolicy.chooseBtMac(
            auto = AutoBluetoothAddress(
                "AA:BB:CC:DD:EE:02", com.qplay.hicar.BluetoothAutoChannel.ADAPTER, "adapter",
            ),
            manual = null, stored = "AA:BB:CC:DD:EE:01", storedSource = null,
        )
        assertEquals("AA:BB:CC:DD:EE:01", adapterDrift.address)
    }

    @Test
    fun `isFakeBtMac recognizes legacy placeholders and garbage`() {
        assertTrue(CarPlayLinkPolicy.isFakeBtMac("02:00:00:00:00:02"))
        assertTrue(CarPlayLinkPolicy.isFakeBtMac("02:00:00:00:00:00"))
        assertTrue(CarPlayLinkPolicy.isFakeBtMac(null))
        assertTrue(CarPlayLinkPolicy.isFakeBtMac("not-a-mac"))
        assertFalse(CarPlayLinkPolicy.isFakeBtMac("AA:BB:CC:DD:EE:FF"))
    }

    // ------------------------------------------------------------ usb route

    @Test
    fun `apple device routes to carplay only in carplay wired mode`() {
        val apple = 0x05AC
        assertTrue(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(
                vendorId = apple,
                isCarPlayMode = true,
                transportWired = true,
                hiCarTabSelected = false,
            ),
        )
        // 无线档插线不拉起有线流程。
        assertFalse(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(apple, true, false, false),
        )
        // CarLink 等其他模式不抢。
        assertFalse(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(apple, false, true, false),
        )
        // HiCar Tab 优先（既有分流口径）。
        assertFalse(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(apple, true, true, true),
        )
        // 非 Apple 设备（安卓手机/U 盘）不进 CarPlay。
        assertFalse(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(0x18D1, true, true, false),
        )
        assertFalse(
            CarPlayLinkPolicy.shouldRouteUsbAttachToCarPlay(0x2717, true, true, false),
        )
    }

    @Test
    fun `usb permission skip mirrors carplay wired routing`() {
        assertTrue(
            CarPlayLinkPolicy.shouldSkipUsbPermissionRequest(0x05AC, true, true, false),
        )
        assertFalse(
            CarPlayLinkPolicy.shouldSkipUsbPermissionRequest(0x05AC, true, false, false),
        )
        assertFalse(
            CarPlayLinkPolicy.shouldSkipUsbPermissionRequest(0x05AC, false, true, false),
        )
        assertFalse(
            CarPlayLinkPolicy.shouldSkipUsbPermissionRequest(0x2717, true, true, false),
        )
    }
}

package com.qplay.app

import com.qplay.app.UsbArbitrationPolicy.AttachAction
import com.qplay.app.UsbArbitrationPolicy.DeviceKind
import com.qplay.app.UsbArbitrationPolicy.LinkRestart
import com.qplay.app.UsbArbitrationPolicy.PermissionAction
import com.qplay.app.UsbArbitrationPolicy.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbArbitrationPolicyTest {

    // ---- 设备分类 ----

    @Test
    fun `vendor ids classify apple huawei honor aoa`() {
        assertEquals(DeviceKind.APPLE, UsbArbitrationPolicy.classifyDevice(0x05AC, 0, listOf(255)))
        assertEquals(DeviceKind.HUAWEI_PHONE, UsbArbitrationPolicy.classifyDevice(0x12D1, 0, listOf(6)))
        assertEquals(DeviceKind.HUAWEI_PHONE, UsbArbitrationPolicy.classifyDevice(0x339B, 0, listOf(6)))
        assertEquals(DeviceKind.AOA_ACCESSORY, UsbArbitrationPolicy.classifyDevice(0x18D1, 0, listOf(255)))
    }

    @Test
    fun `usb flash drive is mass storage and never a phone`() {
        // 典型 U 盘：deviceClass=8，或复合但接口只有大容量存储。
        assertEquals(DeviceKind.MASS_STORAGE, UsbArbitrationPolicy.classifyDevice(0x0781, 8, listOf(8)))
        assertEquals(DeviceKind.MASS_STORAGE, UsbArbitrationPolicy.classifyDevice(0x0781, 0, listOf(8)))
        // 带厂商类接口的 U 盘（加密盘等）没有 MTP，仍按存储算。
        assertEquals(DeviceKind.MASS_STORAGE, UsbArbitrationPolicy.classifyDevice(0x0781, 0, listOf(8, 255)))
    }

    @Test
    fun `android phone composite is phone like`() {
        // MTP(6) + ADB 厂商类(255)：小米/OPPO/vivo 插线常见形态。
        assertEquals(DeviceKind.PHONE_LIKE, UsbArbitrationPolicy.classifyDevice(0x2717, 0, listOf(6, 255)))
        // 只有 ADB / 只有 CDC 网卡也算手机。
        assertEquals(DeviceKind.PHONE_LIKE, UsbArbitrationPolicy.classifyDevice(0x22D9, 0, listOf(255)))
        assertEquals(DeviceKind.PHONE_LIKE, UsbArbitrationPolicy.classifyDevice(0x2A70, 0, listOf(2, 10)))
        // MTP + 存储复合按手机算。
        assertEquals(DeviceKind.PHONE_LIKE, UsbArbitrationPolicy.classifyDevice(0x2717, 0, listOf(6, 8)))
    }

    @Test
    fun `peripherals are other`() {
        assertEquals(DeviceKind.OTHER, UsbArbitrationPolicy.classifyDevice(0x046D, 0, listOf(3))) // 键盘 HID
        assertEquals(DeviceKind.OTHER, UsbArbitrationPolicy.classifyDevice(0x0BDA, 0, listOf(1, 3))) // 声卡
        assertEquals(DeviceKind.OTHER, UsbArbitrationPolicy.classifyDevice(0x1A40, 9, listOf(9))) // 集线器
        assertEquals(DeviceKind.OTHER, UsbArbitrationPolicy.classifyDevice(0x1234, 0, emptyList()))
    }

    // ---- 插线跳页四条件 ----

    private fun attach(
        protocol: Protocol = Protocol.HICAR,
        gearWired: Boolean = true,
        kind: DeviceKind = DeviceKind.HUAWEI_PHONE,
        ignored: Boolean = false,
        wirelessProjecting: Boolean = false,
        wirelessActive: Boolean = false,
        wirelessConnecting: Boolean = false,
        wirelessStopping: Boolean = false,
    ) = UsbArbitrationPolicy.decideAttach(
        protocol, gearWired, kind, ignored, wirelessProjecting, wirelessActive, wirelessConnecting,
        wirelessStopping,
    )

    @Test
    fun `hicar wired gear plus huawei phone opens hicar`() {
        val d = attach()
        assertEquals(AttachAction.OPEN_HICAR, d.action)
        assertFalse(d.yieldWirelessToWired)
    }

    @Test
    fun `flash drive never opens hicar page`() {
        assertEquals(AttachAction.STAY_HOME, attach(kind = DeviceKind.MASS_STORAGE).action)
        assertEquals(AttachAction.STAY_HOME, attach(kind = DeviceKind.OTHER).action)
        assertEquals(AttachAction.STAY_HOME, attach(kind = DeviceKind.PHONE_LIKE).action)
        assertEquals(AttachAction.STAY_HOME, attach(kind = DeviceKind.APPLE).action)
    }

    @Test
    fun `hicar wireless gear plug does not jump`() {
        assertEquals(AttachAction.STAY_HOME, attach(gearWired = false).action)
    }

    @Test
    fun `wireless projecting is never stolen by plug`() {
        val d = attach(wirelessProjecting = true, wirelessActive = true)
        assertEquals(AttachAction.STAY_HOME, d.action)
        assertFalse(d.yieldWirelessToWired)
    }

    @Test
    fun `wireless connecting plug does not double run`() {
        val d = attach(wirelessConnecting = true, wirelessActive = true)
        assertEquals(AttachAction.STAY_HOME, d.action)
        assertFalse(d.yieldWirelessToWired)
        // 被挡要记待办：无线结束自动续有线（手机已插着，没有第二次接入广播）。
        assertTrue(d.pendingWiredAfterWireless)
    }

    @Test
    fun `wireless stopping plug does not double run and notes pending`() {
        // STOPPING 时无线还在收尾拆热点/蓝牙/解码器：插线起有线就是双跑。
        // 与 CONNECTING 同口径记待办，无线真正结束后续有线。
        val d = attach(wirelessStopping = true, wirelessActive = true)
        assertEquals(AttachAction.STAY_HOME, d.action)
        assertFalse(d.yieldWirelessToWired)
        assertTrue(d.pendingWiredAfterWireless)
        // 无线档 STOPPING 插线不记待办。
        assertFalse(attach(gearWired = false, wirelessStopping = true).pendingWiredAfterWireless)
    }

    @Test
    fun `pending wired only for connecting not projecting or wireless gear`() {
        assertFalse(attach(wirelessProjecting = true, wirelessActive = true).pendingWiredAfterWireless)
        assertFalse(attach(gearWired = false, wirelessConnecting = true).pendingWiredAfterWireless)
        assertFalse(attach().pendingWiredAfterWireless)
    }

    @Test
    fun `resume pending wired rechecks protocol gear plug and busy`() {
        fun resume(
            protocol: Protocol = Protocol.HICAR,
            wired: Boolean = true,
            plugged: Boolean = true,
            busy: Boolean = false,
            active: Boolean = false,
            restartPending: Boolean = false,
        ) = UsbArbitrationPolicy.shouldResumePendingWired(
            protocol, wired, plugged, busy, active, restartPending,
        )
        assertTrue(resume())
        assertFalse(resume(protocol = Protocol.CARPLAY))
        assertFalse(resume(wired = false))
        assertFalse(resume(plugged = false))
        assertFalse(resume(busy = true))
        assertFalse(resume(active = true))
        // 插线后切频段要无线重连：更新的明确意图，续有线不许抢先挡重连。
        assertFalse(resume(restartPending = true))
    }

    @Test
    fun `hicar auto dial only in hicar wireless gear`() {
        assertTrue(UsbArbitrationPolicy.hiCarAutoDialAllowed(Protocol.HICAR, hicarWired = false))
        assertFalse(UsbArbitrationPolicy.hiCarAutoDialAllowed(Protocol.HICAR, hicarWired = true))
        for (p in listOf(Protocol.CARLINK, Protocol.CARLIFE, Protocol.CARPLAY)) {
            assertFalse(p.name, UsbArbitrationPolicy.hiCarAutoDialAllowed(p, hicarWired = false))
            assertFalse(p.name, UsbArbitrationPolicy.hiCarAutoDialAllowed(p, hicarWired = true))
        }
    }

    @Test
    fun `resume wired after checks protocol gear stop reason`() {
        fun resume(
            protocol: Protocol = Protocol.HICAR,
            wired: Boolean = true,
            reason: String? = null,
            active: Boolean = false,
        ) = UsbArbitrationPolicy.shouldResumeWiredAfter(protocol, wired, reason, active)
        assertTrue(resume())
        assertTrue(resume(reason = "RESTART"))
        assertFalse(resume(protocol = Protocol.CARPLAY))
        assertFalse(resume(protocol = Protocol.CARLINK))
        assertFalse(resume(wired = false))
        assertFalse(resume(reason = "USER"))
        assertFalse(resume(reason = "YIELD"))
        assertFalse(resume(reason = "AUTO_OFF"))
        assertFalse(resume(reason = "SERVICE_GONE"))
        assertFalse(resume(active = true))
    }

    @Test
    fun `wireless waiting yields to wired plug`() {
        val d = attach(wirelessActive = true)
        assertEquals(AttachAction.OPEN_HICAR, d.action)
        assertTrue(d.yieldWirelessToWired)
    }

    @Test
    fun `ignored device never jumps`() {
        assertEquals(AttachAction.IGNORED, attach(ignored = true).action)
    }

    @Test
    fun `carplay wired gear plus apple opens carplay only`() {
        assertEquals(
            AttachAction.OPEN_CARPLAY,
            attach(protocol = Protocol.CARPLAY, kind = DeviceKind.APPLE).action,
        )
        assertEquals(
            AttachAction.STAY_HOME,
            attach(protocol = Protocol.CARPLAY, kind = DeviceKind.APPLE, gearWired = false).action,
        )
        assertEquals(
            AttachAction.STAY_HOME,
            attach(protocol = Protocol.CARPLAY, kind = DeviceKind.HUAWEI_PHONE).action,
        )
    }

    @Test
    fun `carlink and carlife stay home on plug`() {
        for (p in listOf(Protocol.CARLINK, Protocol.CARLIFE)) {
            assertEquals(AttachAction.STAY_HOME, attach(protocol = p, kind = DeviceKind.PHONE_LIKE).action)
            assertEquals(AttachAction.STAY_HOME, attach(protocol = p, kind = DeviceKind.AOA_ACCESSORY).action)
        }
    }

    // ---- 授权弹窗门控 ----

    private fun permission(
        protocol: Protocol = Protocol.CARLINK,
        gearWired: Boolean = true,
        kind: DeviceKind = DeviceKind.PHONE_LIKE,
        ignored: Boolean = false,
        hasPermission: Boolean = false,
    ) = UsbArbitrationPolicy.decidePermissionRequest(
        protocol, gearWired, kind, ignored, hasPermission,
    )

    @Test
    fun `only carlink wired gear requests permission from monitor`() {
        assertEquals(PermissionAction.REQUEST, permission())
        assertEquals(PermissionAction.REQUEST, permission(kind = DeviceKind.AOA_ACCESSORY))
        assertEquals(PermissionAction.REQUEST, permission(kind = DeviceKind.HUAWEI_PHONE))
        // 无线档插线不弹。
        assertEquals(PermissionAction.NOT_NEEDED, permission(gearWired = false))
    }

    @Test
    fun `hicar carlife carplay manage their own permission no double dialog`() {
        for (p in listOf(Protocol.HICAR, Protocol.CARLIFE, Protocol.CARPLAY)) {
            assertEquals(p.name, PermissionAction.OWNER_MANAGES, permission(protocol = p))
            assertEquals(p.name, PermissionAction.OWNER_MANAGES, permission(protocol = p, gearWired = false))
        }
    }

    @Test
    fun `flash drive ignored and already granted never prompt`() {
        assertEquals(PermissionAction.NOT_NEEDED, permission(kind = DeviceKind.MASS_STORAGE))
        assertEquals(PermissionAction.NOT_NEEDED, permission(kind = DeviceKind.OTHER))
        assertEquals(PermissionAction.NOT_NEEDED, permission(ignored = true))
        assertEquals(PermissionAction.NOT_NEEDED, permission(hasPermission = true))
    }

    // ---- 协议切换互斥 ----

    @Test
    fun `switching protocol stops all others`() {
        assertEquals(
            setOf(Protocol.CARLIFE, Protocol.CARPLAY, Protocol.HICAR),
            UsbArbitrationPolicy.protocolsToStop(Protocol.CARLINK),
        )
        assertEquals(
            setOf(Protocol.CARLINK, Protocol.CARLIFE, Protocol.CARPLAY),
            UsbArbitrationPolicy.protocolsToStop(Protocol.HICAR),
        )
        for (target in Protocol.entries) {
            assertFalse(target in UsbArbitrationPolicy.protocolsToStop(target))
            assertEquals(3, UsbArbitrationPolicy.protocolsToStop(target).size)
        }
    }

    @Test
    fun `transport toggle only switches iccoa channel in carlink`() {
        assertTrue(UsbArbitrationPolicy.shouldSwitchIccoaChannel(Protocol.CARLINK))
        assertFalse(UsbArbitrationPolicy.shouldSwitchIccoaChannel(Protocol.CARLIFE))
        assertFalse(UsbArbitrationPolicy.shouldSwitchIccoaChannel(Protocol.CARPLAY))
        assertFalse(UsbArbitrationPolicy.shouldSwitchIccoaChannel(Protocol.HICAR))
    }

    // ---- CarLink 起链状态机 ----

    @Test
    fun `link restart decision covers started state machine`() {
        assertEquals(LinkRestart.START_FRESH, UsbArbitrationPolicy.decideLinkRestart(false, "Idle"))
        assertEquals(LinkRestart.START_FRESH, UsbArbitrationPolicy.decideLinkRestart(false, null))
        // disconnectSession 后 started 不清、phase=Disconnected：必须恢复，不能当在跑。
        assertEquals(LinkRestart.RESUME, UsbArbitrationPolicy.decideLinkRestart(true, "Disconnected"))
        assertEquals(LinkRestart.RESUME, UsbArbitrationPolicy.decideLinkRestart(true, "Idle"))
        assertEquals(LinkRestart.ALREADY_RUNNING, UsbArbitrationPolicy.decideLinkRestart(true, "Advertising"))
        assertEquals(LinkRestart.ALREADY_RUNNING, UsbArbitrationPolicy.decideLinkRestart(true, "AwaitingUsb"))
        assertEquals(LinkRestart.ALREADY_RUNNING, UsbArbitrationPolicy.decideLinkRestart(true, "Connected"))
    }

    @Test
    fun `carlink wired gear does not need bluetooth permission`() {
        assertFalse(UsbArbitrationPolicy.carLinkNeedsBluetoothPermission(gearWired = true))
        assertTrue(UsbArbitrationPolicy.carLinkNeedsBluetoothPermission(gearWired = false))
    }

    // ---- 开机进上次协议 ----

    @Test
    fun `last protocol prefers hicar tab over stored mode`() {
        assertEquals(Protocol.HICAR, UsbArbitrationPolicy.lastProtocol(true, "CARLINK"))
        assertEquals(Protocol.HICAR, UsbArbitrationPolicy.lastProtocol(true, "CARPLAY"))
        assertEquals(Protocol.CARPLAY, UsbArbitrationPolicy.lastProtocol(false, "CARPLAY"))
        assertEquals(Protocol.CARLIFE, UsbArbitrationPolicy.lastProtocol(false, "CARLIFE"))
        assertEquals(Protocol.CARLINK, UsbArbitrationPolicy.lastProtocol(false, "CARLINK"))
        assertEquals(Protocol.CARLINK, UsbArbitrationPolicy.lastProtocol(false, null))
        assertEquals(Protocol.CARLINK, UsbArbitrationPolicy.lastProtocol(false, "bogus"))
    }

    @Test
    fun `boot enter decision gates`() {
        fun decide(
            enabled: Boolean = true,
            action: String? = "android.intent.action.BOOT_COMPLETED",
            userUnlocked: Boolean = true,
            strikes: Int = 0,
            now: Long = 60_000L,
            lastElapsed: Long? = null,
        ) = UsbArbitrationPolicy.decideBootEnter(
            enabled, action, userUnlocked, strikes, now, 7, lastElapsed, 7,
        )
        assertTrue(decide().enter)
        assertTrue(decide().takeBootLoopStrike)
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.DISABLED,
            decide(enabled = false).reason,
        )
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.NOT_BOOT_OR_ACC,
            decide(action = "android.intent.action.SCREEN_ON").reason,
        )
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.LOCKED,
            decide(userUnlocked = false).reason,
        )
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.BOOT_LOOP_PAUSED,
            decide(strikes = 3).reason,
        )
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.DUPLICATE,
            decide(now = 65_000L, lastElapsed = 60_000L).reason,
        )
        // ACC 点火进但不记 strike。
        val acc = decide(action = "com.fyt.boot.ACCON", now = 3_600_000L)
        assertTrue(acc.enter)
        assertFalse(acc.takeBootLoopStrike)
        // 长熄屏亮屏（休眠唤醒）等同 ACC：SCREEN_ON 本身不在广播表里，
        // 靠 hibernateWake 标记放行，同样不记 strike；不标记则不进。
        val wake = UsbArbitrationPolicy.decideBootEnter(
            enabled = true, action = "android.intent.action.SCREEN_ON",
            userUnlocked = true, bootLoopStrikes = 0, nowElapsedMs = 3_600_000L,
            bootCount = 7, lastLaunchElapsedMs = null, lastLaunchBootCount = 7,
            hibernateWake = true,
        )
        assertTrue(wake.enter)
        assertFalse(wake.takeBootLoopStrike)
        // 休眠唤醒也过 boot-loop/防重复/开关闸门，不绕。
        assertEquals(
            UsbArbitrationPolicy.BootEnterReason.BOOT_LOOP_PAUSED,
            UsbArbitrationPolicy.decideBootEnter(
                enabled = true, action = "android.intent.action.SCREEN_ON",
                userUnlocked = true, bootLoopStrikes = 3, nowElapsedMs = 3_600_000L,
                bootCount = 7, lastLaunchElapsedMs = null, lastLaunchBootCount = 7,
                hibernateWake = true,
            ).reason,
        )
    }

    // ---- 开机自启合并迁移 v2：只认显式写过 ----

    private fun migrate(
        version: Int = 0,
        current: Boolean = false,
        autoStart: Boolean? = null,
        unified: Boolean? = null,
        hiCar: Boolean = false,
        evidence: Boolean = false,
    ) = UsbArbitrationPolicy.migratedBootEnabled(
        version, current, autoStart, unified, hiCar, evidence,
    )

    @Test
    fun `boot migration untouched user stays off`() {
        // 从没碰过：三项皆无显式值，默认关（v1 把这类人全员迁成开）。
        assertFalse(migrate())
    }

    @Test
    fun `boot migration explicit legacy on stays on`() {
        assertTrue(migrate(autoStart = true))
        assertTrue(migrate(unified = true))
        assertTrue(migrate(hiCar = true))
        // 显式关就是关，哪怕另一项没碰过。
        assertFalse(migrate(autoStart = false))
        assertFalse(migrate(autoStart = false, unified = false))
        // 任一显式开过就开（通用关着但直进 CarPlay 开着）。
        assertTrue(migrate(autoStart = false, unified = true))
    }

    @Test
    fun `boot migration v1 mis-migrated user is corrected off`() {
        // 已被 v1 误迁：统一值是开，但普通 prefs 里从没写过通用旧键。
        // 取舍承认：v1 前只开过「开机直进 CarPlay」或只启用过 HiCar 开机
        // 接收器、没保存过自动启动页也没留下旧痕迹的人，与从没碰过开关的人
        // 数据上一模一样（v1 把统一 key/接收器状态都重写过），这里期望为关
        // 就是会误关他们——靠更新说明提醒手动重开，不靠数据区分。
        assertFalse(migrate(version = 1, current = true, autoStart = null, unified = true, hiCar = true))
        // v1 迁成关的保持关。
        assertFalse(migrate(version = 1, current = false, autoStart = null))
    }

    @Test
    fun `boot migration v1 legacy evidence keeps true user on`() {
        // 有 v1 没污染过的旧痕迹（静默连接显式开 / v1 前开机记录）：真开过
        // 开机自启，纠正时不误关，哪怕通用旧键从没写过。
        assertTrue(migrate(version = 1, current = true, autoStart = null, evidence = true))
        // 痕迹只保开、不复活：v1 期间已拨关的保持关。
        assertFalse(migrate(version = 1, current = false, autoStart = null, evidence = true))
        // 跳过 v1 的 v0 用户有痕迹也算显式开过。
        assertTrue(migrate(evidence = true))
    }

    @Test
    fun `boot migration v1 explicit user keeps current value`() {
        // 迁移前显式开过通用旧键 / 迁移后拨过统一开关（会同步写通用旧键）：保持开。
        assertTrue(migrate(version = 1, current = true, autoStart = true))
        // 通用显式关、但直进 CarPlay 开着迁成开的：保持开，不误纠正。
        assertTrue(migrate(version = 1, current = true, autoStart = false))
        // 迁移后拨关的：保持关。
        assertFalse(migrate(version = 1, current = false, autoStart = false))
    }

    @Test
    fun `boot migration current version keeps value`() {
        assertTrue(migrate(version = 2, current = true))
        assertFalse(migrate(version = 2, current = false, autoStart = true))
    }
}

package com.qplay.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 档位门不变式（0.12.0 审计 #1）：无线档与 HiCar Tab 下 USB 检测绝不开，
 * 拔线收尾与档位一致、paused 不残留（清残留的动作在 IccoaManager，这里钉去向）。
 */
public class UsbTransportGatePolicyTest {

    @Test
    public void wiredAndNotHiCarTabEnables() {
        assertEquals(UsbTransportGatePolicy.Decision.ENABLE,
                UsbTransportGatePolicy.decide(true, false, false));
    }

    @Test
    public void wirelessNeverEnables() {
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_WIRELESS,
                UsbTransportGatePolicy.decide(false, false, false));
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_WIRELESS,
                UsbTransportGatePolicy.decide(false, true, false));
    }

    @Test
    public void hiCarTabWinsOverWiredPreference() {
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_HICAR_TAB,
                UsbTransportGatePolicy.decide(true, false, true));
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_HICAR_TAB,
                UsbTransportGatePolicy.decide(false, false, true));
    }

    @Test
    public void brokenUsbioFallsBackToWirelessSemantics() {
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_USBIO_BROKEN,
                UsbTransportGatePolicy.decide(true, true, false));
    }

    @Test
    public void unplugInWiredAwaitsReplug() {
        assertEquals(UsbTransportGatePolicy.UnplugAction.AWAIT_REPLUG,
                UsbTransportGatePolicy.afterUsbUnplug(true, false, false));
    }

    @Test
    public void unplugInWirelessResumesAdvertising() {
        assertEquals(UsbTransportGatePolicy.UnplugAction.RESUME_WIRELESS,
                UsbTransportGatePolicy.afterUsbUnplug(false, false, false));
        // libusbio 坏掉的有线偏好在广播侧本就按无线运行，拔线后同样恢复广播。
        assertEquals(UsbTransportGatePolicy.UnplugAction.RESUME_WIRELESS,
                UsbTransportGatePolicy.afterUsbUnplug(true, true, false));
    }

    @Test
    public void notCarLinkProtocolNeverEnables() {
        // 切 CarPlay/CarLife 后异步 init/AOA 回调不许开 AOA 抢 USB。
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_NOT_CARLINK,
                UsbTransportGatePolicy.decide(true, false, false, false, false));
    }

    @Test
    public void pausedNeverEnables() {
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_PAUSED,
                UsbTransportGatePolicy.decide(true, false, false, true, true));
        assertEquals(UsbTransportGatePolicy.Decision.DISABLE_PAUSED,
                UsbTransportGatePolicy.decide(false, false, false, true, true));
    }

    @Test
    public void carLinkProtocolReadsRawModeName() {
        assertEquals(true, UsbTransportGatePolicy.isCarLinkProtocol(false, "CARLINK"));
        assertEquals(true, UsbTransportGatePolicy.isCarLinkProtocol(false, null));
        assertEquals(false, UsbTransportGatePolicy.isCarLinkProtocol(false, "CARPLAY"));
        // 存量 CARLIFE 是真切走过，不能回落成 CarLink。
        assertEquals(false, UsbTransportGatePolicy.isCarLinkProtocol(false, "CARLIFE"));
        assertEquals(false, UsbTransportGatePolicy.isCarLinkProtocol(true, "CARLINK"));
    }

    @Test
    public void unplugAfterProtocolSwitchStaysStopped() {
        assertEquals(UsbTransportGatePolicy.UnplugAction.STAY_STOPPED,
                UsbTransportGatePolicy.afterUsbUnplug(true, false, false, false));
        assertEquals(UsbTransportGatePolicy.UnplugAction.STAY_STOPPED,
                UsbTransportGatePolicy.afterUsbUnplug(false, false, false, false));
    }

    @Test
    public void unplugInHiCarTabStaysStopped() {
        assertEquals(UsbTransportGatePolicy.UnplugAction.STAY_STOPPED,
                UsbTransportGatePolicy.afterUsbUnplug(true, false, true));
    }
}

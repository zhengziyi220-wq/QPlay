package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayHevcPolicyTest {
    private fun hw(name: String = "c2.qti.hevc.decoder", size: Boolean = true) =
        HevcDecoderDescriptor(name, isSoftware = false, supportsRequestedSize = size)

    private fun sw(name: String = "c2.android.hevc.decoder", size: Boolean = true) =
        HevcDecoderDescriptor(name, isSoftware = true, supportsRequestedSize = size)

    @Test fun hardwareDecoderEnablesHevcByDefault() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            probe = HevcDecoderProbe(listOf(hw(), sw())),
        )
        assertTrue(decision.enabled)
        assertTrue(decision.hardwareAvailable)
        assertTrue(decision.softwareAvailable)
        assertFalse(decision.softwareOnly)
        assertEquals(CarPlayHevcReason.HARDWARE, decision.reason)
    }

    @Test fun softwareOnlyDecoderStillEnablesButIsFlagged() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            probe = HevcDecoderProbe(listOf(sw())),
        )
        assertTrue(decision.enabled)
        assertFalse(decision.hardwareAvailable)
        assertTrue(decision.softwareOnly)
        assertEquals(CarPlayHevcReason.SOFTWARE_ONLY, decision.reason)
    }

    @Test fun noDecoderAutoDisables() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            probe = HevcDecoderProbe(emptyList()),
        )
        assertFalse(decision.enabled)
        assertEquals(CarPlayHevcReason.NO_DECODER, decision.reason)
    }

    @Test fun userDisabledWinsOverHardware() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = false,
            probe = HevcDecoderProbe(listOf(hw())),
        )
        assertFalse(decision.enabled)
        // 能力仍如实上报，设置 UI 可以显示「本机支持但已关闭」。
        assertTrue(decision.hardwareAvailable)
        assertEquals(CarPlayHevcReason.USER_DISABLED, decision.reason)
    }

    @Test fun decoderThatCannotDecodeDisplaySizeDoesNotCount() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            probe = HevcDecoderProbe(listOf(hw(size = false))),
        )
        assertFalse(decision.enabled)
        assertEquals(CarPlayHevcReason.NO_DECODER, decision.reason)
    }

    @Test fun undersizedHardwareFallsBackToSoftware() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            probe = HevcDecoderProbe(listOf(hw(size = false), sw())),
        )
        assertTrue(decision.enabled)
        assertEquals(CarPlayHevcReason.SOFTWARE_ONLY, decision.reason)
    }

    @Test fun probeDedupesAndDropsBlankNames() {
        val probe = HevcDecoderProbe(listOf(hw(), hw(), hw(name = " "), sw()))
        assertEquals(listOf("c2.qti.hevc.decoder"), probe.hardwareNames)
        assertEquals(listOf("c2.android.hevc.decoder"), probe.softwareNames)
        assertTrue(probe.anyAvailable)
    }

    @Test fun selectedDecoderIsHardwareWhenUsable() {
        val probe = HevcDecoderProbe(listOf(sw(), hw()))
        assertEquals("c2.qti.hevc.decoder", probe.selectedDecoderName())
        assertEquals(
            listOf("c2.qti.hevc.decoder", "c2.android.hevc.decoder"),
            probe.decoderNamesInCreationOrder(),
        )
        val decision = CarPlayHevcPolicy.decide(userEnabled = true, probe = probe)
        assertEquals("c2.qti.hevc.decoder", decision.selectedDecoderName)
    }

    @Test fun softwareOnlySelectionSkipsUndersizedHardware() {
        // 探测判硬解不支持当前尺寸、软解可用：实际创建必须按名选软解，
        // 不能让 createDecoderByType 选回排在前面的硬解黑屏。
        val probe = HevcDecoderProbe(listOf(hw(size = false), sw()))
        assertEquals("c2.android.hevc.decoder", probe.selectedDecoderName())
        assertEquals(listOf("c2.android.hevc.decoder"), probe.decoderNamesInCreationOrder())
        val decision = CarPlayHevcPolicy.decide(userEnabled = true, probe = probe)
        assertEquals(CarPlayHevcReason.SOFTWARE_ONLY, decision.reason)
        assertEquals("c2.android.hevc.decoder", decision.selectedDecoderName)
    }

    @Test fun preferSoftwareReordersCreationCandidates() {
        val probe = HevcDecoderProbe(listOf(hw(), sw()))
        assertEquals("c2.android.hevc.decoder", probe.selectedDecoderName(preferSoftware = true))
        assertEquals(
            listOf("c2.android.hevc.decoder", "c2.qti.hevc.decoder"),
            probe.decoderNamesInCreationOrder(preferSoftware = true),
        )
    }

    @Test fun noSelectionWhenDisabledOrNoDecoder() {
        assertNull(
            CarPlayHevcPolicy.decide(
                userEnabled = false, probe = HevcDecoderProbe(listOf(hw())),
            ).selectedDecoderName,
        )
        assertNull(
            CarPlayHevcPolicy.decide(
                userEnabled = true, probe = HevcDecoderProbe(emptyList()),
            ).selectedDecoderName,
        )
        assertEquals(emptyList<String>(), HevcDecoderProbe(emptyList()).decoderNamesInCreationOrder())
    }

    @Test fun mainHardwareAltSoftwareStillEnables() {
        // 主屏硬解、副屏只有软解（不同解码器）：两路各自可用即宣告，
        // 不要求同一台同时支持主+alt 两尺寸；记 SOFTWARE_ONLY 暴露风险。
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            mainProbe = HevcDecoderProbe(listOf(hw())),
            altProbe = HevcDecoderProbe(listOf(hw(size = false), sw())),
        )
        assertTrue(decision.enabled)
        assertEquals(CarPlayHevcReason.SOFTWARE_ONLY, decision.reason)
    }

    @Test fun mainAndAltBothHardwareIsHardware() {
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            mainProbe = HevcDecoderProbe(listOf(hw())),
            altProbe = HevcDecoderProbe(listOf(hw(name = "c2.other.hevc.decoder"))),
        )
        assertTrue(decision.enabled)
        assertTrue(decision.hardwareAvailable)
        assertEquals(CarPlayHevcReason.HARDWARE, decision.reason)
    }

    @Test fun altWithoutDecoderDisablesHevcEntirely() {
        // 副屏尺寸无任何解码器能解：整体不宣告（两路退 H.264），
        // 不出现主屏 HEVC、副屏黑屏。
        val decision = CarPlayHevcPolicy.decide(
            userEnabled = true,
            mainProbe = HevcDecoderProbe(listOf(hw())),
            altProbe = HevcDecoderProbe(listOf(hw(size = false), sw(size = false))),
        )
        assertFalse(decision.enabled)
        assertEquals(CarPlayHevcReason.NO_DECODER, decision.reason)
    }

    @Test fun noAltProbeMatchesSingleProbeDecision() {
        val probe = HevcDecoderProbe(listOf(sw()))
        assertEquals(
            CarPlayHevcPolicy.decide(userEnabled = true, probe = probe),
            CarPlayHevcPolicy.decide(userEnabled = true, mainProbe = probe, altProbe = null),
        )
    }
}

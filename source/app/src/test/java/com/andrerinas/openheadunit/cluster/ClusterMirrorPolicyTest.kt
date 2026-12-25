package com.andrerinas.openheadunit.cluster

import com.andrerinas.openheadunit.cluster.ClusterMirrorPolicy.Decision
import com.andrerinas.openheadunit.cluster.ClusterMirrorPolicy.Inputs
import com.andrerinas.openheadunit.cluster.ClusterMirrorPolicy.NativeAltState
import com.andrerinas.openheadunit.cluster.ClusterMirrorPolicy.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterMirrorPolicyTest {

    private fun inputs(
        mirrorEnabled: Boolean = true,
        sourceKind: SourceKind = SourceKind.CARLINK,
        sourcePresent: Boolean = true,
        nativeAltState: NativeAltState = NativeAltState.OFF,
        apiLevel: Int = 30,
    ) = Inputs(mirrorEnabled, sourceKind, sourcePresent, nativeAltState, apiLevel)

    // ------------------------------------------------------------------ decide

    @Test
    fun `carlink projecting with switch on starts the mirror`() {
        assertEquals(Decision.START, ClusterMirrorPolicy.decide(inputs()))
    }

    @Test
    fun `hicar projecting with switch on starts the mirror`() {
        assertEquals(
            Decision.START,
            ClusterMirrorPolicy.decide(inputs(sourceKind = SourceKind.HICAR)),
        )
    }

    @Test
    fun `switch off never starts even while projecting`() {
        assertEquals(
            Decision.STOP_DISABLED,
            ClusterMirrorPolicy.decide(inputs(mirrorEnabled = false)),
        )
    }

    @Test
    fun `no projection source waits instead of opening an empty window`() {
        assertEquals(
            Decision.WAIT_NO_SOURCE,
            ClusterMirrorPolicy.decide(inputs(sourcePresent = false)),
        )
        assertEquals(
            Decision.WAIT_NO_SOURCE,
            ClusterMirrorPolicy.decide(inputs(sourceKind = SourceKind.UNKNOWN)),
        )
    }

    @Test
    fun `native alt declared or active wins over the mirror`() {
        assertEquals(
            Decision.HOLD_NATIVE_ALT,
            ClusterMirrorPolicy.decide(inputs(nativeAltState = NativeAltState.DECLARED)),
        )
        assertEquals(
            Decision.HOLD_NATIVE_ALT,
            ClusterMirrorPolicy.decide(inputs(nativeAltState = NativeAltState.ACTIVE)),
        )
    }

    @Test
    fun `native fallback mirror already running is not doubled`() {
        assertEquals(
            Decision.HOLD_NATIVE_ALT,
            ClusterMirrorPolicy.decide(inputs(nativeAltState = NativeAltState.FALLBACK)),
        )
    }

    @Test
    fun `native priority applies even when the mirror switch is off`() {
        assertEquals(
            Decision.HOLD_NATIVE_ALT,
            ClusterMirrorPolicy.decide(
                inputs(mirrorEnabled = false, nativeAltState = NativeAltState.ACTIVE),
            ),
        )
    }

    @Test
    fun `below API 24 there is no PixelCopy sampling`() {
        assertEquals(
            Decision.UNSUPPORTED_API,
            ClusterMirrorPolicy.decide(inputs(apiLevel = 23)),
        )
        assertEquals(
            Decision.START,
            ClusterMirrorPolicy.decide(inputs(apiLevel = 24)),
        )
    }

    // ------------------------------------------------------------------ kindOfActivity

    @Test
    fun `projection activities map to their source kind`() {
        assertEquals(
            SourceKind.CARLINK,
            ClusterMirrorPolicy.kindOfActivity(
                "com.andrerinas.openheadunit.icoca.IcocaProjectionActivity",
            ),
        )
        assertEquals(
            SourceKind.HICAR,
            ClusterMirrorPolicy.kindOfActivity("com.qplay.hicar.HiCarActivity"),
        )
        assertEquals(
            SourceKind.CARLIFE,
            ClusterMirrorPolicy.kindOfActivity(
                "com.andrerinas.openheadunit.carlife.CarLifeProjectionActivity",
            ),
        )
        assertEquals(
            SourceKind.CARPLAY,
            ClusterMirrorPolicy.kindOfActivity(
                "com.andrerinas.openheadunit.carplay.CarPlayProjectionActivity",
            ),
        )
    }

    @Test
    fun `non projection activities are unknown`() {
        assertEquals(
            SourceKind.UNKNOWN,
            ClusterMirrorPolicy.kindOfActivity(
                "com.andrerinas.openheadunit.main.MainActivity",
            ),
        )
        assertEquals(
            SourceKind.UNKNOWN,
            ClusterMirrorPolicy.kindOfActivity(
                "com.andrerinas.openheadunit.cluster.ClusterHostActivity",
            ),
        )
        assertEquals(SourceKind.UNKNOWN, ClusterMirrorPolicy.kindOfActivity(""))
    }

    // ------------------------------------------------------------------ captureSize

    @Test
    fun `source already inside 1920x720 is sampled as-is`() {
        assertEquals(1280 to 720, ClusterMirrorPolicy.captureSize(1280, 720))
        assertEquals(1920 to 720, ClusterMirrorPolicy.captureSize(1920, 720))
    }

    @Test
    fun `small source is never upscaled`() {
        assertEquals(800 to 480, ClusterMirrorPolicy.captureSize(800, 480))
    }

    @Test
    fun `full hd source scales into the 1920x720 cluster keeping aspect`() {
        assertEquals(1280 to 720, ClusterMirrorPolicy.captureSize(1920, 1080))
        assertEquals(1280 to 720, ClusterMirrorPolicy.captureSize(2560, 1440))
    }

    @Test
    fun `viewport band caps the capture below the cluster size`() {
        // MAP_BAND 视口约 1920x480：采样不该比视口还大。
        assertEquals(
            852 to 480,
            ClusterMirrorPolicy.captureSize(1920, 1080, viewportWidth = 1920, viewportHeight = 480),
        )
    }

    @Test
    fun `capture size is even and never exceeds the caps`() {
        val (width, height) = ClusterMirrorPolicy.captureSize(1919, 1079)
        assertTrue(width % 2 == 0 && height % 2 == 0)
        assertTrue(width <= 1920 && height <= 720)
    }

    @Test
    fun `invalid source size yields no capture`() {
        assertEquals(0 to 0, ClusterMirrorPolicy.captureSize(0, 720))
        assertEquals(0 to 0, ClusterMirrorPolicy.captureSize(1280, 0))
        assertEquals(0 to 0, ClusterMirrorPolicy.captureSize(-1, -1))
    }

    // ------------------------------------------------------------------ throttle

    @Test
    fun `interval follows fps clamped to 1 to 30`() {
        assertEquals(100L, ClusterMirrorPolicy.intervalMs(10))
        assertEquals(66L, ClusterMirrorPolicy.intervalMs(15))
        assertEquals(33L, ClusterMirrorPolicy.intervalMs(60))
        assertEquals(1000L, ClusterMirrorPolicy.intervalMs(1))
    }

    @Test
    fun `invalid fps falls back to the default`() {
        assertEquals(100L, ClusterMirrorPolicy.intervalMs(0))
        assertEquals(100L, ClusterMirrorPolicy.intervalMs(-5))
    }

    @Test
    fun `next delay subtracts the sampling time already spent`() {
        assertEquals(100L, ClusterMirrorPolicy.nextDelayMs(10, elapsedMs = 0))
        assertEquals(70L, ClusterMirrorPolicy.nextDelayMs(10, elapsedMs = 30))
    }

    @Test
    fun `next delay never collapses to a busy loop on slow units`() {
        assertEquals(16L, ClusterMirrorPolicy.nextDelayMs(10, elapsedMs = 500))
        assertEquals(16L, ClusterMirrorPolicy.nextDelayMs(30, elapsedMs = 100))
    }

    // ------------------------------------------------------------------ black frame

    @Test
    fun `pure black samples are a black frame`() {
        assertTrue(ClusterMirrorPolicy.isBlackFrame(IntArray(144) { 0xFF000000.toInt() }))
        assertTrue(ClusterMirrorPolicy.isBlackFrame(intArrayOf(0xFF080808.toInt())))
    }

    @Test
    fun `any lit sample means the picture is up`() {
        val pixels = IntArray(144) { 0xFF000000.toInt() }
        pixels[72] = 0xFFFFFFFF.toInt()
        assertFalse(ClusterMirrorPolicy.isBlackFrame(pixels))
        assertFalse(ClusterMirrorPolicy.isBlackFrame(intArrayOf(0xFF101010.toInt())))
    }

    @Test
    fun `empty samples are not evidence of black`() {
        assertFalse(ClusterMirrorPolicy.isBlackFrame(IntArray(0)))
    }
}

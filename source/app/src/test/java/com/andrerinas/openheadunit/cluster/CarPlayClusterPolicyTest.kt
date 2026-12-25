package com.andrerinas.openheadunit.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** CarPlay 原生仪表副屏：默认关、无副屏不宣告、尺寸/fps 钳制、6 秒看门狗降级判定。 */
class CarPlayClusterPolicyTest {

    private val cluster = CarPlayClusterPolicy.Candidate(
        2, "fission_bg_XDJAScreenProjection", 1920, 720,
    )
    private val hdmi = CarPlayClusterPolicy.Candidate(3, "HDMI Screen", 1280, 720)
    private val main = CarPlayClusterPolicy.Candidate(0, "Built-in Screen", 1920, 1080)

    @Test
    fun `default off never declares even with a cluster display`() {
        assertNull(CarPlayClusterPolicy.declaration(false, cluster, 0, 0, 30))
    }

    @Test
    fun `enabled without secondary display does not declare`() {
        assertNull(CarPlayClusterPolicy.declaration(true, null, 0, 0, 30))
        assertNull(CarPlayClusterPolicy.selectCandidate(listOf(main)))
        assertNull(CarPlayClusterPolicy.selectCandidate(emptyList()))
    }

    @Test
    fun `cluster display wins over generic secondary, main display ignored`() {
        assertEquals(cluster, CarPlayClusterPolicy.selectCandidate(listOf(main, hdmi, cluster)))
        assertEquals(hdmi, CarPlayClusterPolicy.selectCandidate(listOf(main, hdmi)))
    }

    @Test
    fun `selection shares the H5-first policy with the mirror`() {
        // H5 精确命名胜过 presentation 屏；无命名时 presentation 胜过横屏兜底。
        val pres = ClusterDisplaySelection.FLAG_PRESENTATION
        val hdmiPres = CarPlayClusterPolicy.Candidate(3, "HDMI Screen", 1920, 720, pres)
        val landscape = CarPlayClusterPolicy.Candidate(4, "Virtual Display", 1920, 720)
        assertEquals(cluster, CarPlayClusterPolicy.selectCandidate(listOf(landscape, hdmiPres, cluster)))
        assertEquals(hdmiPres, CarPlayClusterPolicy.selectCandidate(listOf(landscape, hdmiPres)))
        assertEquals(landscape, CarPlayClusterPolicy.selectCandidate(listOf(main, landscape)))
    }

    @Test
    fun `zero size prefs declare at the display size with default fps`() {
        val declared = CarPlayClusterPolicy.declaration(true, cluster, 0, 0, 0)
        assertEquals(1920, declared?.width)
        assertEquals(720, declared?.height)
        assertEquals(CarPlayClusterPolicy.DEFAULT_FPS, declared?.fps)
        assertEquals(2, declared?.displayId)
    }

    @Test
    fun `explicit size and fps are clamped`() {
        val declared = CarPlayClusterPolicy.declaration(true, cluster, 99999, 10, 240)
        assertEquals(CarPlayClusterPolicy.MAX_WIDTH, declared?.width)
        assertEquals(CarPlayClusterPolicy.MIN_HEIGHT, declared?.height)
        assertEquals(CarPlayClusterPolicy.DEFAULT_FPS, declared?.fps)
        assertEquals(60, CarPlayClusterPolicy.declaration(true, cluster, 800, 480, 60)?.fps)
        assertEquals(800, CarPlayClusterPolicy.declaration(true, cluster, 800, 480, 60)?.width)
    }

    @Test
    fun `watchdog ok when surface and alt stream arrive within six seconds`() {
        val dog = CarPlayClusterPolicy.Watchdog()
        dog.onSurfaceReady()
        dog.onMainStreamActive(1_000)
        assertEquals(
            CarPlayClusterPolicy.Watchdog.Verdict.WAITING, dog.evaluate(6_999),
        )
        dog.onAltStreamActive()
        assertEquals(CarPlayClusterPolicy.Watchdog.Verdict.OK, dog.evaluate(7_000))
        // 已判定成功后不翻案。
        assertEquals(CarPlayClusterPolicy.Watchdog.Verdict.OK, dog.evaluate(60_000))
    }

    @Test
    fun `watchdog fails at six seconds without alt stream`() {
        val dog = CarPlayClusterPolicy.Watchdog()
        dog.onSurfaceReady()
        dog.onMainStreamActive(0)
        assertEquals(
            CarPlayClusterPolicy.Watchdog.Verdict.WAITING, dog.evaluate(5_999),
        )
        assertEquals(
            CarPlayClusterPolicy.Watchdog.Verdict.FAILED, dog.evaluate(6_000),
        )
        assertEquals("iPhone 未推仪表流（altScreen 被忽略或导航未开启）", dog.failureReason())
    }

    @Test
    fun `watchdog fails at six seconds without surface`() {
        val dog = CarPlayClusterPolicy.Watchdog()
        dog.onAltStreamActive()
        dog.onMainStreamActive(10_000)
        assertEquals(
            CarPlayClusterPolicy.Watchdog.Verdict.FAILED, dog.evaluate(16_000),
        )
        assertEquals("副屏 Surface 未就绪", dog.failureReason())
    }

    @Test
    fun `watchdog does not time out before main stream starts`() {
        val dog = CarPlayClusterPolicy.Watchdog()
        assertEquals(
            CarPlayClusterPolicy.Watchdog.Verdict.WAITING, dog.evaluate(999_999),
        )
    }
}

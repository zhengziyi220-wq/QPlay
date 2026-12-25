package com.andrerinas.openheadunit.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共用选屏策略：H5 命名 > _0 投屏名 > VirtualSurface/PresentationScreen 1920x720 >
 * BYD 命名 > 任意 presentation > 横屏兜底；1920x720 同层加分不跨层。
 * 原生仪表流与镜像投屏都走这一份，顺序错了画面就落错屏，所以逐层钉死。
 */
class ClusterDisplaySelectionTest {

    private val pres = ClusterDisplaySelection.FLAG_PRESENTATION

    private fun info(
        id: Int,
        name: String,
        width: Int = 1920,
        height: Int = 720,
        flags: Int = 0,
    ) = ClusterDisplaySelection.DisplayInfo(id, name, width, height, flags)

    private val main = info(0, "Built-in Screen", 1920, 1080)
    private val h5Exact = info(2, "fission_bg_XDJAScreenProjection")
    private val shared0 = info(3, "shared_fission_bg_XDJAScreenProjection_0", flags = pres)
    private val virtualSurface = info(4, "fission_bg_xdjaVirtualSurface")
    private val presentationScreen = info(5, "PresentationScreen")
    private val bydSide = info(6, "shared_fission_bg_XDJAScreenProjection_1", flags = pres)
    private val overlayLayer = info(7, "叠加视图 #1", 1280, 480, pres)
    private val genericPresentation = info(8, "HDMI Screen", 1280, 720, pres)
    private val genericLandscape = info(9, "Virtual Display", 1280, 720)

    // ------------------------------------------------------------------ H5 层级

    @Test
    fun `H5 exact name beats every other tier`() {
        val selected = ClusterDisplaySelection.select(
            listOf(
                main, genericLandscape, genericPresentation, overlayLayer, bydSide,
                presentationScreen, virtualSurface, shared0, h5Exact,
            )
        )
        assertEquals(h5Exact, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.H5_EXACT, selected?.tier)
        assertTrue(selected!!.reason.contains("fission_bg_XDJAScreenProjection"))
    }

    @Test
    fun `suffix _0 projection name is second`() {
        val selected = ClusterDisplaySelection.select(
            listOf(genericLandscape, presentationScreen, virtualSurface, shared0)
        )
        assertEquals(shared0, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.H5_SUFFIX_0, selected?.tier)
    }

    @Test
    fun `a random _0 name is not a projection name`() {
        val random = info(10, "some_virtual_0", 1280, 720)
        val selected = ClusterDisplaySelection.select(listOf(random, virtualSurface))
        assertEquals(virtualSurface, selected?.info)
        // 单独出现时它只是横屏兜底，不冒充投屏层。
        assertEquals(
            ClusterDisplaySelection.Tier.LANDSCAPE_FALLBACK,
            ClusterDisplaySelection.select(listOf(random))?.tier,
        )
    }

    @Test
    fun `virtual surface at 1920x720 beats presentation screen at 1920x720 and BYD names`() {
        val selected = ClusterDisplaySelection.select(
            listOf(bydSide, overlayLayer, presentationScreen, virtualSurface)
        )
        assertEquals(virtualSurface, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.H5_VIRTUAL_SURFACE_1920, selected?.tier)
    }

    @Test
    fun `presentation screen at 1920x720 beats BYD names`() {
        val selected = ClusterDisplaySelection.select(
            listOf(bydSide, overlayLayer, genericPresentation, presentationScreen)
        )
        assertEquals(presentationScreen, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.H5_PRESENTATION_SCREEN_1920, selected?.tier)
    }

    @Test
    fun `virtual surface off-size falls to the BYD fission tier, still above presentation`() {
        val offSize = info(4, "fission_bg_xdjaVirtualSurface", 1280, 480)
        val selected = ClusterDisplaySelection.select(listOf(genericPresentation, offSize))
        assertEquals(offSize, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.BYD_NAME, selected?.tier)
    }

    @Test
    fun `presentation screen off-size needs the presentation flag or landscape`() {
        val offSizePres = info(5, "PresentationScreen", 1280, 720, pres)
        assertEquals(
            ClusterDisplaySelection.Tier.PRESENTATION,
            ClusterDisplaySelection.select(listOf(offSizePres))?.tier,
        )
        val offSizeLandscape = info(5, "PresentationScreen", 1280, 720)
        assertEquals(
            ClusterDisplaySelection.Tier.LANDSCAPE_FALLBACK,
            ClusterDisplaySelection.select(listOf(offSizeLandscape))?.tier,
        )
        // BYD 命名在它前面：off-size 的 PresentationScreen 不抢 BYD 层。
        val selected = ClusterDisplaySelection.select(listOf(offSizePres, bydSide))
        assertEquals(bydSide, selected?.info)
    }

    // ------------------------------------------------------------------ BYD 层级

    @Test
    fun `BYD names keep their internal rank order`() {
        val sharedOther = info(11, "shared_fission_whatever", 1280, 480, pres)
        val fissionOther = info(12, "fission_whatever", 1280, 480, pres)
        // _1 侧屏 > 其它 shared_ > 其它 fission_ > 叠加视图
        assertEquals(
            bydSide,
            ClusterDisplaySelection.select(
                listOf(overlayLayer, fissionOther, sharedOther, bydSide)
            )?.info,
        )
        assertEquals(
            sharedOther,
            ClusterDisplaySelection.select(listOf(overlayLayer, fissionOther, sharedOther))?.info,
        )
        assertEquals(
            fissionOther,
            ClusterDisplaySelection.select(listOf(overlayLayer, fissionOther))?.info,
        )
        assertEquals(
            overlayLayer,
            ClusterDisplaySelection.select(listOf(genericPresentation, overlayLayer))?.info,
        )
    }

    @Test
    fun `1920x720 is a bonus within a tier, not across tiers`() {
        // 同层同 rank：1920x720 的后出现也胜出。
        val fissionSmall = info(12, "fission_a", 1280, 480, pres)
        val fissionKnown = info(13, "fission_b", 1920, 720, pres)
        val selected = ClusterDisplaySelection.select(listOf(fissionSmall, fissionKnown))
        assertEquals(fissionKnown, selected?.info)
        assertTrue(selected!!.reason.contains("1920x720"))

        // 跨 rank 不翻盘：fission_ 非 1920 仍胜过叠加视图 1920。
        val overlayKnown = info(7, "叠加视图 #1", 1920, 720, pres)
        assertEquals(
            fissionSmall,
            ClusterDisplaySelection.select(listOf(overlayKnown, fissionSmall))?.info,
        )
        // 跨层不翻盘：BYD 命名非 1920 仍胜过任意 presentation 1920。
        val presKnown = info(8, "HDMI Screen", 1920, 720, pres)
        assertEquals(
            overlayLayer,
            ClusterDisplaySelection.select(listOf(presKnown, overlayLayer))?.info,
        )
    }

    // ------------------------------------------------------------------ 兜底

    @Test
    fun `any presentation display beats the landscape fallback`() {
        val selected = ClusterDisplaySelection.select(listOf(genericLandscape, genericPresentation))
        assertEquals(genericPresentation, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.PRESENTATION, selected?.tier)
    }

    @Test
    fun `within presentation and landscape tiers 1920x720 wins`() {
        val presKnown = info(14, "Other Screen", 1920, 720, pres)
        assertEquals(
            presKnown,
            ClusterDisplaySelection.select(listOf(genericPresentation, presKnown))?.info,
        )
        val landscapeKnown = info(15, "Virtual 2", 1920, 720)
        assertEquals(
            landscapeKnown,
            ClusterDisplaySelection.select(listOf(genericLandscape, landscapeKnown))?.info,
        )
    }

    @Test
    fun `landscape fallback picks a landscape screen and ignores portrait`() {
        val portrait = info(16, "Portrait Screen", 720, 1280)
        val selected = ClusterDisplaySelection.select(listOf(main, portrait, genericLandscape))
        assertEquals(genericLandscape, selected?.info)
        assertEquals(ClusterDisplaySelection.Tier.LANDSCAPE_FALLBACK, selected?.tier)
        assertNull(ClusterDisplaySelection.select(listOf(main, portrait)))
    }

    // ------------------------------------------------------------------ 无屏 / 不可选

    @Test
    fun `no usable display selects nothing`() {
        assertNull(ClusterDisplaySelection.select(emptyList()))
        assertNull(ClusterDisplaySelection.select(listOf(main)))
        // 主屏就算叫仪表名也不选。
        assertNull(ClusterDisplaySelection.select(listOf(info(0, "fission_bg_XDJAScreenProjection"))))
        // 尺寸非正不选，哪怕命名精确。
        assertNull(ClusterDisplaySelection.select(listOf(info(2, "fission_bg_XDJAScreenProjection", 0, 720))))
        assertNull(ClusterDisplaySelection.select(listOf(info(2, "HDMI", -1, -1, pres))))
    }

    // ------------------------------------------------------------------ 钉住

    @Test
    fun `pinned id and name win over the automatic order`() {
        val byId = ClusterDisplaySelection.select(
            listOf(h5Exact, genericLandscape),
            explicitDisplayId = genericLandscape.displayId,
        )
        assertEquals(genericLandscape, byId?.info)
        assertEquals(ClusterDisplaySelection.Tier.PINNED, byId?.tier)

        val byName = ClusterDisplaySelection.select(
            listOf(h5Exact, genericLandscape),
            preferredName = "Virtual Display",
        )
        assertEquals(genericLandscape, byName?.info)

        // 钉住的屏不在场 / 钉的是主屏：回退自动顺序。
        assertEquals(
            h5Exact,
            ClusterDisplaySelection.select(listOf(h5Exact), explicitDisplayId = 99)?.info,
        )
        assertEquals(
            h5Exact,
            ClusterDisplaySelection.select(listOf(main, h5Exact), explicitDisplayId = 0)?.info,
        )
        assertEquals(
            h5Exact,
            ClusterDisplaySelection.select(listOf(h5Exact), preferredName = "")?.info,
        )
    }

    // ------------------------------------------------------------------ 日志描述

    @Test
    fun `describe lists candidates with size flags and tier for device logs`() {
        val text = ClusterDisplaySelection.describe(listOf(main, h5Exact, genericLandscape))
        assertTrue(text.contains("0:Built-in Screen 1920x1080"))
        assertTrue(text.contains("tier=H5_EXACT"))
        assertTrue(text.contains("tier=LANDSCAPE_FALLBACK"))
        assertEquals("none", ClusterDisplaySelection.describe(emptyList()))
    }
}

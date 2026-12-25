package com.andrerinas.openheadunit.main

import android.app.Application
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import com.andrerinas.openheadunit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

/**
 * 横屏双区布局断言（0.8.7）：0.8.6 左栏空白的根因是摘下 home_scroll 后再从根视图
 * findViewById 查 hero 控件、全部 null。本测试直接 inflate 首页布局、跑双区重排、
 * measure/layout 后断言 hero 真在左列、面板真在右列且左右宽度比约 36/64。
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], qualifiers = "w1000dp-h600dp-land")
class HomeLandscapeLayoutTest {

    private fun inflateHome(): View {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        return LayoutInflater.from(ctx).inflate(R.layout.fragment_home, null, false)
    }

    private fun absLeft(v: View): Int {
        var x = v.left
        var p = v.parent
        while (p is View) {
            x += p.left
            if (p is ScrollView) x -= p.scrollX
            p = p.parent
        }
        return x
    }

    private fun absTop(v: View): Int {
        var y = v.top
        var p = v.parent
        while (p is View) {
            y += p.top
            if (p is ScrollView) y -= p.scrollY
            p = p.parent
        }
        return y
    }

    private fun ancestors(v: View): List<View> {
        val out = mutableListOf<View>()
        var p = v.parent
        while (p is View) {
            out += p
            p = p.parent
        }
        return out
    }

    @Test
    fun landscapeHeroMovesToLeftPaneAndPanelStaysRight() {
        val root = inflateHome()
        val cfg = Configuration().apply {
            screenWidthDp = 1000
            screenHeightDp = 600
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        HomeFragment.applyLandscapeTwoPane(root, cfg, density = 1f)

        val headline = root.findViewById<View>(R.id.headline)
        val header = root.findViewById<View>(R.id.home_header)
        val status = root.findViewById<View>(R.id.status_qr_row)
        val linkCard = root.findViewById<View>(R.id.link_card)
        assertNotNull(headline)
        assertNotNull(linkCard)

        // hero 不再在 home_scroll（右列）子树里
        val scroll = root.findViewById<View>(R.id.home_scroll)
        assertTrue("headline must leave home_scroll", scroll !in ancestors(headline))
        assertTrue("header must leave home_scroll", scroll !in ancestors(header))
        assertTrue("status must leave home_scroll", scroll !in ancestors(status))
        assertTrue("link_card stays in home_scroll", scroll in ancestors(linkCard))

        // measure/layout 1000x600，断言左右位置与宽度
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1000, 600)

        val heroLeft = absLeft(headline)
        val cardLeft = absLeft(linkCard)
        assertTrue("hero in left pane (left=$heroLeft)", heroLeft < 360)
        assertTrue("panel in right pane (left=$cardLeft)", cardLeft > 340)

        val leftScroll = ancestors(headline).filterIsInstance<ScrollView>().first()
        val frac = leftScroll.width.toFloat() / 1000f
        assertTrue("left pane ~36% (was $frac)", frac in 0.32f..0.40f)
        assertEquals("left pane has hero children", true, (leftScroll.getChildAt(0) as ViewGroup).childCount >= 6)
    }

    /**
     * 0.8.8 高横屏舒展档（1280×800）：右面板填满底栏上方可用高、左右顶边对齐、
     * 投屏设置默认展开。0.8.7 面板 wrap 只占上半屏、hero 居中顶边差约 20% 高。
     */
    @Test
    fun tallLandscapePanelFillsHeightAndTopsAlign() {
        val root = inflateHome()
        val cfg = Configuration().apply {
            screenWidthDp = 1280
            screenHeightDp = 800
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        HomeFragment.applyLandscapeTwoPane(root, cfg, density = 1f)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1280, 800)

        val linkCard = root.findViewById<View>(R.id.link_card)
        val header = root.findViewById<View>(R.id.home_header)
        val bottomBar = root.findViewById<View>(R.id.home_bottom_bar)
        val available = absTop(bottomBar) // 底栏上方可用高
        assertTrue(
            "panel fills >=85% of available height (panel=${linkCard.height}, avail=$available)",
            linkCard.height >= available * 0.85f
        )
        val topDiff = kotlin.math.abs(absTop(header) - absTop(linkCard))
        assertTrue("hero/panel tops align (diff=$topDiff)", topDiff <= 24)
        // 状态沉底：hint 底边接近可用高底部，不再上挤下空
        val hint = root.findViewById<View>(R.id.hint_text)
        assertTrue(
            "hint near bottom (bottom=${absTop(hint) + hint.height}, avail=$available)",
            absTop(hint) + hint.height >= available * 0.8f
        )
        assertTrue(
            "spacious landscape expands cast settings by default",
            HomeFragment.castSettingsDefaultExpanded(
                landscape = true, narrow = false, short = false, screenHeightDp = 800
            )
        )
    }

    /** 0.8.8 短高横屏紧凑档（1000×420）：主按钮首屏内、投屏设置默认折叠。 */
    @Test
    fun shortLandscapeKeepsMainActionOnScreenAndCastCollapsed() {
        val root = inflateHome()
        val cfg = Configuration().apply {
            screenWidthDp = 1000
            screenHeightDp = 420
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        HomeFragment.applyLandscapeTwoPane(root, cfg, density = 1f)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(420, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1000, 420)

        val connect = root.findViewById<View>(R.id.connect_button)
        val bottomBar = root.findViewById<View>(R.id.home_bottom_bar)
        assertTrue(
            "connect button above bottom bar (bottom=${absTop(connect) + connect.height}, barTop=${absTop(bottomBar)})",
            absTop(connect) + connect.height <= absTop(bottomBar)
        )
        assertEquals(
            "compact landscape collapses cast settings by default",
            false,
            HomeFragment.castSettingsDefaultExpanded(
                landscape = true, narrow = false, short = true, screenHeightDp = 420
            )
        )
        assertEquals(
            "mid-height landscape (560dp) also collapses",
            false,
            HomeFragment.castSettingsDefaultExpanded(
                landscape = true, narrow = false, short = false, screenHeightDp = 560
            )
        )
    }

    @Test
    fun landscapeTwoPaneIsIdempotent() {
        val root = inflateHome()
        val cfg = Configuration().apply {
            screenWidthDp = 1000
            screenHeightDp = 600
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        HomeFragment.applyLandscapeTwoPane(root, cfg, density = 1f)
        val outer = root.findViewById<ViewGroup>(R.id.home_outer)
        val childCount = outer.childCount
        HomeFragment.applyLandscapeTwoPane(root, cfg, density = 1f)
        assertEquals("second apply must not re-mount", childCount, outer.childCount)
        assertNotNull(root.findViewById<View>(R.id.headline))
        assertNotNull(root.findViewById<View>(R.id.link_card))
    }
}

package com.andrerinas.openheadunit.main

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavController
import androidx.navigation.Navigation
import com.andrerinas.openheadunit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

/**
 * 记录型 NavController：只记 navigate 的目标 id 与参数，不真实例化目标 Fragment
 * （ModeSettingsFragment 等目标页的 onViewCreated 与入口接线无关，拉进来只会引入
 * 无关的环境依赖）。等价于 TestNavHostController 的 currentDestination 断言，
 * 但不需要为此新增 navigation-testing/fragment-testing 依赖。
 */
class RecordingNavController(context: Context) : NavController(context) {
    val navigations = mutableListOf<Pair<Int, Bundle?>>()

    override fun navigate(resId: Int) {
        navigations += resId to null
    }

    override fun navigate(resId: Int, args: Bundle?) {
        navigations += resId to args
    }
}

/**
 * 设置入口可达性断言（0.10.1）：0.10.0 的 CarPlay 扩展设置都在 ModeSettingsFragment，
 * 但设置根页没有入口卡，用户进不去。本测试断言根页布局有 CarPlay/CarLink/诊断
 * 入口卡且可点击、点击后 navigate 到正确 destination 并带对 mode 参数，
 * 导航图里 modeSettingsFragment 声明了 mode 参数。
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class DriveSettingsEntryTest {

    @Test
    fun driveSettingsHasModeAndDiagnosticsEntryCards() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val root = LayoutInflater.from(ctx).inflate(R.layout.fragment_drive_settings, null, false)
        for (id in listOf(R.id.da_carplay_settings, R.id.da_carlink_settings, R.id.da_diagnostics)) {
            val card = root.findViewById<View>(id)
            assertNotNull("入口卡缺失: $id", card)
            assertTrue("入口卡不可点击: $id", card.isClickable)
        }
    }

    @Test
    fun navGraphModeSettingsDeclaresModeArgument() {
        // 裸 NavController 没注册 fragment navigator，NavInflater 会在 homeFragment 处抛；
        // 直接解析 nav_graph XML 断言 destination 与 mode 参数声明。
        val ctx = RuntimeEnvironment.getApplication()
        val parser = ctx.resources.getXml(R.navigation.nav_graph)
        val androidNs = "http://schemas.android.com/apk/res/android"
        var inModeSettings = false
        var modeArgDefault: String? = null
        val destinationIds = mutableSetOf<Int>()
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                when (parser.name) {
                    "fragment" -> {
                        val id = parser.getAttributeResourceValue(androidNs, "id", 0)
                        destinationIds += id
                        inModeSettings = id == R.id.modeSettingsFragment
                    }
                    "argument" -> if (inModeSettings &&
                        parser.getAttributeValue(androidNs, "name") == "mode"
                    ) {
                        modeArgDefault = parser.getAttributeValue(androidNs, "defaultValue")
                    }
                }
            } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "fragment") {
                inModeSettings = false
            }
            event = parser.next()
        }
        assertTrue(R.id.modeSettingsFragment in destinationIds)
        assertTrue(R.id.driveSettingsFragment in destinationIds)
        assertTrue(R.id.diagnosticsFragment in destinationIds)
        assertEquals("carlink", modeArgDefault)
    }

    /**
     * 点击导航断言：真挂载 DriveSettingsFragment（onViewCreated 绑点击监听），
     * 逐张点入口卡，断言 navigate 的目标 destination 与 mode 参数。
     * 只断言卡存在测不出「点了跳错页/带错 mode」，这条补上接线本身。
     */
    @Test
    fun entryCardsClickNavigateToExpectedDestinations() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.AppTheme)
        activityController.create()
        activity.setContentView(FrameLayout(activity))

        val fragment = DriveSettingsFragment()
        try {
            activity.supportFragmentManager.beginTransaction()
                .add(android.R.id.content, fragment)
                .commitNow()
            // activity 还没 start 时 fragment 的 onViewCreated 推迟到 dispatchActivityCreated，
            // 所以 start/resume 也要在同一个 try 里。
            activityController.start().resume()
        } catch (expected: ClassCastException) {
            // onViewCreated 绑完导航点击后，悬浮球/投屏开关绑定走 App.provide()
            // （强转 App 拿 settings），本测试用裸 Application（真 App 是 final 类、
            // onCreate 冷启动初始化与入口导航无关且在 JVM 里不可靠）会在那里抛
            // ClassCast。导航监听在此之前已全部绑好，断言的正是那部分接线；
            // 若以后有人把开关绑定挪到导航绑定之前，这里会先以 navigations 为空
            // 失败，提醒重新评估，而不是静默测了个寂寞。
            assertTrue(
                "意外的 ClassCast（不是 App.provide 强转）: ${expected.message}",
                expected.message?.contains("openheadunit.App") == true,
            )
        }

        val navController = RecordingNavController(activity)
        Navigation.setViewNavController(fragment.requireView(), navController)

        val root = fragment.requireView()
        for (cardId in listOf(
            R.id.da_carplay_settings,
            R.id.da_carlink_settings,
            R.id.da_hicar_settings,
            R.id.da_diagnostics,
        )) {
            val card = root.findViewById<View>(cardId)
            assertNotNull("入口卡缺失: $cardId", card)
            assertTrue("入口卡点击未被消费: $cardId", card.performClick())
        }

        assertEquals(4, navController.navigations.size)
        val (carplayDest, carplayArgs) = navController.navigations[0]
        assertEquals(R.id.modeSettingsFragment, carplayDest)
        assertEquals("carplay", carplayArgs?.getString("mode"))
        val (carlinkDest, carlinkArgs) = navController.navigations[1]
        assertEquals(R.id.modeSettingsFragment, carlinkDest)
        assertEquals("carlink", carlinkArgs?.getString("mode"))
        val (hicarDest, hicarArgs) = navController.navigations[2]
        assertEquals(R.id.modeSettingsFragment, hicarDest)
        assertEquals("hicar", hicarArgs?.getString("mode"))
        val (diagnosticsDest, diagnosticsArgs) = navController.navigations[3]
        assertEquals(R.id.diagnosticsFragment, diagnosticsDest)
        assertNull(diagnosticsArgs)
    }
}

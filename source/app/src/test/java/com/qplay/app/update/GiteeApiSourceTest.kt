package com.qplay.app.update

import android.app.Application
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * [GiteeApiSource] 资产过滤单测。
 *
 * org.json 在本地单测里来自 mockable android.jar（Stub），必须跑 Robolectric 才有真实实现。
 * Conscrypt 关掉：本测试不走 TLS，而应用自带的 Android-only conscrypt 原生库在 JVM 单测里
 * 加载不了（同 LocaleHelperTest 先例）。
 *
 * application 必须显式给裸 Application（同其它 Robolectric 测试）：不写 @Config 时
 * Robolectric 用清单里的真 App，onCreate 建 AppComponent 时会碰 ICCOA SDK 的
 * compileOnly stub 类，单测 classpath 里没有 → NoClassDefFoundError。
 * sdk 显式钉 36（= targetSdk，此前靠默认值取到 36），其 android-all 要求单测 JVM
 * 为 Java 21+，build.gradle.kts 已在本机有 JDK 21 时自动切 test worker。
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(application = Application::class, sdk = [36])
class GiteeApiSourceTest {

    private fun logs() = mutableListOf<String>()

    @Test
    fun `exact asset name wins over source archives and debug package`() {
        val json = """
            [
              {
                "tag_name": "v0.1.10.1",
                "assets": [
                  {"name": "v0.1.10.1.zip", "browser_download_url": "https://gitee.com/attachments/v0.1.10.1.zip"},
                  {"name": "v0.1.10.1.tar.gz", "browser_download_url": "https://gitee.com/attachments/v0.1.10.1.tar.gz"},
                  {"name": "QPlay-0.1.10.1-debug.apk", "browser_download_url": "https://gitee.com/attachments/QPlay-0.1.10.1-debug.apk"},
                  {"name": "QPlay-0.1.10.1.apk", "browser_download_url": "https://gitee.com/attachments/QPlay-0.1.10.1.apk"}
                ]
              },
              {
                "tag_name": "v0.1.9",
                "assets": [
                  {"name": "QPlay-0.1.9.apk", "browser_download_url": "https://gitee.com/attachments/QPlay-0.1.9.apk"}
                ]
              }
            ]
        """.trimIndent()
        val logs = logs()
        val releases = GiteeApiSource { logs.add(it) }.parseReleases(JSONArray(json))
        assertEquals(2, releases.size)
        val max = VersionComparator.max(releases)
        assertEquals("0.1.10.1", max?.versionName)
        assertEquals("https://gitee.com/attachments/QPlay-0.1.10.1.apk", max?.apkUrl)
        // sha256 一律按 fork 基址拼（GiteeApiSource.RAW_BASE_URL，0.2.1 起为 deku772/QPlay）。
        assertEquals(
            "https://gitee.com/deku772/QPlay/raw/master/releases/QPlay-0.1.10.1.apk.sha256",
            max?.sha256Url
        )
    }

    @Test
    fun `release without exact asset is skipped`() {
        val json = """
            [
              {
                "tag_name": "v0.1.10.1",
                "assets": [
                  {"name": "QPlay-0.1.10.1-debug.apk", "browser_download_url": "https://gitee.com/attachments/debug.apk"}
                ]
              }
            ]
        """.trimIndent()
        val logs = logs()
        val releases = GiteeApiSource { logs.add(it) }.parseReleases(JSONArray(json))
        assertTrue(releases.isEmpty())
        assertTrue(logs.any { it.contains("无精确资产") })
        assertNull(VersionComparator.max(releases))
    }

    @Test
    fun `missing tag or assets are skipped`() {
        val json = """
            [
              {"tag_name": "", "assets": [{"name": "QPlay-.apk", "browser_download_url": "u"}]},
              {"tag_name": "v0.1.9"},
              {"name": "not a release"}
            ]
        """.trimIndent()
        val logs = logs()
        assertTrue(GiteeApiSource { logs.add(it) }.parseReleases(JSONArray(json)).isEmpty())
    }
}

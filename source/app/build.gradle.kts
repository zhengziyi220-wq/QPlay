import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmOptions
import java.util.Properties
import java.io.FileInputStream
import java.io.InputStreamReader
// 顶层 `java` 被 Gradle 扩展名遮蔽：java.util.zip / java.io 的全限定名无法解析，
// 必须显式 import 这些 JDK 类后用短名（否则末尾的 dex 注入任务编译不过）。
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.FileOutputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.Adler32
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

// 轻量 JSON 校验（构建期用，避免把坏的身份文件打进 APK）。只验语法合法性，不校验字段语义——
// 字段语义由运行时的 IdentityAssets.parse 负责，这里只兜「文件被改坏/编码损坏/截断」这类问题。
fun identityJsonValidator(text: String) {
    var i = 0
    val n = text.length
    fun skipWs() { while (i < n && text[i].isWhitespace()) i++ }
    fun expect(s: String) {
        if (i + s.length > n || text.substring(i, i + s.length) != s) throw IllegalArgumentException("非法字面量")
        i += s.length
    }
    fun parseString() {
        i++
        while (i < n) {
            val c = text[i]
            if (c == '"') { i++; return }
            if (c == '\\') {
                i++
                if (i >= n) throw IllegalArgumentException("字符串转义不完整")
                when (text[i]) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> i++
                    'u' -> { i++; repeat(4) { if (i >= n) throw IllegalArgumentException("unicode 转义不完整"); i++ } }
                    else -> throw IllegalArgumentException("非法转义")
                }
            } else i++
        }
        throw IllegalArgumentException("字符串未闭合")
    }
    fun parseNumber() {
        if (i < n && text[i] == '-') i++
        var saw = false
        while (i < n && text[i].isDigit()) { i++; saw = true }
        if (i < n && text[i] == '.') { i++; while (i < n && text[i].isDigit()) i++ }
        if (i < n && (text[i] == 'e' || text[i] == 'E')) {
            i++
            if (i < n && (text[i] == '+' || text[i] == '-')) i++
            while (i < n && text[i].isDigit()) i++
        }
        if (!saw) throw IllegalArgumentException("数字不合法")
    }
    fun parseValue() {
        skipWs()
        if (i >= n) throw IllegalArgumentException("意外结尾")
        when (text[i]) {
            '{' -> { i++; skipWs(); if (i < n && text[i] == '}') { i++; return }; while (true) { skipWs(); if (i >= n || text[i] != '"') throw IllegalArgumentException("对象键必须是字符串"); parseString(); skipWs(); if (i >= n || text[i] != ':') throw IllegalArgumentException("缺少冒号"); i++; parseValue(); skipWs(); if (i < n && text[i] == ',') { i++; continue }; if (i < n && text[i] == '}') { i++; return }; throw IllegalArgumentException("对象结束符不对") } }
            '[' -> { i++; skipWs(); if (i < n && text[i] == ']') { i++; return }; while (true) { parseValue(); skipWs(); if (i < n && text[i] == ',') { i++; continue }; if (i < n && text[i] == ']') { i++; return }; throw IllegalArgumentException("数组结束符不对") } }
            '"' -> parseString()
            't' -> expect("true")
            'f' -> expect("false")
            'n' -> expect("null")
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("非法字符 '${text[i]}'")
        }
    }
    parseValue()
    skipWs()
    if (i != n) throw IllegalArgumentException("JSON 后有多余内容")
}

plugins {
    id("com.android.application")
    kotlin("android")
}

// Single source of truth for the BYD HUD gate's package allowlist.
//
// BydStandaloneHudOutput used to carry these as a Kotlin literal, so when this fork changed
// `applicationId` the gate kept testing the upstream package names and Channel A could never
// pass on this build — see the 2026-10-22 BYD diagnostics review. The list now lives here,
// is injected into BuildConfig, and release builds fail if the two drift apart.
//
// Debug variants are deliberately absent: they are never installed in a car, so the gate must
// keep refusing them (`com.qplay.app.debug` is not a release identity).
//
// A Set because this list is only ever membership-tested; `distinct()` keeps a stray duplicate from
// reaching BuildConfig, where it would be invisible.
val bydHudAllowedPackages = setOf(
    "com.andrerinas.headunitrevived",
    "com.shihab.diplay",
    "com.andrerinas.headunitrevived.bydhudtest",
    "com.shihab.diplay.hudtest",
    "com.qplay.app",
)

// ---- 双版本构建（iCAR03，2026-11-17）----
// 浮窗版 / 全屏版只差清单里的一个静态属性 `resizeableActivity`，运行时切不了，所以按构建开关出两个包：
//   • 默认（不带参数）      → 全屏版：resizeableActivity=false，ROM 给全屏容器，开发以它为主；
//   • `-Pfloating=true`    → 浮窗版：resizeableActivity=true，ROM 把它停靠成窗口（原仓库行为，可保留底部栏）。
// 产物名自动带 _floating 后缀，避免两个包互相覆盖。
val floatingWindow = (findProperty("floating") as String?)?.toBoolean() ?: false
val windowResizeable = if (floatingWindow) "true" else "false"
// 老车机版开关：-Plow=true 把 minSdk 降到 15（Android 4.0.3+），并额外覆写
// contract 库的 minSdk。和 floating 一样在 master 上直接编，保证带上最新特性，
// 不再依赖落后的 low-version 分支（那条分支停在 0.5.8）。
val lowEndBuild = (findProperty("low") as String?)?.toBoolean() ?: false
// Robolectric 的 android-all 本地预置目录：本机 Java 直连下载 android-all 的 SSL 不通，
// jar 先由 scripts/fetch-robolectric-deps.sh 用 curl 拉到 app/robolectric-deps/（gitignore，
// 不入库）；目录里有 jar 就自动离线用。QPLAY_ROBOLECTRIC_DEPS 可覆盖目录位置（旧机制保留）。
val robolectricDepsDir: File? = System.getenv("QPLAY_ROBOLECTRIC_DEPS")?.let { file(it) }
    ?: file("robolectric-deps").takeIf { dir ->
        dir.listFiles()?.any {
            it.name.startsWith("android-all-instrumented-") && it.extension == "jar"
        } == true
    }

// ---- minSdk 语义（单一事实源，勿在各处再写裸数字）----
//   github flavor（默认分发）: 16（Android 4.1+）—— 安装下限，覆盖老车机；
//   playstore flavor        : 21（Android 5.0+）—— 商店渠道下限（multidex/profile 等更省心）；
//   -Plow=true 老车机版      : 15（Android 4.0.3+），覆写上面两个 flavor（见 productFlavors），
//                             否则 -Plow + playstore 会静默产出 minSdk 21 的「老车机版」。
// 注意 minSdk 只是「能装」下限，不是功能支持基线：CarPlay 有线 native 定 API 24、
// 整体功能基线 Android 7.0+，低版本靠运行时探测降级（见 defaultConfig 里 ndk 注释）。
val baseMinSdk = if (lowEndBuild) 15 else 16
val playstoreMinSdk = if (lowEndBuild) 15 else 21
// 显式放行未签名 release（fork 自行补签等场景）：-PallowUnsignedRelease=true。
// 默认 false —— release 无密钥必须构建失败，绝不静默产出装不上的未签名包。
val allowUnsignedRelease = (findProperty("allowUnsignedRelease") as String?)?.toBoolean() ?: false
val overrideLibraries = buildString {
    append("rikka.shizuku.provider, rikka.shizuku.api, rikka.shizuku.shared, rikka.shizuku.aidl, com.topjohnwu.superuser, io.github.gcbond.openhc.platform, androidx.profileinstaller")
    if (lowEndBuild) append(", com.andrerinas.openheadunit.contract")
}

android {
    compileSdk = 36
    namespace = "com.andrerinas.openheadunit"

    buildFeatures {
        buildConfig = true
        aidl = true // needed for shizuku
    }

    val copyRootAssets = tasks.register<Copy>("copyRootAssets") {
        // CHANGELOG.md is the English default; the About screen picks a locale-specific
        // CHANGELOG-<lang>[-<COUNTRY>].md when one exists. CHANGELOG-UPSTREAM.md holds the
        // inherited DiAuto / Open Headunit history and is deliberately not shipped.
        from(
            "${project.rootDir}/CHANGELOG.md",
            "${project.rootDir}/CHANGELOG-zh.md",
            "${project.rootDir}/CHANGELOG-zh-TW.md",
            "${project.rootDir}/LICENSE"
        )
        into("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
    }

    val validateIdentityJson = tasks.register("validateIdentityJson") {
        val identityFile = file("src/main/assets/openhc-identity.json")
        inputs.file(identityFile)
        doLast {
            val f = identityFile
            check(f.exists()) { "缺少身份文件 $f" }
            val text = f.readText()
            check(text.length <= 64 * 1024) { "身份文件过大（超过 64KB），不像身份参数" }
            identityJsonValidator(text)
        }
    }

    // Scan available locales at configuration time and store as BuildConfig field
    val resDir = file("src/main/res")
    val availableLocales = resDir.listFiles { file ->
        file.isDirectory && file.name.startsWith("values-") &&
        // Filter out non-language qualifiers (night mode, screen size, etc.)
        !file.name.contains("night") &&
        !file.name.contains("land") &&
        !file.name.contains("port") &&
        !file.name.matches(Regex("values-[whsml]\\d+.*")) &&
        !file.name.matches(Regex("values-v\\d+")) &&
        // Check that it contains strings.xml (actual translation)
        file.resolve("strings.xml").exists()
    }?.map { dir ->
        // Extract locale code from directory name (e.g., "values-es" -> "es", "values-pt-rBR" -> "pt-rBR")
        dir.name.removePrefix("values-")
    }?.sorted() ?: emptyList()

    println("Detected available locales: $availableLocales")

    sourceSets {
        getByName("main") {
            assets.srcDirs("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
        }
    }

    tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
        dependsOn(copyRootAssets)
        dependsOn(validateIdentityJson)
    }

    tasks.configureEach {
        if (name.contains("lint", ignoreCase = true)) {
            dependsOn(copyRootAssets)
        }
    }

    defaultConfig {
        // QPlay installs as its own package so it can sit alongside DiAuto / DiPlay.
        applicationId = "com.qplay.app"
        // 见文件头 baseMinSdk 说明：github=16 / low=15，playstore 在 flavor 里覆写为 21。
        minSdk = baseMinSdk
        targetSdk = 36
        versionCode = 128
        versionName = "0.12.3"
        setProperty(
            "archivesBaseName",
            if (lowEndBuild) "QPlay-${versionName}-low"
            else if (floatingWindow) "QPlay-${versionName}_floating"
            else "QPlay-${versionName}"
        )
        // 清单里 application / 投屏页的 resizeableActivity 都取这个占位符（见文件头部说明）。
        manifestPlaceholders["windowResizeable"] = windowResizeable
        manifestPlaceholders["overrideLibraries"] = overrideLibraries
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        multiDexEnabled = true
        // lwIP 用户态协议栈（有线 CarPlay 免 VPN）：双 ABI 与现有 jniLibs 一致。
        // native 平台定 API 24（CarPlay 有线目标 Android 7+）；更低版本加载失败时
        // 运行时回退旧 TUN 路径，见 LwipNative.available。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_PLATFORM=android-24"
            }
        }
        vectorDrawables.useSupportLibrary = true

        // Store available locales in BuildConfig for runtime access
        // This is scanned at build time from values-XX directories
        buildConfigField("String", "AVAILABLE_LOCALES", "\"${availableLocales.joinToString(",")}\"")
        // QPlay replaces the phone protocol with ICCOA CarLink (Xiaomi CarWith), so the Android
        // Auto half of the codebase is dead weight at runtime. This flag lets the shared code —
        // chiefly AapService, which QPlay keeps only as the foreground keep-alive — skip the
        // AA-only side effects: the car-mode UI switch, the media-key hijack, and the one that
        // actually breaks the link, grabbing the WiFi Direct group and local hotspot that the
        // ICCOA SDK needs for its own data channel.
        buildConfigField("boolean", "ICCOA_ONLY", "true")

        // The BYD HUD allowlist, comma separated. Read by BydStandaloneHudOutput.
        buildConfigField(
            "String",
            "BYD_HUD_ALLOWED_PACKAGES",
            "\"${bydHudAllowedPackages.distinct().joinToString(",")}\"",
        )
    }

    // lwIP 用户态协议栈（libqplay_lwip.so）需要 NDK；固定版本保证可复现构建。
    ndkVersion = "28.1.13356709"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    flavorDimensions.add("distribution")
    productFlavors {
        create("playstore") {
            dimension = "distribution"
            // 商店渠道下限 21；-Plow 时降到 15（与 github 一致），不静默失效。
            minSdk = playstoreMinSdk
        }
        create("github") {
            dimension = "distribution"
            // 显式写明，不靠 defaultConfig 隐式继承：16，-Plow 时 15。
            minSdk = baseMinSdk
        }
    }

    signingConfigs {
        getByName("debug") {
            // storeFile = file("../keystore.jkc")
            // storePassword = property("HEADUNIT_KEYSTORE_PASSWORD") as String
            // keyAlias = property("HEADUNIT_KEYSTORE_ALIAS") as String
            // keyPassword = property("HEADUNIT_KEYSTORE_PASSWORD") as String
        }
        create("release") {
            val defaultStoreFile = when {
                rootProject.file("headunit-release-key.jks").exists() -> rootProject.file("headunit-release-key.jks")
                file("../headunit-release-key.jks").exists() -> file("../headunit-release-key.jks")
                else -> null
            }
            if (defaultStoreFile != null) {
                storeFile = defaultStoreFile
            }
            keyAlias = "headunit-revived"

            val keyfile = rootProject.file("key.properties")
            val signingPropsFile = rootProject.file("secrets.properties")

            if (keyfile.exists()) {
                val keyprops = Properties()
                // 显式按 UTF-8 解码：Properties.load(InputStream) 用 ISO-8859-1，
                // storeFile 含非 ASCII 目录（如中文 home 路径）时会被静默解成乱码 → 无签名产物。
                InputStreamReader(FileInputStream(keyfile), Charsets.UTF_8)
                    .use { s -> keyprops.load(s) }

                // key.properties lives at the repo root, so resolve a relative storeFile
                // against the root project too — `file(...)` would resolve it against the
                // `app` module directory and silently produce an UNSIGNED release APK.
                if (keyprops.containsKey("storeFile")) {
                    val declared = keyprops.getProperty("storeFile")
                    val candidates = listOf(rootProject.file(declared), file(declared))
                    storeFile = candidates.firstOrNull { it.exists() } ?: candidates.first()
                }
                if (keyprops.containsKey("storePassword")) storePassword = keyprops.getProperty("storePassword")
                if (keyprops.containsKey("keyAlias")) keyAlias = keyprops.getProperty("keyAlias")
                if (keyprops.containsKey("keyPassword")) keyPassword = keyprops.getProperty("keyPassword")
            } else if (signingPropsFile.exists()) {
                val props = Properties()
                InputStreamReader(FileInputStream(signingPropsFile), Charsets.UTF_8)
                    .use { s -> props.load(s) }

                storePassword = props.getProperty("HEADUNIT_KEYSTORE_PASSWORD")
                keyPassword = props.getProperty("HEADUNIT_KEY_PASSWORD")
            } else {
                val envStorePass = System.getenv("HEADUNIT_KEYSTORE_PASSWORD") ?: (project.findProperty("HEADUNIT_KEYSTORE_PASSWORD") as? String)
                val envKeyPass = System.getenv("HEADUNIT_KEY_PASSWORD") ?: (project.findProperty("HEADUNIT_KEY_PASSWORD") as? String)
                if (envStorePass != null) storePassword = envStorePass
                if (envKeyPass != null) keyPassword = envKeyPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-project.txt"
            )

            val relConfig = signingConfigs.getByName("release")
            // 只挂「完整」的签名配置（四项齐全且 keystore 存在）。半套配置
            // （如只有 storeFile、缺密码）绝不挂：挂了 AGP 打包期会自行尝试签名并
            // 以指向不明的错误失败，且与 -PallowUnsignedRelease=true 互斥——用户已
            // 显式放行未签名，AGP 却仍拿半套材料去签，注入任务根本走不到。
            // 不完整时不挂 signingConfig，package 产出未签名包，再由文件末尾
            // verifyReleaseSigning 决定：默认打包前明确失败；显式
            // -PallowUnsignedRelease=true 才放行未签名产物（注入后仍未签名）。
            // 签名齐全时 allowUnsignedRelease 不生效，照常签名（它只是「缺失时
            // 的放行开关」，不是「强制未签名」）。
            val relSigningComplete = relConfig.storeFile != null &&
                relConfig.storeFile!!.exists() &&
                !relConfig.storePassword.isNullOrBlank() &&
                !relConfig.keyAlias.isNullOrBlank() &&
                !relConfig.keyPassword.isNullOrBlank()
            if (relSigningComplete) {
                signingConfig = relConfig
            }
        }

        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    packaging {
        resources {
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/license.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/notice.txt"
            excludes += "META-INF/ASL2.0"
            excludes += "META-INF/*.kotlin_module"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // 布局单测（HomeLandscapeLayoutTest）要 inflate 真布局。
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // 主机单测走 loopback 转发；部分主机 IPv6 双栈 accept 异常，固定 IPv4。
            it.systemProperty("java.net.preferIPv4Stack", "true")
            // CI 单测门禁排除开关转发：命令行 -Dqplay.test.skipUdpLoopback=true
            // 只到 Gradle daemon，必须显式转发到单测 JVM，
            // LwipCarPlayTransportTest.udpForwardingBothWaysAndEgress 才靠它
            // Assume 跳过（真 UDP loopback，沙箱/CI 禁 UDP 时超时红）。
            // 不传时不设该属性，本地默认照常跑该用例。
            System.getProperty("qplay.test.skipUdpLoopback")?.let { value ->
                it.systemProperty("qplay.test.skipUdpLoopback", value)
            }
            // android-all 本地预置（见文件上方 robolectricDepsDir）：有预置就离线跑，
            // 没有则保持 Robolectric 默认在线下载（CI/能直连的机器不受影响）。
            robolectricDepsDir?.let { dir ->
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty("robolectric.dependency.dir", dir.absolutePath)
            }
            // GiteeApiSourceTest 跑 SDK 36（@Config 显式钉 = targetSdk），其 android-all
            // 要求单测 JVM 为 Java 21+，而 daemon 被 gradle-daemon-jvm.properties 钉在 17，
            // test worker 默认跟随 daemon。本机装有 JDK 21 时把单测 JVM 切到 21；
            // 没有 JDK 21 的机器保持默认（该测试会以「Android SDK 36 requires Java 21」
            // 明确失败，属环境限制，不是代码问题）。
            extensions.getByType(JavaToolchainService::class.java)
                .launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
                .orNull?.let { launcher -> it.javaLauncher.set(launcher) }
            // SDK 36 的 android-all 在 Java 21 上还要穿透模块封装：ApplicationSharedMemory
            // 经 Robolectric 的 FileDescriptorInterceptor 反射 jdk.internal.access.SharedSecrets，
            // 不 add-exports 会在 beforeTest 直接抛 IllegalAccessException（真跑验证）。
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
            )
        }
    }

    lint {
        abortOnError = false
        disable += "PackagedPrivateKey"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
        // 2026-12-03: 源文件统一 UTF-8（CarLifeManager.kt 原为 GBK，混合编码会让中文注释/文案乱码）。
        encoding = "UTF-8"
    }

    kotlinOptions {
        (this as KotlinJvmOptions).let {
            it.jvmTarget = "1.8"
            // CarPlay 协议栈（wheelplay）里 media/OpusEncoder 用了 ByteArray.toHexString()，
            // 属于 Kotlin 的实验性 stdlib API，不显式 opt-in 会直接编译失败（2026-12-03）。
            it.freeCompilerArgs = listOf("-opt-in=kotlin.ExperimentalStdlibApi")
        }
    }

    applicationVariants.all {
        val variant = this
        variant.outputs
            .map { it as com.android.build.gradle.internal.api.BaseVariantOutputImpl }
            .forEach { output ->
                // 2026-12-05：产物名统一用 QPlay（不再带 applicationId / miauto），
                // debug 的 versionName 本身已带 "-debug" 后缀，这里不再重复追加。
                var outputFileName = "QPlay-${variant.versionName}.apk"
                if(variant.buildType.name == "release") {
                    outputFileName = "QPlay-${variant.versionName}.apk"
                }
                // 低安卓版 / 浮窗版与全屏版同版本号，靠后缀区分，避免互相覆盖。
                if (lowEndBuild) {
                    outputFileName = outputFileName.removeSuffix(".apk") + "-low.apk"
                }
                if (floatingWindow) {
                    outputFileName = outputFileName.removeSuffix(".apk") + "_floating.apk"
                }
                output.outputFileName = outputFileName
            }
    }
}

// Static launcher shortcuts carry android:targetPackage as a *literal* string: manifest
// placeholders are not substituted outside AndroidManifest.xml, and @string/... cannot be
// used either because ShortcutParser resolves that attribute against the system Resources.
// A literal that no longer matches the variant's applicationId compiles and packages
// perfectly well, yet every long-press menu entry silently does nothing at runtime
// ("ActivityNotFoundException: Shortcut could not be started"). Fail the build on drift.
androidComponents {
    onVariants { variant ->
        val applicationId = variant.applicationId.get()
        // A release identity that is absent from the HUD allowlist silently disables Channel A
        // on hardware where every other gate passes, and nothing at runtime can explain why.
        //
        // Debug variants are exempt from the allowlist itself (they are not meant to pass the gate),
        // but not from this failure: `onVariants` runs while the module is configured, so every
        // variant is checked and a mismatch stops `assembleGithubDebug` too. That is the intent -
        // an unmapped applicationId is a packaging bug in whichever variant asks for it.
        if (variant.buildType == "release" && applicationId !in bydHudAllowedPackages) {
            throw GradleException(
                "applicationId \"$applicationId\" is missing from bydHudAllowedPackages in " +
                    "app/build.gradle.kts. The BYD HUD gate would reject every release build " +
                    "of this variant even on supported firmware."
            )
        }
        if (variant.buildType != "debug") return@onVariants
        val shortcuts = file("src/debug/res/xml/shortcuts.xml")
        if (!shortcuts.exists()) return@onVariants
        val expected = applicationId
        val mismatched = Regex("android:targetPackage=\"([^\"]+)\"")
            .findAll(shortcuts.readText())
            .map { it.groupValues[1] }
            .filter { it != expected }
            .toSet()
        if (mismatched.isNotEmpty()) {
            throw GradleException(
                "src/debug/res/xml/shortcuts.xml targets $mismatched but the " +
                    "${variant.name} applicationId is \"$expected\". Static shortcuts " +
                    "would launch nothing; update the android:targetPackage literals."
            )
        }
    }
}

dependencies {
    // ★ ICCOA CarLink 车机端 SDK（小米 CarWith）分两步引入：
    //   编译期用 stubs/icar-sdk-stubs.jar（纯签名存根，compileOnly 不进 APK）；
    //   运行期把 SDK dex 作为 classesN.dex 追加进 APK —— 见文件末尾 injectIccoaDex 任务。
    //   AGP 不消费 .dex 依赖，故不能写成 implementation(files("libs/icar-sdk.dex"))。
    compileOnly(files("stubs/icar-sdk-stubs.jar"))

    // ★ ICCOA SDK 运行期依赖：SDK 内部用 Room 维护「信任设备(Peer)」表与跨进程失效。
    //   已用 dex 解析器确认注入的 icar-sdk.dex 里 androidx/room/* 的【定义数 = 0】（只有引用），
    //   缺这个依赖会在 SDK 首次访问 Peer 库时抛 NoClassDefFoundError，使 init/广播链路中断。
    //   2.4.3 与已验证的旧 poc 工程一致，且本机 Gradle 缓存已有（可离线构建）。
    implementation("androidx.room:room-runtime:2.4.3")
    implementation("androidx.profileinstaller:profileinstaller:1.4.0")

    implementation("com.google.protobuf:protobuf-java:3.25.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.startup:startup-runtime:1.1.1")
    // ViewModel and LiveData
    implementation("androidx.lifecycle:lifecycle-extensions:2.2.0")

    // KTX
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")

    implementation(project(":contract"))

    // ★ HiCar 第三种连接方式（OpenHC，AGPL-3.0）：见 settings.gradle.kts 的 includeBuild。
    //   只依赖安卓适配层，协议核心 core:* 由它 api 传递进来。
    implementation("com.qplay:openhc-platform")
    implementation("com.qplay:openhc-session")

    // ── CarPlay 接收端协议栈（2026-12-03 从 DiPlay / xcertplay 移植，GPL-3.0）───────────
    // bouncycastle：P-256 / Ed25519 / X25519 曲线运算，MFi 签名与 AirPlay 配对全靠它。
    //   系统自带的 JCA 在 Android 7 上缺 X25519，且 MFi 要求 NONEwithECDSA 的 raw 签名，
    //   自己实现容易踩 DER 编码的坑，直接用 BC 最稳。
    // jmdns：AirPlay 的 Bonjour/_airplay._tcp 与 _raop._tcp 服务公告 —— iPhone 靠 mDNS
    //   发现车机，没有它无线侧根本不会出现「CarPlay 可用」。
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.jmdns:jmdns:3.5.9")
    // Concentus：老 Android 没有 Opus 解码器时的纯 Java Opus 实现。
    //   与 CarPlay 的 Opus 能力探测（AudioCodecAvailability）配套；APK 体积增加约 300 KB。
    implementation("io.github.jaredmdobson:concentus:1.0.2")

    // Multidex
    implementation("androidx.multidex:multidex:2.0.1")

    // Navigation Component
    implementation("androidx.navigation:navigation-fragment-ktx:2.3.5")
    implementation("androidx.navigation:navigation-ui-ktx:2.3.5")

    // Glide for image/GIF loading (custom loading screen)
    implementation("com.github.bumptech.glide:glide:4.16.0")

    // ZXing for QR Code generation
    implementation("com.google.zxing:core:3.5.3")

    // Shizuku for root / shell access
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.topjohnwu.libsu:core:6.0.0")

    // CarLife SDK 依赖（百度 Apollo 开源，Apache-2.0）
    // 2026-12-03：排除 libs/ 里的 bcprov-jdk15-146.jar（2011 年的老包，没有 X25519 /
    // Ed25519 / ChaCha20-Poly1305）—— CarPlay 协议栈的 AirPlay 配对必须用新版
    // bcprov-jdk18on，两者类名完全重叠，不排除会直接 duplicate class 构建失败。
    implementation(fileTree("libs") { include("*.jar"); exclude("bcprov-*.jar") })
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.topjohnwu.libsu:core:6.0.0")
}

// =====================================================================
// ICCOA CarLink SDK dex 注入 + 重签（让 assemble*Debug / assemble*Release 直接产出完整可装 APK）
//
//   AGP 不消费 .dex 文件依赖（implementation/runtimeOnly files("*.dex") 都不会进 APK），
//   所以打包完成后把 SDK dex 作为下一个 classesN.dex 追加进 APK，再 zipalign + 重签。
//   debug 变体沿用默认 debug keystore；release 变体用 key.properties 里的发布密钥
//   （改 zip 会作废 AGP 的签名，所以两者都必须重签）。
//   纯 java.util.zip 实现，不依赖外部脚本。
// =====================================================================
val sdkDex = file("libs/icar-sdk.dex")

/**
 * API < 26 兼容补丁（三部分，均在 D8 重写之前完成）：
 *
 * 一）java.util.Base64：SDK dex 的 CarVerificationData.build() 调用
 *     getEncoder()/getDecoder()，API 24 老车机（alps MT8665_65_P）NoClassDefFoundError。
 *     字符串池**等长**替换，指向 app dex 里的 com.qplay.aB64xx：
 *       Ljava/util/Base64;         (18 B) -> Lcom/qplay/aB64xx;         (18 B)
 *       Ljava/util/Base64$Encoder; (26 B) -> Lcom/qplay/aB64xx$Encoder; (26 B)
 *       Ljava/util/Base64$Decoder; (26 B) -> Lcom/qplay/aB64xx$Decoder; (26 B)
 *     不能靠 app 源码定义 java.util.Base64 —— D8 认为与 android.jar 重复而丢弃。
 *
 * 二）java.lang.Byte.toUnsignedInt(B)I：API 26 才有，AOAPreambleBuilder.encodeVersion /
 *     ProtocolParser.parseVersionToString 共 4 处调用，API 24 车机 NoSuchMethodError。
 *     见 redirectByteToUnsignedInt()：只改那一个 method_id 的 class_idx（2 字节），
 *     重定向到已存在的 aB64xx type_id。**不能**全量替换 "Ljava/lang/Byte;" 字符串——
 *     该描述符还被 Guava Bytes$ByteArrayAsList.get()/set() 与 protobuf
 *     ByteString$AbstractByteIterator.next() 的 proto 签名共用，改了会污染返回类型，
 *     ART verifier 拒载整个 dex。
 *
 * 三）ShareLinkService.startServices() 里的 startAOAConnectManager() 调用：
 *     32 位 Android ≤6 的 libc 没有 __aeabi_memcpy 等符号（LIBC_N 节点，API 24 才引入），
 *     libusbio.so dlopen 必抛 UnsatisfiedLinkError，而 onBind → startServices →
 *     startAOAConnectManager → AOAConnectManager.init → AOAHostSetup.init →
 *     UsbNative.<clinit> 全链无 try/catch → 启动即崩（GitHub issue #1）。
 *     见 patchAoaStartupCall()：把这条 invoke-direct 定点换成 6×nop，AOA 初始化
 *     改由 app 侧 AoaStartupGuard 在探测 libusbio 可加载后反射补调；加载失败则
 *     永久跳过（无线 CarLink 不受影响）。startAOAConnectManager 是 SDK dex 内
 *     **有定义**的私有方法，不能走 class_idx 重定向（会破坏 class_data 定义一致性），
 *     只能 NOP 调用点。
 *
 * 三步都不改变任何 DEX 偏移；最后统一重算 header 校验，再交给 D8 重写
 * （等长替换会打乱 string_ids 升序，D8 会自动重排所有 id 表）。
 */
fun patchSdkDex(bytes: ByteArray): ByteArray {
    val replacements = listOf(
        "Ljava/util/Base64;\u0000" to "Lcom/qplay/aB64xx;\u0000",
        "Ljava/util/Base64\$Encoder;\u0000" to "Lcom/qplay/aB64xx\$Encoder;\u0000",
        "Ljava/util/Base64\$Decoder;\u0000" to "Lcom/qplay/aB64xx\$Decoder;\u0000"
    )
    var out = bytes
    replacements.forEach { (from, to) ->
        require(from.length == to.length) { "DEX 替换必须等长: $from -> $to" }
        val f = from.toByteArray(Charsets.UTF_8)
        val t = to.toByteArray(Charsets.UTF_8)
        // 只替换 MUTF-8 字符串池中「长度前缀 + 内容 + NUL」完整项，避免误伤别的字节序列。
        var idx = 0
        var count = 0
        while (true) {
            val pos = indexOfBytes(out, f, idx)
            if (pos < 0) break
            t.copyInto(out, pos)
            count++
            idx = pos + f.size
        }
        if (count == 0) throw GradleException("SDK dex 未找到预期描述符: $from（SDK 版本变了？）")
    }
    // API 26: Byte.toUnsignedInt -> aB64xx.toUnsignedInt（定点改 method_id 的 class_idx）。
    // 必须在重算校验之前做，method_ids 位于 byte[0x20:] 范围内。
    redirectByteToUnsignedInt(out)
    // API < 26: WifiP2pService.initialize() 里的 invoke-virtual Channel.close()V
    // 在 Android 7.1.2 (API 25) 上抛 NoSuchMethodError（close() 是 API 26 才加入
    // WifiP2pManager.Channel 的），而 SDK 的 try/catch(Exception) 捕不住 Error ——
    // 无线 CarPlay 创建组时直接崩。定点把这条 6 字节指令换成 const/4 v0,0 + nop：
    // 旧 Channel 对象丢弃（SDK 紧接着用 mP2pManager.initialize 重建 channel）。
    // 只改指令字节，不动任何 id 表 → 零偏移变化。
    patchWifiP2pChannelClose(out)
    // 32 位 Android ≤6：libusbio.so 加载失败时 AOA 初始化链启动即崩（issue #1）。
    // NOP 掉 startServices 里唯一的 startAOAConnectManager() 调用，改由 app 侧守护补调。
    patchAoaStartupCall(out)
    // DEX header 校验：signature = SHA1(byte[0x20:])，checksum = adler32(byte[0x0C:])。
    // checksum 范围覆盖 signature 字段本身 —— 必须先写 signature 再算 checksum，顺序反了会校验失败。
    val sha = MessageDigest.getInstance("SHA-1")
    sha.update(out, 0x20, out.size - 0x20)
    sha.digest().copyInto(out, 0x0C)
    val adler = Adler32()
    adler.update(out, 0x0C, out.size - 0x0C)
    val cs = adler.value.toInt()
    out[8] = (cs and 0xFF).toByte()
    out[9] = ((cs ushr 8) and 0xFF).toByte()
    out[10] = ((cs ushr 16) and 0xFF).toByte()
    out[11] = ((cs ushr 24) and 0xFF).toByte()
    // 自检：按 ART 的校验规则复算一遍，防止 header 顺序再写错导致老车机拒载 dex。
    val check = Adler32()
    check.update(out, 0x0C, out.size - 0x0C)
    require(check.value.toInt() == cs) { "SDK dex checksum 自检失败" }
    return out
}

fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
    if (needle.isEmpty()) return from
    var i = from
    while (i + needle.size <= haystack.size) {
        var j = 0
        while (j < needle.size && haystack[i + j] == needle[j]) j++
        if (j == needle.size) return i
        i++
    }
    return -1
}

// --- 最小 DEX 表读取（只用到 header / string_ids / type_ids / method_ids）---
fun dexU16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

fun dexU32(b: ByteArray, o: Int): Long =
    (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
        ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

fun dexUleb(b: ByteArray, o: Int): Pair<Long, Int> {
    var v = 0L
    var s = 0
    var p = o
    while (true) {
        val x = b[p].toInt() and 0xFF
        p++
        v = v or ((x and 0x7F).toLong() shl s)
        if (x and 0x80 == 0) break
        s += 7
    }
    return v to p
}

/** 读 string_ids[i] 指向的 MUTF-8 字符串；只比较 ASCII 类型描述符/方法名。 */
fun dexString(b: ByteArray, strOff: Int, i: Int): String {
    val o = dexU32(b, strOff + 4 * i).toInt()
    val (n, p) = dexUleb(b, o)
    return String(b, p, n.toInt(), Charsets.US_ASCII)
}

/**
 * 把 SDK dex 里「Ljava/lang/Byte;->toUnsignedInt(B)I」的 method_id 定点重定向到
 *「Lcom/qplay/aB64xx;->toUnsignedInt(B)I」。
 *
 * 为什么只改 class_idx：
 *  - 4 处调用点（AOAPreambleBuilder.encodeVersion ×2、ProtocolParser.parseVersionToString ×2）
 *    共享同一个 method_id，改 1 项即全覆盖；
 *  - 「Ljava/lang/Byte;」字符串还被 Guava / protobuf 的 proto 签名引用，全量替换会污染
 *    方法声明返回类型 → ART verifier 拒载（比 0.3.9 的 string_ids 乱序更隐蔽）；
 *  - 只覆写 method_ids 项的 2 字节 class_idx，不动字符串池/proto/code，DEX 偏移零变化。
 *
 * aB64xx 的 type_id 由上面的 Base64 字符串替换引入（原 Base64 method_id 已指向它），
 * 因此这里无需新增任何表项，直接复用该 type_idx。
 */
fun redirectByteToUnsignedInt(out: ByteArray) {
    val strOff = dexU32(out, 0x3C).toInt()
    val strSize = dexU32(out, 0x38).toInt()
    val typeOff = dexU32(out, 0x44).toInt()
    val typeSize = dexU32(out, 0x40).toInt()
    val methOff = dexU32(out, 0x5C).toInt()
    val methSize = dexU32(out, 0x58).toInt()

    var shimStr = -1
    var byteStr = -1
    var nameStr = -1
    for (i in 0 until strSize) {
        when (dexString(out, strOff, i)) {
            "Lcom/qplay/aB64xx;" -> shimStr = i
            "Ljava/lang/Byte;" -> byteStr = i
            "toUnsignedInt" -> nameStr = i
        }
    }
    if (shimStr < 0) throw GradleException("SDK dex 缺少 aB64xx 字符串：Base64 替换未生效？")
    if (byteStr < 0 || nameStr < 0)
        throw GradleException("SDK dex 缺少 Byte/toUnsignedInt 字符串（SDK 版本变了？重新评估此补丁）")

    var shimType = -1
    var byteType = -1
    for (i in 0 until typeSize) {
        val si = dexU32(out, typeOff + 4 * i).toInt()
        if (si == shimStr) shimType = i
        if (si == byteStr) byteType = i
    }
    if (shimType < 0) throw GradleException("SDK dex 缺少 aB64xx type_id")
    if (byteType < 0) throw GradleException("SDK dex 缺少 Ljava/lang/Byte; type_id")

    var patched = 0
    for (i in 0 until methSize) {
        val o = methOff + 8 * i
        if (dexU16(out, o) == byteType && dexU32(out, o + 4).toInt() == nameStr) {
            out[o] = (shimType and 0xFF).toByte()
            out[o + 1] = ((shimType ushr 8) and 0xFF).toByte()
            patched++
        }
    }
    if (patched == 0)
        throw GradleException("SDK dex 未找到 Byte.toUnsignedInt method_id（SDK 版本变了？）")
    logger.lifecycle(">>> SDK dex: $patched 个 Byte.toUnsignedInt 重定向到 aB64xx (type_idx=$shimType)")
}

/**
 * 把 WifiP2pService.initialize() 里唯一一条 invoke-virtual
 * Channel;->close()V（API 26+ 才有）定点改写为「const/4 v0, #+0 + 4×nop」：
 * 6 字节对 6 字节，v0（旧 Channel 对象）被清成 null，SDK 后续 iput 把 mChannel
 * 置空、紧接着 mP2pManager.initialize 重建 channel —— 与原逻辑（close 后置空）
 * 净效果一致，且不依赖 dex 里任何现成方法。
 * 曾经指向 Platform.checkGwtRpcEnabled（invoke-static），在 API 26+ 设备上因
 * 包可见性抛 IllegalAccessError（com.share.connect.wifip2p 访问不了
 * com.google.common.base 的 package-private 类），已废弃。
 * 只改指令字节，不动任何 id 表 → 全部偏移不变。
 * 定位全部按内容查表（class/name/proto 三元组），不硬编码 method_idx ——
 * SDK 换版本后若结构变化直接 GradleException 报错，不会静默打错字节。
 */
fun patchWifiP2pChannelClose(out: ByteArray) {
    val strOff = dexU32(out, 0x3C).toInt()
    val strSize = dexU32(out, 0x38).toInt()
    val typeOff = dexU32(out, 0x44).toInt()
    val typeSize = dexU32(out, 0x40).toInt()
    val protoOff = dexU32(out, 0x4C).toInt()
    val protoSize = dexU32(out, 0x48).toInt()
    val methOff = dexU32(out, 0x5C).toInt()
    val methSize = dexU32(out, 0x58).toInt()
    val classOff = dexU32(out, 0x64).toInt()
    val classSize = dexU32(out, 0x60).toInt()

    fun strIdx(s: String): Int {
        for (i in 0 until strSize) if (dexString(out, strOff, i) == s) return i
        return -1
    }
    val closeStr = strIdx("close")
    val initName = strIdx("initialize")
    val channelDesc = strIdx("Landroid/net/wifi/p2p/WifiP2pManager\$Channel;")
    val svcDesc = strIdx("Lcom/share/connect/wifip2p/WifiP2pService;")
    val shortyV = strIdx("V")
    require(closeStr >= 0 && initName >= 0 && channelDesc >= 0 &&
        svcDesc >= 0 && shortyV >= 0) {
        "SDK dex 缺少补丁所需字符串（SDK 版本变了？）"
    }

    fun typeIdx(desc: Int): Int {
        for (i in 0 until typeSize) if (dexU32(out, typeOff + 4 * i).toInt() == desc) return i
        return -1
    }
    val channelType = typeIdx(channelDesc)
    val svcType = typeIdx(svcDesc)
    val voidType = typeIdx(shortyV)
    require(channelType >= 0 && svcType >= 0 && voidType >= 0) {
        "SDK dex 缺少 Channel/WifiP2pService/V type_id"
    }

    // proto ()V：shorty="V"，返回 void，无参数（parameters_off 为 0/NO_INDEX）
    var voidProto = -1
    var protoCount = 0
    for (i in 0 until protoSize) {
        val o = protoOff + 12 * i
        if (dexU32(out, o).toInt() == shortyV && dexU32(out, o + 4).toInt() == voidType) {
            val params = dexU32(out, o + 8)
            if (params == 0L || params == 0xFFFFFFFFL) { voidProto = i; protoCount++ }
        }
    }
    require(protoCount == 1) { "SDK dex ()V proto_id 命中 $protoCount 个（SDK 版本变了？）" }

    // method_id_item：class_idx u16 | proto_idx u16 | name_idx u32
    fun findMethod(cls: Int, name: Int, proto: Int): List<Int> {
        val hits = mutableListOf<Int>()
        for (i in 0 until methSize) {
            val o = methOff + 8 * i
            if (dexU16(out, o) == cls && dexU16(out, o + 2) == proto && dexU32(out, o + 4).toInt() == name) {
                hits += i
            }
        }
        return hits
    }
    val closeIds = findMethod(channelType, closeStr, voidProto)
    val initIds = findMethod(svcType, initName, voidProto)
    require(closeIds.size == 1) { "SDK dex Channel.close method_id 命中 ${closeIds.size} 个（SDK 版本变了？）" }
    require(initIds.size == 1) { "SDK dex WifiP2pService.initialize method_id 命中 ${initIds.size} 个（SDK 版本变了？）" }
    val closeIdx = closeIds[0]
    val initIdx = initIds[0]

    // class_defs（32B）→ class_data → WifiP2pService.initialize 的 code_off
    var codeOff = -1
    for (i in 0 until classSize) {
        val o = classOff + 32 * i
        if (dexU32(out, o).toInt() == svcType) {
            val dataOff = dexU32(out, o + 24).toInt()
            if (dataOff != 0) {
                var p = dataOff
                val (sf, q1) = dexUleb(out, p); p = q1
                val (inf, q2) = dexUleb(out, p); p = q2
                val (dm, q3) = dexUleb(out, p); p = q3
                val (vm, q4) = dexUleb(out, p); p = q4
                var fields = (sf + inf).toInt()
                for (f in 0 until fields) {
                    val (_, a) = dexUleb(out, p); p = a
                    val (_, b) = dexUleb(out, p); p = b
                }
                var methods = (dm + vm).toInt()
                var cur = 0
                for (m in 0 until methods) {
                    val (diff, a) = dexUleb(out, p); p = a
                    val (_, b) = dexUleb(out, p); p = b
                    val (code, c) = dexUleb(out, p); p = c
                    cur += diff.toInt()
                    if (cur == initIdx) { codeOff = code.toInt(); break }
                }
            }
            break
        }
    }
    require(codeOff > 0) { "SDK dex 未找到 WifiP2pService.initialize 的 code_off" }

    // code_item 头 16B；insns_size 以 16 位为单位。
    val insnsOff = codeOff + 16
    val insnsEnd = insnsOff + dexU32(out, codeOff + 12).toInt() * 2
    val lo = closeIdx and 0xFF
    val hi = (closeIdx ushr 8) and 0xFF
    var site = -1
    var hits = 0
    var i = insnsOff
    while (i + 4 <= insnsEnd) {
        if ((out[i].toInt() and 0xFF) == 0x6E &&
            (out[i + 2].toInt() and 0xFF) == lo && (out[i + 3].toInt() and 0xFF) == hi) {
            site = i
            hits++
        }
        i++
    }
    require(hits == 1 && site >= 0) { "SDK dex Channel.close 指令命中 $hits 个（SDK 版本变了？）" }

    // 6 字节整体替换：const/4 v0, #+0（12 00）+ 4× nop（00×4）。
    // v0 被清成 null；后续 iput 把 mChannel 置空、SDK 重建 channel，净效果
    // 与原逻辑一致；且不触碰任何 method_id，杜绝跨包可见性 IllegalAccessError。
    out[site] = 0x12
    out[site + 1] = 0x00
    out[site + 2] = 0x00
    out[site + 3] = 0x00
    out[site + 4] = 0x00
    out[site + 5] = 0x00
    logger.lifecycle(">>> SDK dex: WifiP2pService.initialize 的 Channel.close()V -> const/4 v0,0 + nop (site=0x${site.toString(16)}, method_id $closeIdx 不变)")
}

/**
 * 把 ShareLinkService.startServices() 里唯一一条 invoke-direct
 * startAOAConnectManager()V 定点改写为 6×nop（GitHub issue #1：32 位 Android ≤6
 * 的 libc 缺 __aeabi_memcpy 等 LIBC_N 符号，libusbio.so dlopen 抛 UnsatisfiedLinkError，
 * onBind 全链无 try/catch → 启动即崩）。
 *
 * 与 Channel.close 补丁同手法：只改指令字节，不动任何 id 表 → 零偏移变化。
 * 区别有二：
 *  - 这里用纯 nop 而非 const/4 v0,0 —— startServices 的 v0 就是 p0(this)，
 *    没有「顺带清寄存器」的语义需求，纯 nop 零副作用最稳；
 *  - startAOAConnectManager 在 SDK dex 内有定义，不能像 Byte.toUnsignedInt 那样
 *    重定向 method_id 的 class_idx（定义一致性会被 verifier 拒载），只能 NOP 调用点。
 *
 * AOA 初始化的恢复由 app 侧 AoaStartupGuard 负责：onInitSuccess 后先探测
 * System.loadLibrary("usbio")，成功才 bind ShareLinkService、经 stub.this$0 反射
 * 补调本方法；失败则永久跳过，无线 CarLink 不受影响。方法定义本身保留（反射目标）。
 * 定位全部按内容查表（class/name/proto 三元组 + 完整 6 字节指令模式），
 * SDK 换版本后结构变化直接 GradleException 报错，不会静默打错字节。
 */
fun patchAoaStartupCall(out: ByteArray) {
    val strOff = dexU32(out, 0x3C).toInt()
    val strSize = dexU32(out, 0x38).toInt()
    val typeOff = dexU32(out, 0x44).toInt()
    val typeSize = dexU32(out, 0x40).toInt()
    val protoOff = dexU32(out, 0x4C).toInt()
    val protoSize = dexU32(out, 0x48).toInt()
    val methOff = dexU32(out, 0x5C).toInt()
    val methSize = dexU32(out, 0x58).toInt()
    val classOff = dexU32(out, 0x64).toInt()
    val classSize = dexU32(out, 0x60).toInt()

    fun strIdx(s: String): Int {
        for (i in 0 until strSize) if (dexString(out, strOff, i) == s) return i
        return -1
    }
    val startAoaName = strIdx("startAOAConnectManager")
    val startSvcName = strIdx("startServices")
    val svcDesc = strIdx("Lcom/share/connect/ShareLinkService;")
    val shortyV = strIdx("V")
    require(startAoaName >= 0 && startSvcName >= 0 && svcDesc >= 0 && shortyV >= 0) {
        "SDK dex 缺少补丁所需字符串（SDK 版本变了？）"
    }

    fun typeIdx(desc: Int): Int {
        for (i in 0 until typeSize) if (dexU32(out, typeOff + 4 * i).toInt() == desc) return i
        return -1
    }
    val svcType = typeIdx(svcDesc)
    val voidType = typeIdx(shortyV)
    require(svcType >= 0 && voidType >= 0) { "SDK dex 缺少 ShareLinkService/V type_id" }

    // proto ()V：shorty="V"，返回 void，无参数
    var voidProto = -1
    var protoCount = 0
    for (i in 0 until protoSize) {
        val o = protoOff + 12 * i
        if (dexU32(out, o).toInt() == shortyV && dexU32(out, o + 4).toInt() == voidType) {
            val params = dexU32(out, o + 8)
            if (params == 0L || params == 0xFFFFFFFFL) { voidProto = i; protoCount++ }
        }
    }
    require(protoCount == 1) { "SDK dex ()V proto_id 命中 $protoCount 个（SDK 版本变了？）" }

    fun findMethod(cls: Int, name: Int, proto: Int): List<Int> {
        val hits = mutableListOf<Int>()
        for (i in 0 until methSize) {
            val o = methOff + 8 * i
            if (dexU16(out, o) == cls && dexU16(out, o + 2) == proto && dexU32(out, o + 4).toInt() == name) {
                hits += i
            }
        }
        return hits
    }
    val aoaIds = findMethod(svcType, startAoaName, voidProto)
    val svcIds = findMethod(svcType, startSvcName, voidProto)
    require(aoaIds.size == 1) { "SDK dex startAOAConnectManager method_id 命中 ${aoaIds.size} 个（SDK 版本变了？）" }
    require(svcIds.size == 1) { "SDK dex startServices method_id 命中 ${svcIds.size} 个（SDK 版本变了？）" }
    val aoaIdx = aoaIds[0]
    val svcIdx = svcIds[0]

    // class_defs（32B）→ class_data → ShareLinkService.startServices 的 code_off
    var codeOff = -1
    for (i in 0 until classSize) {
        val o = classOff + 32 * i
        if (dexU32(out, o).toInt() == svcType) {
            val dataOff = dexU32(out, o + 24).toInt()
            if (dataOff != 0) {
                var p = dataOff
                val (sf, q1) = dexUleb(out, p); p = q1
                val (inf, q2) = dexUleb(out, p); p = q2
                val (dm, q3) = dexUleb(out, p); p = q3
                val (vm, q4) = dexUleb(out, p); p = q4
                val fields = (sf + inf).toInt()
                for (f in 0 until fields) {
                    val (_, a) = dexUleb(out, p); p = a
                    val (_, b) = dexUleb(out, p); p = b
                }
                val methods = (dm + vm).toInt()
                var cur = 0
                for (m in 0 until methods) {
                    val (diff, a) = dexUleb(out, p); p = a
                    val (_, b) = dexUleb(out, p); p = b
                    val (code, c) = dexUleb(out, p); p = c
                    cur += diff.toInt()
                    if (cur == svcIdx) { codeOff = code.toInt(); break }
                }
            }
            break
        }
    }
    require(codeOff > 0) { "SDK dex 未找到 ShareLinkService.startServices 的 code_off" }

    // code_item 头 16B；insns_size 以 16 位为单位。
    // 目标指令：invoke-direct {v0}, startAOAConnectManager@aoaIdx
    //   = 70 10 <lo> <hi> 00 00（A=1,G=0；p0=v0；完整 6 字节模式，比只配 opcode+idx 更严）
    val insnsOff = codeOff + 16
    val insnsEnd = insnsOff + dexU32(out, codeOff + 12).toInt() * 2
    val lo = aoaIdx and 0xFF
    val hi = (aoaIdx ushr 8) and 0xFF
    var site = -1
    var hits = 0
    var i = insnsOff
    while (i + 6 <= insnsEnd) {
        if ((out[i].toInt() and 0xFF) == 0x70 && (out[i + 1].toInt() and 0xFF) == 0x10 &&
            (out[i + 2].toInt() and 0xFF) == lo && (out[i + 3].toInt() and 0xFF) == hi &&
            out[i + 4] == 0.toByte() && out[i + 5] == 0.toByte()) {
            site = i
            hits++
        }
        i++
    }
    require(hits == 1 && site >= 0) { "SDK dex startAOAConnectManager 调用指令命中 $hits 个（SDK 版本变了？）" }

    // 6 字节整体替换为 3×nop：零寄存器副作用，调用消失；方法定义保留供反射补调。
    for (k in 0 until 6) out[site + k] = 0
    logger.lifecycle(">>> SDK dex: ShareLinkService.startServices 的 startAOAConnectManager()V -> 6×nop (site=0x${site.toString(16)}, method_id $aoaIdx 保留)")
}

// SDK 根目录探测顺序：ANDROID_HOME / ANDROID_SDK_ROOT 环境变量 → local.properties 的 sdk.dir
// → 用户目录下默认的 Android/Sdk。
// （Windows 侧原先在此硬编码回退到 C:/Users/Administrator/AppData/Local/Android/Sdk，
//   换机器/换系统一律失效；改成跨平台探测，本机为 /home/administrator/Android/Sdk。）
val iccoaSdkFallback = file(System.getProperty("user.home")).resolve("Android/Sdk")
val iccoaSdkHome = listOfNotNull(
    System.getenv("ANDROID_HOME")?.let { file(it) },
    System.getenv("ANDROID_SDK_ROOT")?.let { file(it) },
    Properties().let { p ->
        val lp = rootProject.file("local.properties")
        if (lp.exists()) {
            InputStreamReader(FileInputStream(lp), Charsets.UTF_8).use { s -> p.load(s) }
        }
        p.getProperty("sdk.dir")?.let { file(it) }
    },
    iccoaSdkFallback,
).firstOrNull { it.exists() } ?: iccoaSdkFallback
val iccoaBuildToolsDir = iccoaSdkHome.resolve("build-tools").listFiles()
    ?.filter { it.isDirectory }
    // Windows 侧可执行文件带 .exe 后缀，跨平台两种名字都探测（原版只认 Linux 名，
    // 在 Windows 上会全部漏检回落到不存在的 34.0.0，注入任务的 zipalign 随即失败）。
    ?.filter { (it.resolve("zipalign").exists() || it.resolve("zipalign.exe").exists()) && it.resolve("lib/apksigner.jar").exists() }
    ?.maxByOrNull { it.name }
    ?: iccoaSdkHome.resolve("build-tools/34.0.0")
val iccoaZipalignName = if (System.getProperty("os.name").lowercase().contains("win")) "zipalign.exe" else "zipalign"
val iccoaZipalign = iccoaBuildToolsDir.resolve(iccoaZipalignName)
val iccoaApksignerJar = iccoaBuildToolsDir.resolve("lib/apksigner.jar")
val iccoaDebugKeystore = file(System.getProperty("user.home")).resolve(".android/debug.keystore")

/**
 * 等长字符串替换后 string_ids 不再升序：'Lcom/qplay/aB64xx;' ('c') 排在 'Ljava/util/Arrays;' ('j') 之前。
 * ART 的 DexFileVerifier 强制 string_ids 升序，乱序 → 整个 classesN.dex 拒载 → SDK 全部类
 * ClassNotFoundException（0.3.9/0.3.10 在所有机型上「打开就崩」的根因，0.3.7 无 patch 不受影响）。
 * 字节级自检（checksum/signature/引用计数）验不出这种结构问题 —— 必须 D8 重写。
 * D8 重写同时：重排全部 id 表并重算校验；对默认接口方法 desugar（--min-api 跟随 baseMinSdk），
 * 顺带把 SDK dex 修好到 API 23 设备（default methods 原生支持是 API 24+）也能加载。
 */
fun rewriteWithD8(patched: ByteArray): ByteArray {
    val d8Jar = iccoaBuildToolsDir.resolve("lib/d8.jar")
    require(d8Jar.exists()) { "找不到 d8.jar: $d8Jar（需要 build-tools ≥ 24）" }
    val javaBin = File(System.getProperty("java.home"), "bin").let { bin ->
        listOf("java.exe", "java").map { File(bin, it) }.firstOrNull { it.exists() } ?: File(bin, "java")
    }
    val tmpDir = createTempDir("miauto-dex")
    try {
        val inDex = File(tmpDir, "patched.dex").apply { writeBytes(patched) }
        val outDir = File(tmpDir, "out").apply { mkdirs() }
        val proc = ProcessBuilder(
            javaBin.absolutePath, "-cp", d8Jar.absolutePath, "com.android.tools.r8.D8",
            // --min-api 跟随 baseMinSdk（github 16 / low 15），与 APK 的 minSdk 对齐，
            // 否则 low 版注入 dex 的 desugar 基线比包声明的还高。
            "--release", "--min-api", baseMinSdk.toString(), "--output", outDir.absolutePath, inDex.absolutePath,
        ).redirectErrorStream(true).start()
        val log = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        val code = proc.waitFor()
        if (code != 0) throw GradleException("D8 重写 SDK dex 失败 (exit $code):\n$log")
        val rewritten = File(outDir, "classes.dex").takeIf { it.exists() }?.readBytes()
            ?: throw GradleException("D8 未产出 classes.dex:\n$log")
        // 自检：旧引用必须清零，新引用必须存在（d8 成功 ≠ 替换成功，兜底防 SDK 换版）
        if (indexOfBytes(rewritten, "Ljava/util/Base64".toByteArray(), 0) >= 0)
            throw GradleException("D8 重写后仍存在 Ljava/util/Base64 引用")
        if (indexOfBytes(rewritten, "Lcom/qplay/aB64xx".toByteArray(), 0) < 0)
            throw GradleException("D8 重写后丢失 com.qplay.aB64xx 引用")
        logger.lifecycle(">>> SDK dex D8 重写完成: ${patched.size}B -> ${rewritten.size}B")
        return rewritten
    } finally {
        tmpDir.deleteRecursively()
    }
}

// dex 缺失不在配置期抛：那样连 testGithubDebugUnitTest / gradle tasks 都跑不了。
// 改在注入任务执行期明确失败（见 injectIccoaDexInto 的 require）——assemble 产出
// 的 APK 缺 SDK dex 时构建必须红，绝不静默跳过产出装上连不了手机的包。
// 同理 patch+D8 重写也必须是懒计算：此前在配置期无条件执行，每次 gradle 调用
// （含纯单测 / tasks / help）都要跑一遍 D8 子进程，build-tools 或 dex 出问题时
// 连单测都被耦合拖红。by lazy 后只有注入任务真正执行时才计算一次并缓存。
val sdkDexBytes: ByteArray by lazy {
    if (sdkDex.exists()) rewriteWithD8(patchSdkDex(sdkDex.readBytes())) else ByteArray(0)
}

val androidExt = extensions.getByType<com.android.build.api.dsl.ApplicationExtension>()

/** release 签名配置缺什么，逐项列出（空列表 = 齐全）。单一事实源：signingConfigs.release，
* key.properties / secrets.properties / 环境变量三条来源都已在上面汇入这个配置。 */
fun releaseSigningProblems(): List<String> {
val cfg = androidExt.signingConfigs.getByName("release")
val problems = mutableListOf<String>()
if (cfg.storeFile == null) problems += "storeFile 未配置（key.properties 缺失或无 storeFile 项）"
else if (!cfg.storeFile!!.exists()) problems += "storeFile 不存在: ${cfg.storeFile}"
if (cfg.storePassword.isNullOrBlank()) problems += "storePassword 缺失"
if (cfg.keyAlias.isNullOrBlank()) problems += "keyAlias 缺失"
if (cfg.keyPassword.isNullOrBlank()) problems += "keyPassword 缺失"
return problems
}

// release 无密钥 = 构建失败（不再静默未签名）。只挂精确的变体打包任务
// （assemble/bundle/package + 可选 flavor + Release，见文件末尾 afterEvaluate
// 的正则），打包前就红；debug 与单测不受影响——尤其 assemble*ReleaseUnitTest
// 这类名字里带 Release 的单测汇编任务绝不能被误拦（旧的 startsWith+contains
// 匹配就会误拦）。确需未签名包时显式 -PallowUnsignedRelease=true。
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "build"
    description = "Fails the build when release signing material is missing"
    doLast {
        val problems = releaseSigningProblems()
        if (problems.isEmpty()) {
            if (allowUnsignedRelease) {
                logger.lifecycle(">>> release 签名材料齐全，照常签名（-PallowUnsignedRelease=true 只是缺失时的放行开关，不强制未签名）")
            }
            return@doLast
        }
        if (allowUnsignedRelease) {
            logger.warn(">>> -PallowUnsignedRelease=true：放行未签名 release（${problems.joinToString("；")}）")
            return@doLast
        }
        throw GradleException(
            "release 签名材料不齐，拒绝产出未签名包：\n - " + problems.joinToString("\n - ") +
                "\n补齐 source/key.properties（storeFile/storePassword/keyAlias/keyPassword）" +
                "或 HEADUNIT_KEYSTORE_PASSWORD/HEADUNIT_KEY_PASSWORD 环境变量；" +
                "确需未签名包请显式加 -PallowUnsignedRelease=true。"
        )
    }
}

// bundle/AAB 守卫：ICCOA dex 注入只实现了 APK 路径（assemble 依赖图，
// 现为 assemble -> inject -> package 依赖图）。bundle* 产出的 AAB 里没有
// SDK dex，装上连不了手机，此前却静默成功。AAB 注入（base/dex/classesN.dex
// + jarsigner 重签）未实现前，bundle 任务一律明确报错，不产出残缺 AAB 冒充成品。
val failBundleWithoutIccoaDex = tasks.register("failBundleWithoutIccoaDex") {
    group = "build"
    description = "Fails bundle/AAB builds: ICCOA dex injection is APK-only"
    doLast {
        throw GradleException(
            "bundle/AAB 构建未接入 ICCOA SDK dex 注入，产出的 AAB 缺 SDK dex、装上连不了手机，" +
                "拒绝静默产出残缺包。请改用 assembleGithubRelease / assemblePlaystoreRelease" +
                "（或 debug 变体）出 APK；确需 AAB 时先实现 AAB 注入（base/dex/classesN.dex + 重签）再放行本守卫。"
        )
    }
}

// 必备源码文件存在检查（防漏 add）：baseline profile 与 Robolectric 预置脚本
// 都曾是未跟踪文件——漏提交时本地构建照常绿，fresh clone/CI 却静默丢
// baseline profile（AGP 无文件就不生成，不报错）、单测回退在线下载 android-all。
// 把存在性做成构建期检查：文件不在，本地/CI 打包与单测直接红并点名，
// 逼提交者把文件 add 进去。两文件均已核查不被 .gitignore 忽略
// （source/.gitignore 另有显式 ! 例外防未来规则误伤）。
val verifyRequiredSourceFiles = tasks.register("verifyRequiredSourceFiles") {
    group = "build"
    description = "Fails when baseline profile / fetch script are missing (untracked-file guard)"
    doLast {
        val required = listOf(
            file("src/main/baselineProfiles/baseline-prof.txt") to
                "Baseline Profile（缺失时 AGP 静默不生成 assets/dexopt/baseline.prof）",
            rootProject.file("scripts/fetch-robolectric-deps.sh") to
                "Robolectric android-all 预置脚本（缺失时单测静默回退在线下载）",
        )
        val missing = required.filter { (f, _) -> !f.isFile || f.length() == 0L }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "必备源码文件缺失或为空（多半是漏了 git add，fresh clone 拿不到）：\n" +
                    missing.joinToString("\n") { (f, why) -> " - ${f.absolutePath}（$why）" } +
                    "\n请恢复文件并确保已纳入版本控制后重新构建。"
            )
        }
    }
}

/** 跑外部工具（zipalign/apksigner）：密码只经环境变量传，绝不进命令行（ps/日志可见）。 */
fun runSigningTool(args: List<String>, env: Map<String, String>, what: String) {
val proc = ProcessBuilder(args).redirectErrorStream(true)
.apply { environment().putAll(env)}.start()
val log = proc.inputStream.readBytes().toString(Charsets.UTF_8)
val code = proc.waitFor()
if (code!= 0) throw GradleException("$what 失败 (exit $code):\n$log")
}

/**
 * 原子替换成品 APK：注入/对齐/重签全在同目录临时文件上完成并校验通过后，
 * 才用 Files.move(ATOMIC_MOVE) 一次性换掉成品。任何一步失败，成品路径上
 * 的旧包逐字节不动——绝不出现 apksigner 直接 --out 成品路径、签到一半失败
 * 把旧包写坏的半成品。v4 签名的 .idsig 随 APK 一并换：临时包有 idsig 就
 * 移动过去，没有（未签名放行）就删掉成品旁的陈旧 idsig，免得它冒充新包的。
 */
fun replaceApkAtomically(tmpApk: File, apk: File) {
    try {
        Files.move(
            tmpApk.toPath(), apk.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (e: AtomicMoveNotSupportedException) {
        // 同目录移动理论上都支持原子；不支持时退化为普通替换（仍是先备好
        // 完整临时包再换，不存在写一半的成品）。
        Files.move(tmpApk.toPath(), apk.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    val tmpIdsig = File(tmpApk.absolutePath + ".idsig")
    val apkIdsig = File(apk.absolutePath + ".idsig")
    if (tmpIdsig.exists()) {
        Files.move(tmpIdsig.toPath(), apkIdsig.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } else {
        apkIdsig.delete()
    }
}

/**
* 把 SDK dex 注入并重签。
* 只处理调用方按变体算出的确切路径，不再扫描 outputs/apk 下全部存量 APK
* （旧实现会把历史包一并重写重签，掩盖本次构建到底产出了什么）。
* 全程只写临时文件，最后 replaceApkAtomically 换成品：注入失败不改旧包。
*/
fun injectIccoaDexInto(apk: File, isRelease: Boolean) {
if (!sdkDex.exists() || sdkDex.length() == 0L) {
throw GradleException(
"ICCOA SDK dex 缺失或为空: ${sdkDex.absolutePath} —— 没有它 APK 装上也连不了手机，" +
"拒绝静默跳过注入。请恢复 app/libs/icar-sdk.dex 后重新构建。"
)
}
require(sdkDexBytes.isNotEmpty()) { "ICCOA SDK dex 已读入但 D8 重写产物为空: ${sdkDex.absolutePath}"}
if (!apk.exists()) {
throw GradleException(
"本次构建未产出预期 APK: ${apk.absolutePath} —— 注入任务只处理本次变体产物，" +
"不扫描 outputs 下的存量包顶替。请先确认 assemble 任务与产物命名。"
)
}
val base = apk.name.removeSuffix(".apk")
val tmpInjected = File(apk.parentFile, "$base-injected.apk")
val tmpAligned = File(apk.parentFile, "$base-aligned.apk")
val tmpSigned = File(apk.parentFile, "$base-signed.apk")
try {
// --- 1. 追加 classesN.dex（保留原压缩方式 + 剥离 META-INF 签名）---
ZipFile(apk).use { zin ->
val entries = zin.entries().toList()
// ★ 幂等保护：注入任务每次 assemble 都跑；若 APK 里已有历史注入副本
// （内容与 SDK dex 逐字节相同的 classesN.dex），必须先剔除，否则会再追加一份，
// APK 每 build 膨胀一次（曾出现 classes5 + classes6 两份 SDK）。
val staleCopies = entries.filter { e ->
e.name.matches(Regex("classes\\d+\\.dex")) &&
e.size == sdkDexBytes.size.toLong() &&
zin.getInputStream(e).readBytes().contentEquals(sdkDexBytes)
}.map { it.name}.toSet()
if (staleCopies.isNotEmpty()) {
logger.lifecycle(">>> [${apk.name}] 移除历史注入副本: ${staleCopies.joinToString(", ")}")
}
val kept = entries.filter { it.name!in staleCopies}
val existing = kept.map { it.name}.toSet()
var n = 2
while (existing.contains("classes$n.dex")) n++
val newName = "classes$n.dex"
BufferedOutputStream(FileOutputStream(tmpInjected)).use { bos ->
val zout = ZipOutputStream(bos)
for (e in kept) {
val fn = e.name
if (fn.startsWith("META-INF/") &&
(fn.endsWith(".RSA") || fn.endsWith(".SF") || fn.endsWith(".MF") ||
fn.endsWith(".DSA") || fn.endsWith(".EC"))) continue
val data = zin.getInputStream(e).readBytes()
val ne = ZipEntry(fn)
ne.method = e.method
ne.size = e.size
ne.crc = e.crc
ne.time = e.time
// STORED 必须 compressedSize == size；DEFLATED 不能预设（重压后大小会变）。
if (e.method == ZipEntry.STORED) ne.compressedSize = e.size
zout.putNextEntry(ne)
zout.write(data)
}
val de = ZipEntry(newName)
de.method = ZipEntry.DEFLATED
zout.putNextEntry(de)
zout.write(sdkDexBytes)
zout.closeEntry()
zout.close()
}
logger.lifecycle(">>> [${apk.name}] 已附加 $newName (${sdkDex.length()} B)")
}

// --- 2. zipalign ---
runSigningTool(
listOf(iccoaZipalign.absolutePath, "-p", "-f", "4", tmpInjected.absolutePath, tmpAligned.absolutePath),
emptyMap(), "zipalign ${apk.name}"
)

// --- 3. 重签（release 用 signingConfigs.release，其余沿用默认 debug keystore）---
require(iccoaApksignerJar.exists()) { "找不到 apksigner.jar：$iccoaApksignerJar"}
val ksFile: File
val keyAlias: String
val ksPass: String
val keyPass: String
if (isRelease) {
val problems = releaseSigningProblems()
if (problems.isNotEmpty()) {
if (!allowUnsignedRelease) {
// verifyReleaseSigning 本应在打包前就拦下；走到这里说明有人绕过了它，
// 仍然明确失败，不产出「注入了但没签名」的包冒充成品。
throw GradleException(
"release 重签无可用密钥（${problems.joinToString("；")}），拒绝输出未签名包。" +
"补齐签名材料，或显式 -PallowUnsignedRelease=true。"
)
}
// 未签名放行也走原子替换（且顺带清掉陈旧 .idsig），不直接覆写成品。
replaceApkAtomically(tmpAligned, apk)
logger.warn(">>> ${apk.name} -PallowUnsignedRelease=true → 已保留注入后的未签名包（需补签后才能安装）")
logger.lifecycle(">>> ${apk.name} 已注入 ICCOA SDK（未签名）：${apk.absolutePath}")
return
}
val cfg = androidExt.signingConfigs.getByName("release")
ksFile = cfg.storeFile!!
keyAlias = cfg.keyAlias!!
ksPass = cfg.storePassword!!
keyPass = cfg.keyPassword!!
} else {
if (!iccoaDebugKeystore.exists()) {
throw GradleException("找不到 debug.keystore：$iccoaDebugKeystore —— 注入后无法重签，拒绝输出未签名 debug 包。")
}
ksFile = iccoaDebugKeystore
keyAlias = "androiddebugkey"
ksPass = "android"
keyPass = "android"
}
val javaBin = File(System.getProperty("java.home"), "bin").let { bin ->
listOf("java.exe", "java").map { File(bin, it)}.firstOrNull { it.exists()}?: File(bin, "java")
}
// 密码经 env: 传参，不出现在命令行（旧实现 pass:<明文>，ps aux 直接可见）。
// 签到临时文件、verify 通过后才原子换成品：重签失败时旧包逐字节不动。
runSigningTool(
listOf(
javaBin.absolutePath, "-jar", iccoaApksignerJar.absolutePath, "sign",
"--ks", ksFile.absolutePath,
"--ks-key-alias", keyAlias,
"--ks-pass", "env:QPLAY_KS_PASS",
"--key-pass", "env:QPLAY_KEY_PASS",
"--out", tmpSigned.absolutePath, tmpAligned.absolutePath
),
mapOf("QPLAY_KS_PASS" to ksPass, "QPLAY_KEY_PASS" to keyPass),
"apksigner 重签 ${apk.name}"
)
runSigningTool(
listOf(
javaBin.absolutePath, "-jar", iccoaApksignerJar.absolutePath, "verify",
tmpSigned.absolutePath
),
emptyMap(),
"apksigner 校验重签产物 ${apk.name}"
)
replaceApkAtomically(tmpSigned, apk)
logger.lifecycle(">>> ${apk.name} 已注入 ICCOA SDK 并重签：${apk.absolutePath}")
} finally {
tmpInjected.delete()
tmpAligned.delete()
tmpSigned.delete()
File(tmpSigned.absolutePath + ".idsig").delete()
}
}

// 本次变体的确切产物路径：命名规则与 applicationVariants 里的 outputFileName 一一对应
// （versionName 取自 defaultConfig，改版本号时自动跟随；debug 带 -debug，low/floating 带后缀）。
val qplayVersionName = androidExt.defaultConfig.versionName
?: throw GradleException("defaultConfig.versionName 未配置，无法定位变体产物")
fun variantApkFile(flavor: String, buildType: String): File {
val version = qplayVersionName + if (buildType == "debug") "-debug" else ""
var name = "QPlay-$version.apk"
if (lowEndBuild) name = name.removeSuffix(".apk") + "-low.apk"
if (floatingWindow) name = name.removeSuffix(".apk") + "_floating.apk"
return layout.buildDirectory.file("outputs/apk/$flavor/$buildType/$name").get().asFile
}

// 每变体一个注入任务，接入依赖图：assemble<Variant> -> inject<Variant> ->
// package<Variant>。注入对象由构建图决定，与 outputs 目录里躺着什么存量包
// 无关；多变体同跑也各注入各的。
// 不用 finalizedBy：finalizer 在 assemble 失败时照样执行，会拿 outputs 里的
// 存量旧包注入重签、把旧包改掉冒充本次产物。依赖图则相反——package 失败
// 注入根本不跑；注入自身失败时原子替换保证旧包不动（见上）。
// 单独跑 injectIccoaDex<Variant> 也成立：它依赖 package，会先打出本次包再注入。
val injectTaskByVariant = mutableMapOf<String, org.gradle.api.tasks.TaskProvider<*>>()
for (flavor in listOf("github", "playstore")) {
    for (buildType in listOf("debug", "release")) {
        val suffix = flavor.replaceFirstChar { it.uppercase() } + buildType.replaceFirstChar { it.uppercase() }
        injectTaskByVariant[suffix] = tasks.register("injectIccoaDex$suffix") {
            group = "build"
            description = "Appends the ICCOA CarLink SDK dex into the $flavor/$buildType APK and re-signs it"
            doLast { injectIccoaDexInto(variantApkFile(flavor, buildType), buildType == "release") }
        }
    }
}

// 旧的聚合任务名保留兼容已有命令（如 `assembleGithubDebug injectIccoaDex`）：
// 注入已由 per-variant 依赖图完成，这里只做说明；单独跑它则明确报错，
// 不再扫描 outputs 存量 APK 冒充本次产物。
tasks.register("injectIccoaDex") {
    group = "build"
    description = "Compatibility alias: injection runs per-variant in the assemble dependency graph"
    doLast {
        val assembleInGraph = gradle.taskGraph.allTasks.any { it.name.startsWith("assemble") }
        if (!assembleInGraph) {
            throw GradleException(
                "injectIccoaDex 不再扫描 outputs 存量 APK。请跑 assembleGithubDebug / " +
                    "assembleGithubRelease（或 playstore 变体），注入会由 per-variant 依赖图自动完成。"
            )
        }
        logger.lifecycle(">>> injectIccoaDex: 注入已由 per-variant 依赖图处理，本任务无额外动作")
    }
}

// AGP 在配置后期才生成变体任务，tasks.named 不等待 → 放进 afterEvaluate 再挂。
afterEvaluate {
    injectTaskByVariant.forEach { (suffix, injectTask) ->
        injectTask.configure { dependsOn("package$suffix") }
        tasks.matching { it.name == "assemble$suffix" }.configureEach { dependsOn(injectTask) }
    }
    // 精确变体打包任务名（flavor 可缺省 = 聚合任务如 assembleRelease/bundleRelease）。
    // 绝不用 startsWith+contains：assembleGithubReleaseUnitTest 之类单测汇编任务
    // 名字里带 Release，会被误挂 verify 而在无签名材料时误拦 release 单测。
    val variantPackageTask = Regex("^(assemble|bundle|package)(Github|Playstore)?(Debug|Release)$")
    val variantReleasePackageTask = Regex("^(assemble|bundle|package)(Github|Playstore)?Release$")
    val variantBundleTask = Regex("^bundle(Github|Playstore)?(Debug|Release)$")
    val variantUnitTestTask = Regex("^test(Github|Playstore)(Debug|Release)UnitTest$")
    // release 打包/出包前先验签名：package*Release 是 assemble 的依赖，挂它才能在打包前失败。
    tasks.matching { variantReleasePackageTask.matches(it.name) }
        .configureEach { dependsOn(verifyReleaseSigning) }
    // bundle/AAB 无 ICCOA 注入 → 明确报错，不静默产出缺 SDK dex 的残缺包。
    tasks.matching { variantBundleTask.matches(it.name) }
        .configureEach { dependsOn(failBundleWithoutIccoaDex) }
    // 守卫要尽早红：package 排在守卫之后（守卫不在图里时 mustRunAfter 无效，
    // 不影响正常 assemble），避免先把包打完才发现 bundle 不支持。
    tasks.matching { Regex("^package(Github|Playstore)?(Debug|Release)$").matches(it.name) }
        .configureEach { mustRunAfter(failBundleWithoutIccoaDex) }
    // 必备源码文件（baseline profile / fetch 脚本）防漏 add：打包与单测都查，
    // fresh clone/CI 缺文件时直接红并点名，而不是静默降级。
    tasks.matching { variantPackageTask.matches(it.name) || variantUnitTestTask.matches(it.name) }
        .configureEach { dependsOn(verifyRequiredSourceFiles) }
}

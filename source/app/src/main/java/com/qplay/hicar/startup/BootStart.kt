package com.qplay.hicar.startup

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.andrerinas.openheadunit.app.AutoEnterCarPlay
import com.andrerinas.openheadunit.main.MainActivity
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import com.qplay.hicar.WirelessPreferences
import com.qplay.hicar.wireless.WirelessPermissions

/**
 * 「开机进上次协议」统一开关下 HiCar 开机链路的安卓接线。HiCar 不再有自己的开机开关：
 * 统一开关读 [AutoEnterCarPlay.isEnabled]（现有 key `auto-enter-carplay`，设备保护存储，
 * 默认关；设置页文案由模块 A 改为「开机进上次协议」），上次协议是 HiCar
 * （[WirelessPreferences.homeHiCarTab]）时开机打开界面。判定纯逻辑见
 * [BootStartPolicy.receiverShouldBeEnabled] / [BootStartPolicy.shouldLaunchOnBoot]。
 *
 * 接收器启用状态由 [syncReceiver] 按统一开关同步：应用每次启动（HiCarApp 初始化）同步一次，
 * 设置页切换统一开关时也应调一次（模块 A 接线），这样开关刚打开就重启也不会漏掉第一次开机。
 * 关着时接收器停用，开机时系统根本不会为它拉起进程。「开机静默连接」（默认关）另存一个值
 * （[isSilent]），只在统一开关开着时起作用（[silentEffective]），接线见 SilentConnect.kt。
 *
 * 开着时能不能真打开，还要过车机系统的两道门（设置页给出说明和跳转）：
 * - 安卓 10 起后台应用打开界面要悬浮窗权限（[canDrawOverlays]），没有的话打开请求不报错、但界面不出来；
 * - 有的车机系统默认禁止第三方应用开机自启动、每次更新应用还会重新禁止，要车主在系统的自启动管理里放行。
 *   应用自己查不到这个设置，只能按收没收到开机广播推断（[BootStartPolicy.bootSeenSinceInstall]）。
 */
internal object BootStart {

    fun isEnabled(context: Context): Boolean = try {
        context.packageManager.getComponentEnabledSetting(receiver(context)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    } catch (e: RuntimeException) {
        false
    }

    /** 统一开关「开机进上次协议」开着没有（与 CarPlay 共用同一个开关/key）。 */
    fun unifiedAutoEnterEnabled(context: Context): Boolean = AutoEnterCarPlay.isEnabled(context)

    /** 上次协议是不是 HiCar（首页 HiCar Tab 选中状态；读不到按不是处理）。 */
    fun lastProtocolIsHiCar(context: Context): Boolean = try {
        WirelessPreferences(context).homeHiCarTab
    } catch (e: RuntimeException) {
        // Direct Boot 未解锁时凭据存储读不了：按不是 HiCar 处理，等解锁后的广播/手动打开。
        false
    }

    /** 这次开机广播 HiCar 要不要打开界面（统一开关 + 上次协议）。 */
    fun shouldLaunchOnBoot(context: Context): Boolean = BootStartPolicy.shouldLaunchOnBoot(
        unifiedAutoEnterEnabled = unifiedAutoEnterEnabled(context),
        lastProtocolIsHiCar = lastProtocolIsHiCar(context),
    )

    /**
     * 把接收器启用状态同步成统一开关的样子。调用点：应用启动初始化、设置页切换统一开关后、
     * 接收器收到广播时（自愈：开关关了但接收器还启用着，下次开机前先停用）。
     */
    fun syncReceiver(context: Context) {
        val want = BootStartPolicy.receiverShouldBeEnabled(unifiedAutoEnterEnabled(context))
        if (isEnabled(context) != want) setEnabled(context, want)
    }

    /** 关 = 回到清单里的默认（停用）。立即生效。内部同步用，不再是用户设置。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        try {
            context.packageManager.setComponentEnabledSetting(receiver(context), state, PackageManager.DONT_KILL_APP)
            Log.i(TAG, "HiCar 开机接收器：${if (enabled) "启用（开机进上次协议开着）" else "停用"}")
        } catch (e: RuntimeException) {
            Log.e(TAG, "切换开机广播接收器失败", e)
        }
    }

    /** 开机时打开界面的 Intent：界面已经在了就带到前台（singleTop，经 onNewIntent）。 */
    fun launchIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(BootStartPolicy.ACTION_BOOT_LAUNCH)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun isBootLaunch(intent: Intent?): Boolean = intent != null &&
        BootStartPolicy.isBootLaunch(intent.action, intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)

    /** 开机静默连接把界面带到前台用的 Intent：界面已经在了就带到前台（singleTop，经 onNewIntent），不开始任何连接。 */
    fun surfaceIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(BootStartPolicy.ACTION_SHOW_PROJECTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * 「开机静默连接」这项功能放不放出来。还没在车上验证过，暂时收起：设置页不显示，以前打开过的也按关处理
     * （存的值不动，以后放出来时照旧）。
     */
    const val SILENT_AVAILABLE = false

    /** 设置「开机静默连接」（默认关，与开机自动打开分开存）。功能收起时一律为关（见 [SILENT_AVAILABLE]）。 */
    fun isSilent(context: Context): Boolean = SILENT_AVAILABLE && prefs(context).getBoolean(KEY_SILENT, false)

    fun setSilent(context: Context, silent: Boolean) {
        prefs(context).edit { putBoolean(KEY_SILENT, silent) }
        Log.i(TAG, "开机静默连接：${if (silent) "开" else "关"}")
    }

    /** 开机静默连接真的起作用：统一开关也开着（开机广播接收器启用着）。 */
    fun silentEffective(context: Context): Boolean = isSilent(context) && isEnabled(context)

    /** 无线等回连要的运行时权限都有（开始无线连接必须的，加上发 BLE 广播的）。 */
    fun wirelessPermissionsGranted(context: Context): Boolean {
        val sdk = Build.VERSION.SDK_INT
        val granted = { permission: String ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
        return WirelessPermissions.missing(sdk, granted).isEmpty() && WirelessPermissions.advertise(sdk).all(granted)
    }

    /** 开机打开界面以后要不要进入等插线（看档位），见 [BootStartPolicy.waitForCable]。 */
    fun waitForCable(context: Context): Boolean = BootStartPolicy.waitForCable(
        phonePlugged = phonePlugged(context),
        wirelessWanted = wirelessWanted(context),
        hicarWired = WirelessPreferences(context).hicarWired,
    )

    /** 开机后无线要不要自动连手机：无线档才拨（按档位推导）。 */
    fun wirelessWanted(context: Context): Boolean =
        BootStartPolicy.wirelessWanted(WirelessPreferences(context).hicarWired)

    /** 车机上插着能走有线的华为 / 荣耀手机（普通状态，或开着 USB 调试、等用户关掉）。 */
    fun phonePlugged(context: Context): Boolean {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PLUGGED_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    /** 有悬浮窗权限（安卓 10 起开机时打开界面要它）。 */
    fun canDrawOverlays(context: Context): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (e: RuntimeException) {
        false
    }

    /** 本应用的悬浮窗权限页。 */
    fun overlaySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri())

    /** 本应用的系统设置页（有的车机把自启动、悬浮窗开关放在这里）。 */
    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    /**
     * 比亚迪车机的「选择禁止后台启动项」对话框：开关开着的应用收不到开机广播、蓝牙连上的广播（没在运行时），
     * 车主要把本应用的开关关掉才放行；比亚迪每次更新安装应用都会把它重新打开。没有这个对话框的车机返回 null。
     */
    fun bydAutostartIntent(context: Context): Intent? {
        val intent = Intent(ACTION_BYD_APP_START_MANAGEMENT)
        val pm = context.packageManager
        val found = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, 0)
            }
        } catch (e: RuntimeException) {
            null
        }
        return if (found != null) intent else null
    }

    fun lastRecord(context: Context): BootRecord? = BootRecord.decode(prefs(context).getString(KEY_LAST_BOOT, null))

    /**
     * v1 开机自启合并迁移没覆盖、也没污染过的旧显式痕迹（迁移纠正时查，
     * 见 UsbArbitrationPolicy.migratedBootEnabled）：
     * - 「开机静默连接」旧键显式写过开（[isSilent] 被功能收起开关挡着，
     *   这里读原始显式值，不看收起与否）；
     * - 开机记录 [lastRecord] 存在：v1 起开机接收器只做恢复、不再写记录，
     *   有记录说明 v1 前接收器启用过且真收到过开机广播。
     * 读不到（锁屏等）按无痕迹处理，迁移本身只在解锁后跑。
     */
    fun hasLegacyBootEvidence(context: Context): Boolean = try {
        val p = prefs(context)
        (p.contains(KEY_SILENT) && p.getBoolean(KEY_SILENT, false)) ||
            BootRecord.decode(p.getString(KEY_LAST_BOOT, null)) != null
    } catch (e: RuntimeException) {
        false
    }

    fun saveRecord(context: Context, record: BootRecord) {
        prefs(context).edit { putString(KEY_LAST_BOOT, record.encode()) }
    }

    /** 本次安装或更新的时间（墙上时间，毫秒，安装那一刻记下的，之后不变）；读不到返回 0。 */
    fun installedAtMillis(context: Context): Long = try {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        info.lastUpdateTime
    } catch (e: PackageManager.NameNotFoundException) {
        0L
    }

    private fun receiver(context: Context) = ComponentName(context, BootStartReceiver::class.java)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private val PLUGGED_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING)
    private const val PREFS_FILE = "openhc-boot"
    private const val KEY_LAST_BOOT = "last_boot"
    private const val KEY_SILENT = "silent_connect"

    /** 比亚迪「选择禁止后台启动项」对话框的动作（清单里的 queries 也要声明，安卓 11 起才查得到）。 */
    private const val ACTION_BYD_APP_START_MANAGEMENT = "android.intent.action.BYD_APPSTARTMANAGEMENT"
    const val TAG = "OpenHC-Boot"
}

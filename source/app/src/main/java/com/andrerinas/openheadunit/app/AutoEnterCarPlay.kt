package com.andrerinas.openheadunit.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.andrerinas.openheadunit.carplay.CarPlayProjectionActivity
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.qplay.app.UsbArbitrationPolicy
import com.qplay.app.UsbArbitrationPolicy.Protocol
import com.qplay.hicar.HiCarApp
import com.qplay.hicar.WirelessPreferences
import com.qplay.hicar.startup.BootStart

/**
 * 「开机进上次协议」统一开关（0.12.0 合并三套旧开机自启）的存取与拉起接线。
 * 判定纯逻辑见 [UsbArbitrationPolicy.decideBootEnter] / [AutoEnterCarPlayPolicy]，
 * 调用方是 [BootCompleteReceiver]。
 *
 * 旧三套：通用「开机自启」(Settings.autoStartOnBoot，旧默认开、开机拉首页)、
 * HiCar「开机自动打开」(BootStart 组件启停，默认关且此前零接线)、「开机直进 CarPlay」
 * (autoEnterCarPlay，默认关)。合并后只有一个开关 [isEnabled]/[setEnabled]，
 * 沿用现有 key `auto-enter-carplay`（模块 C 的 HiCar 开机链路按这个 key 对齐）：
 * - 迁移（版本化，当前 v2）：只认显式写过的值，没碰过默认关；v1 误迁成开的
 *   （普通 prefs 里从没写过通用旧键）纠正为关。判定见
 *   [UsbArbitrationPolicy.migratedBootEnabled]。结果写回统一 key 并记迁移版本，
 *   之后旧键不再参与判定。通用旧键与统一开关保持同步写。
 * - HiCar 开机接收器启用状态由 BootStart.syncReceiver 按统一开关同步
 *   （写开关时调一次，应用启动时 HiCarApp 也兜底同步）。
 * - 进哪个协议看上次实际协议（含 HiCar Tab）：CarPlay 直进投屏页；
 *   HiCar/CarLink/CarLife 进首页对应 Tab 并起对应链路（HiCar 按档位等插线/拨回连）。
 * - 安卓 10 起后台拉起界面通常需要悬浮窗权限，没给时界面可能不出来，日志记 overlay。
 *
 * 开关存设备保护存储（与其它开机自启标志同一个文件），开机广播到达时（甚至解锁前）
 * 就能读；上次协议在凭据加密存储里，解锁后才读得到，所以未解锁时判定为不进，
 * 等 USER_UNLOCKED 补发（现有接收器本来就监听它）。
 */
object AutoEnterCarPlay {

    /** 拉起投屏页时带的来源标记，诊断日志 / 投屏页日后区分自动进入与手动打开用。 */
    const val EXTRA_AUTO_ENTER_TRIGGER = "com.andrerinas.openheadunit.EXTRA_AUTO_ENTER_CARPLAY_TRIGGER"

    /**
     * 统一开关当前值（key 沿用 `auto-enter-carplay`）。迁移版本没到当前版时
     * 做一次迁移/纠正（只认显式写过的值，见 [UsbArbitrationPolicy.migratedBootEnabled]），
     * 结果写回统一 key、记版本并同步 HiCar 开机接收器与设备保护存储的旧键副本。
     *
     * 未解锁时不迁移：显式证据在普通 prefs（凭据存储）里，锁屏阶段读不到，
     * 这时按已存的统一值返回、什么都不写，等解锁后第一次读再迁。
     */
    fun isEnabled(context: Context): Boolean = try {
        val p = prefs(context)
        val version = migrationVersion(p)
        if (version >= UsbArbitrationPolicy.BOOT_MIGRATION_VERSION) {
            p.getBoolean(KEY_ENABLED, false)
        } else if (!isUserUnlocked(context)) {
            p.getBoolean(KEY_ENABLED, false)
        } else {
            val current = p.getBoolean(KEY_ENABLED, false)
            val autoStartExplicit = Settings(context).autoStartOnBootExplicit
            // v1 没污染过的旧痕迹（静默连接显式开 / v1 前开机记录）：有痕迹的
            // 是真开过开机自启，纠正时不误关。分不开的那类见 migratedBootEnabled
            // 注释，靠更新说明提醒手动重开。
            val legacyEvidence = BootStart.hasLegacyBootEvidence(context)
            val migrated = UsbArbitrationPolicy.migratedBootEnabled(
                migrationVersion = version,
                currentUnified = current,
                autoStartExplicit = autoStartExplicit,
                unifiedExplicit = if (p.contains(KEY_ENABLED)) current else null,
                hiCarBootStart = BootStart.isEnabled(context),
                legacyBootEvidence = legacyEvidence,
            )
            // 先写版本再同步接收器：syncReceiver 会回调 isEnabled，版本到位就不递归迁移。
            // 旧布尔标记一并写：降级回 v1 代码时它认这个标记，不会重迁。
            p.edit()
                .putBoolean(KEY_ENABLED, migrated)
                .putBoolean(KEY_MIGRATED, true)
                .putInt(KEY_MIGRATION_VERSION, UsbArbitrationPolicy.BOOT_MIGRATION_VERSION)
                .apply()
            // 设备保护存储里的旧键副本跟迁移结果对齐，覆盖旧默认值同步进去的污染值。
            runCatching { Settings.syncAutoStartOnBootToDeviceStorage(context, migrated) }
            // 普通 prefs 的旧键也对齐（与 setEnabled 同口径）：首页保活、设置页
            // 冲突提示还读它，只同步设备保护副本会让它们和统一开关对不上。
            // 迁移版本已先写好，写它不影响证据判定（下次读已是 v2）。
            runCatching { Settings(context).autoStartOnBoot = migrated }
            runCatching { BootStart.syncReceiver(context) }
            AppLog.i(
                "AutoEnter: 开机自启合并迁移 v$version→v${UsbArbitrationPolicy.BOOT_MIGRATION_VERSION}" +
                    " → 开机进上次协议 ${if (migrated) "开" else "关"}" +
                    "（旧通用显式值=$autoStartExplicit 迁移前统一值=$current 旧痕迹=$legacyEvidence）",
            )
            migrated
        }
    } catch (e: Exception) {
        AppLog.d("AutoEnter: 读开关失败，按关处理: ${e.message}")
        false
    }

    /** 已存的迁移版本：有版本号读版本号；只有 v1 的布尔标记算 v1；都没有算 v0（从没迁过）。 */
    private fun migrationVersion(p: android.content.SharedPreferences): Int = when {
        p.contains(KEY_MIGRATION_VERSION) -> p.getInt(KEY_MIGRATION_VERSION, 0)
        p.getBoolean(KEY_MIGRATED, false) -> 1
        else -> 0
    }

    private fun isUserUnlocked(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.N || try {
            (context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager)
                ?.isUserUnlocked != false
        } catch (e: Exception) {
            true
        }

    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            prefs(context).edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putBoolean(KEY_MIGRATED, true)
                .putInt(KEY_MIGRATION_VERSION, UsbArbitrationPolicy.BOOT_MIGRATION_VERSION)
                .apply()
            runCatching {
                Settings(context).autoStartOnBoot = enabled
                Settings.syncAutoStartOnBootToDeviceStorage(context, enabled)
            }
            // HiCar 开机接收器启用状态跟统一开关走（模块 C 接口）。
            runCatching { BootStart.syncReceiver(context) }
            AppLog.i("AutoEnter: 开机进上次协议 ${if (enabled) "开" else "关"}")
        } catch (e: Exception) {
            AppLog.w("AutoEnter: 写开关失败: ${e.message}")
        }
    }

    /** 上次实际协议（含 HiCar Tab）。解锁后才读得到。 */
    fun lastProtocol(context: Context): Protocol = UsbArbitrationPolicy.lastProtocol(
        homeHiCarTab = WirelessPreferences(context).homeHiCarTab,
        lastModeName = Settings(context).projectionMode,
    )

    data class EnterPlan(
        val decision: UsbArbitrationPolicy.BootEnterDecision,
        val target: Protocol,
    )

    /**
     * 按统一开关/触发广播判定这次开机进不进、进哪个协议。只判定不拉起。
     * [hibernateWake]：长熄屏后亮屏的休眠唤醒（AapService 判定），等同 ACC 点火。
     */
    fun evaluateLastProtocol(
        context: Context,
        action: String?,
        hibernateWake: Boolean = false,
    ): EnterPlan {
        val enabled = isEnabled(context)
        val target = if (enabled) {
            try {
                lastProtocol(context)
            } catch (e: Exception) {
                AppLog.w("AutoEnter: 读上次协议失败，按 CarLink 处理: ${e.message}")
                Protocol.CARLINK
            }
        } else {
            Protocol.CARLINK
        }
        val p = prefs(context)
        val decision = UsbArbitrationPolicy.decideBootEnter(
            enabled = enabled,
            action = action,
            // 真查解锁状态：BootCompleteReceiver 锁屏时已提前返回，AapService
            // 动态唤醒路径没这道前置，锁屏时凭据存储里的上次协议读不到，
            // 判定为不进，等解锁后的广播/亮屏再说。
            userUnlocked = isUserUnlocked(context),
            bootLoopStrikes = Settings.getBootLoopStrikes(context),
            nowElapsedMs = SystemClock.elapsedRealtime(),
            bootCount = bootCount(context),
            lastLaunchElapsedMs = if (p.contains(KEY_LAST_LAUNCH_ELAPSED)) {
                p.getLong(KEY_LAST_LAUNCH_ELAPSED, -1L).takeIf { it >= 0 }
            } else {
                null
            },
            lastLaunchBootCount = p.getInt(KEY_LAST_LAUNCH_BOOT_COUNT, -1),
            hibernateWake = hibernateWake,
        )
        return EnterPlan(decision, target)
    }

    /**
     * 「亮屏自动打开」（autoStartOnScreenOn，独立显式开关）拉起上次协议：
     * 不看统一开关、不记 boot-loop strike，但拉起目标与 HiCar 按档位拨号/
     * 等插线和开机路径同一口径，不再无条件拉首页盖住 CarPlay 投屏页。
     * 防重复戳照记：亮屏拉过之后同一次点火的 ACC/开机广播不再重复拉。
     */
    fun launchLastProtocolForScreenOn(context: Context): Boolean {
        val target = try {
            lastProtocol(context)
        } catch (e: Exception) {
            AppLog.w("AutoEnter: 亮屏读上次协议失败，按 CarLink 处理: ${e.message}")
            Protocol.CARLINK
        }
        return launchLastProtocol(
            context,
            EnterPlan(
                UsbArbitrationPolicy.BootEnterDecision(
                    enter = true,
                    reason = UsbArbitrationPolicy.BootEnterReason.ENTER,
                ),
                target,
            ),
        )
    }

    /**
     * 拉起上次协议：CarPlay 直进投屏页（会话由投屏页按档位起）；
     * 其余进首页（Tab/模式按持久化恢复，CarLink 链路由 MainActivity.onCreate 起），
     * HiCar 再按档位补一脚：有线等插线、无线拨最近连成功过的手机。
     * 先记防重复戳再拉起，同一次开机连发广播只认第一条。
     */
    fun launchLastProtocol(context: Context, plan: EnterPlan): Boolean {
        recordLaunch(context)
        val overlay = try {
            android.provider.Settings.canDrawOverlays(context)
        } catch (e: Exception) {
            false
        }
        AppLog.i(
            "AutoEnter: 开机进上次协议 ${plan.target} overlay=$overlay api=${Build.VERSION.SDK_INT}",
        )
        return try {
            when (plan.target) {
                Protocol.CARPLAY -> context.startActivity(
                    Intent(context, CarPlayProjectionActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                        )
                        putExtra(EXTRA_AUTO_ENTER_TRIGGER, plan.target.name)
                    },
                )
                else -> {
                    context.startActivity(
                        Intent(context, MainActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                            )
                            putExtra(MainActivity.EXTRA_LAUNCH_SOURCE, "Boot auto-start")
                            putExtra(EXTRA_AUTO_ENTER_TRIGGER, plan.target.name)
                        },
                    )
                    if (plan.target == Protocol.HICAR) {
                        // 与 MainActivity.handleBootLaunch 同一口径：按档位决定
                        // 等插线还是无线回连（waitForCable 看 hicarWired）。
                        val app = context.applicationContext as? HiCarApp
                        if (BootStart.waitForCable(context)) {
                            app?.connection?.start()
                        } else {
                            app?.wireless?.onAppForeground()
                        }
                    }
                }
            }
            true
        } catch (e: RuntimeException) {
            AppLog.e("AutoEnter: 拉起上次协议 ${plan.target} 失败", e)
            false
        }
    }

    private fun recordLaunch(context: Context) {
        try {
            prefs(context).edit()
                .putLong(KEY_LAST_LAUNCH_ELAPSED, SystemClock.elapsedRealtime())
                .putInt(KEY_LAST_LAUNCH_BOOT_COUNT, bootCount(context))
                .apply()
        } catch (e: Exception) {
            AppLog.d("AutoEnterCarPlay: 记防重复戳失败: ${e.message}")
        }
    }

    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                android.provider.Settings.Global.getInt(
                    context.contentResolver,
                    android.provider.Settings.Global.BOOT_COUNT,
                    -1,
                )
            } catch (e: Exception) {
                -1
            }
        } else {
            -1
        }

    /** 与 Settings 里其它开机自启标志同一个设备保护存储文件，解锁前可读。 */
    private fun prefs(context: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
                .getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
        } else {
            context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
        }

    private const val DEVICE_PREFS_NAME = "settings_device_protected"
    private const val KEY_ENABLED = "auto-enter-carplay"
    private const val KEY_MIGRATED = "auto-enter-last-protocol-migrated"
    private const val KEY_MIGRATION_VERSION = "auto-enter-migration-version"
    private const val KEY_LAST_LAUNCH_ELAPSED = "auto-enter-carplay-last-elapsed"
    private const val KEY_LAST_LAUNCH_BOOT_COUNT = "auto-enter-carplay-last-boot-count"
}

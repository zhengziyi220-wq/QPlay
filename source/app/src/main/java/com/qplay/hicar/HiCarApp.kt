package com.qplay.hicar

import android.app.Application
import android.content.Context
import android.util.Log
import com.qplay.hicar.startup.BootStart
import com.qplay.hicar.startup.ProjectionSurfacer
import com.qplay.hicar.wifi.CarHotspotAuto
import com.qplay.hicar.wifi.ScanPause
import com.qplay.hicar.wifi.createCarHotspotAuto
import com.qplay.hicar.wifi.createScanPause
import com.qplay.hicar.wireless.LePairingNames
import com.qplay.hicar.wireless.WirelessController

/**
 * HiCar 子系统的进程级容器（对应 OpenHC 的 `OpenHcApp`）。
 *
 * QPlay 自己的 `com.andrerinas.openheadunit.App` 继承本类，于是进程里同时有原有初始化与 HiCar 的单例：
 * 无线链路需要唯一的调度器，以及「界面是否可见」「WiFi 扫描暂停」「自动打开车机热点」这些跨 Activity/Service 的状态。
 *
 * 为什么不做成独立 Application：清单里只能声明一个 `android:name`，替换掉 `App` 会丢掉崩溃兜底、主题、
 * 开机自启同步等既有初始化。
 */
abstract class HiCarApp : Application() {

    private val connectionLazy = lazy {
        ConnectionController(
            this,
            wirelessBusy = {
                // 无线 CONNECTING/投屏中/STOPPING 收尾中都不许有线双跑
                // （无线没建过就不算忙，不为查状态建它）。STOPPING 时无线还在
                // 拆热点/蓝牙/解码器，这时起有线抢同一台手机就是双跑。
                wirelessIfCreated?.state?.value?.phase.let {
                    it == com.qplay.hicar.wireless.WirelessPhase.CONNECTING ||
                        it == com.qplay.hicar.wireless.WirelessPhase.PROJECTING ||
                        it == com.qplay.hicar.wireless.WirelessPhase.STOPPING
                }
            },
            wirelessConnecting = {
                // CONNECTING 或 STOPPING：被挡的插线记待办，无线真正结束后续有线
                // （投屏中不记，插线多半只是在充电）。
                wirelessIfCreated?.state?.value?.phase.let {
                    it == com.qplay.hicar.wireless.WirelessPhase.CONNECTING ||
                        it == com.qplay.hicar.wireless.WirelessPhase.STOPPING
                }
            },
            wirelessProjecting = {
                wirelessIfCreated?.state?.value?.phase ==
                    com.qplay.hicar.wireless.WirelessPhase.PROJECTING
            },
            wirelessRestartPending = {
                wirelessIfCreated?.hasPendingRestart == true
            },
        )
    }

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by connectionLazy

    /** 有线调度已经建了才返回它：只想通知它时不为此去建。 */
    internal val connectionIfCreated: ConnectionController?
        get() = if (connectionLazy.isInitialized()) connection else null

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connection.state.value.active },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connection.state.value.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connection.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(this) },
            // 切频段/热点方式要无线重连：这是比插线更新的明确意图，清掉续有线
            // 待办，免得无线收尾时续有线先起、重连被「有线在跑」挡掉。
            onRestartRequested = {
                connectionIfCreated?.clearPendingWiredAfterWireless("无线按新设置重连")
            },
        ).also { controller ->
            controller.addHostListener {
                surfacer.onStateChanged()
                // 无线 CONNECTING 中插线被挡的待办：无线一结束就续有线。
                connectionIfCreated?.onWirelessStateChanged(
                    wirelessProjecting = controller.state.value.phase ==
                        com.qplay.hicar.wireless.WirelessPhase.PROJECTING,
                )
            }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** HiCar 有线/无线任一正在投屏（调度器没建过就不算，不为查状态去建）。唤醒拉起前查，防盖画面。 */
    fun hiCarProjectingIfCreated(): Boolean =
        connectionIfCreated?.state?.value?.phase == Phase.PROJECTING ||
            wirelessIfCreated?.state?.value?.phase ==
            com.qplay.hicar.wireless.WirelessPhase.PROJECTING

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by lazy { createScanPause(this) }

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by lazy { createCarHotspotAuto(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 崩溃报告页跑在 :crash 独立进程，不能在这里做任何业务初始化（否则报告页会被拖死）。
        if (isCrashReportProcess()) {
            Log.i("QPlayHiCar", "crash 进程：跳过 HiCar 初始化")
            return
        }
        // 车机重启后 Launcher 会在用户解锁前拉起本进程（directBootAware 的接收器也会）。
        // 此时凭据加密存储上的 prefs 一读就抛 IllegalStateException，connection 的
        // AppSettings 构造就会把启动搞崩（实机 2026-12-08 连续两次 FATAL）。
        // 这些初始化都不是锁屏阶段必需的，统一等 USER_UNLOCKED 再做。
        if (!isUserUnlockedCompat()) {
            Log.i("QPlayHiCar", "Direct Boot：跳过 HiCar 初始化，等用户解锁")
            waitForUnlock()
            return
        }
        initHiCar()
    }

    private fun initHiCar() {
        if (hiCarInitialized) return
        hiCarInitialized = true
        registerActivityLifecycleCallbacks(uiVisibility)
        // 有线开始时无线让出等回连，有线结束后无线再回到等待。
        connection.addHostListener {
            wireless.onWiredChanged()
            surfacer.onStateChanged()
        }
        // 「开机进上次协议」统一开关 → HiCar 开机接收器启用状态同步（开关在设置页切换时
        // 也会同步，这里兜底：例如旧版本升上来、或开关切换后进程没再起来过）。
        safeInit("开机接收器同步") { BootStart.syncReceiver(this) }
        // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称：现在改回去，蓝牙关着就等它打开。
        safeInit("蓝牙名恢复") { LePairingNames.restoreIfNeeded(this, "应用启动") }
        // 上次暂停了车机 WiFi 扫描、没来得及恢复（进程中途没了）：现在恢复。
        safeInit("WiFi 扫描恢复") { scanPause.recover("应用启动") }
        // 上次自动打开的车机热点没来得及关：现在关掉。
        safeInit("热点恢复") { carHotspotAuto.recover("应用启动") }
    }

    private fun safeInit(label: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w("QPlayHiCar", "启动初始化[$label]异常（忽略）: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun isUserUnlockedCompat(): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            (getSystemService(Context.USER_SERVICE) as? android.os.UserManager)?.isUserUnlocked != false
        } else true
    } catch (_: Throwable) {
        true // 老 ROM 上读不到就按已解锁走，和 App.isUserUnlocked() 的策略一致
    }

    private fun waitForUnlock() {
        try {
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_USER_UNLOCKED)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(unlockReceiver, filter)
            }
        } catch (t: Throwable) {
            Log.w("QPlayHiCar", "注册解锁监听失败（按已解锁处理）: $t")
            initHiCar()
        }
    }

    private val unlockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            try {
                if (context.applicationContext != null) unregisterReceiver(this)
            } catch (_: Throwable) {
            }
            Log.i("QPlayHiCar", "用户已解锁：补做 HiCar 初始化")
            initHiCar()
        }
    }

    private var hiCarInitialized = false

    private fun isCrashReportProcess(): Boolean = try {
        com.qplay.app.CrashCollector.isCrashReportProcess(this)
    } catch (t: Throwable) {
        false
    }

    private companion object {
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}

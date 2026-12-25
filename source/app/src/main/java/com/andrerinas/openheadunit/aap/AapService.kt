package com.andrerinas.openheadunit.aap

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.app.BootCompleteReceiver
import com.andrerinas.openheadunit.app.WifiAutoStartReceiver
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.LogExporter
import com.andrerinas.openheadunit.utils.NightModeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.location.GpsLocationService
import com.andrerinas.openheadunit.utils.LocaleHelper
import com.andrerinas.openheadunit.utils.Settings
import android.content.pm.ServiceInfo
import android.os.Bundle

/**
 * 前台保活服务（ICCOA-only 版本）。
 *
 * QPlay 的手机端协议已换成 ICCOA CarLink（小米 CarWith），Android Auto 的连接、无线、USB、
 * MediaSession 等机制已整体移除。本服务保留的是与协议无关的壳：
 *
 * - 前台通知（保活）
 * - 夜动模式（NightModeManager 构造 + 夜间切换按键的 REQUEST_NIGHT_MODE_UPDATE 响应；
 *   ICCOA 会话的昼夜判定走 com.qplay.app.DayNightProbe 独立链路）
 * - 唤醒/自启（SCREEN_ON、OEM ACC 意图、Hibernate 检测 → 启动 MainActivity）
 * - 日志后端同步（AppLog/LogExporter）
 * - 动态注册的自启辅助接收器（WifiAutoStartReceiver、蓝牙链路观测）
 *
 * 投屏连接本身由 ICCOA ProjectionActivity 与 ICCOA SDK 负责，不经过本服务；
 * CommManager 在 ICCOA-only 构建里只承担按键回传，这里不再观察它的状态机。
 */
class AapService : Service() {

    // SupervisorJob prevents a child coroutine failure from cancelling the whole scope
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var nightModeManager: NightModeManager? = null
    private var wifiAutoStartReceiver: WifiAutoStartReceiver? = null

    private var settingsPrefs: SharedPreferences? = null
    private val settings: Settings by lazy { App.provide(this).settings }

    private val settingsPreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Settings.KEY_LOG_SOURCE || key == Settings.KEY_LOG_LEVEL || key == Settings.KEY_LOG_CAPTURE_ENABLED) {
                serviceScope.launch(Dispatchers.IO) {
                    try {
                        syncLogBackendState()
                    } catch (e: Exception) {
                        AppLog.e("LogExporter: failed to sync state", e)
                    }
                }
            }
        }

    private fun syncLogBackendState() {
        AppLog.init(settings, this@AapService)

        if (settings.logSource == Settings.LogSource.APPLOG_FILE) {
            if (LogExporter.isCapturing) {
                LogExporter.stopCapture()
                AppLog.d("LogExporter: stopped because logSource=APPLOG_FILE")
            }
            return
        }

        val newLogLevel = settings.exporterLogLevel
        val exporterCaptureEnabled = settings.exporterCaptureEnabled
        val isCapturing = LogExporter.isCapturing
        val currentLogLevel = LogExporter.currentLevel

        if (!exporterCaptureEnabled || newLogLevel == LogExporter.LogLevel.SILENT) {
            if (isCapturing) {
                LogExporter.stopCapture()
                AppLog.d("LogExporter: stopped (enabled=$exporterCaptureEnabled, level=${newLogLevel.name})")
            }
        } else if (!isCapturing || currentLogLevel != newLogLevel) {
            LogExporter.startCapture(this@AapService, newLogLevel)
            AppLog.d("LogExporter: started with level ${newLogLevel.name}")
        }
    }

    /**
     * Set to `true` before calling [stopSelf] or entering [onDestroy] to suppress any
     * flow observers that would otherwise update the already-dismissed notification.
     */
    private var isDestroying = false

    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * Partial wake lock acquired when the service starts from boot/screen-on.
     * Keeps the CPU active while the head unit runs without ACC, making the
     * service harder for MediaTek's background power saving to kill.
     */
    private var bootWakeLock: PowerManager.WakeLock? = null

    /** 上次「re-arming」日志时刻，配合 [REARM_LOG_THROTTLE_MS] 防 BT ACL 抖动刷屏。 */
    @Volatile private var lastRearmLogAtMs = 0L

    private val commManager get() = App.provide(this).commManager

    // Receives ACTION_REQUEST_NIGHT_MODE_UPDATE broadcasts sent by the key-binding handler
    // and the night-mode settings UI when the user changes or toggles night mode.
    private val nightModeUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_REQUEST_NIGHT_MODE_UPDATE) {
                AppLog.i("Received request to resend night mode state")
                nightModeManager?.resendCurrentState()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Wake detection for hibernate/quick boot head units
    // -------------------------------------------------------------------------

    /**
     * Timestamp (elapsedRealtime) when the screen last turned off.
     * Used to measure how long the device was asleep and distinguish a normal
     * screen timeout from a hibernate wake (car ACC off → on).
     */
    private var screenOffTimestamp = 0L

    /**
     * Debounce: last time [onHibernateWake] actually ran.
     * Prevents double-triggering when both BootCompleteReceiver and this dynamic
     * receiver fire for the same wake event.
     */
    private var lastWakeHandledTimestamp = 0L

    /**
     * Runtime-registered receiver for system wake/boot/power/screen events.
     *
     * On Chinese head units with Quick Boot (hibernate/resume), standard broadcasts
     * like BOOT_COMPLETED often don't fire after waking. This receiver serves two purposes:
     *
     * 1. **Diagnostic logging:** Logs every received system event with the
     *    "WakeDetect:" prefix so users can export logs and we can see which
     *    broadcasts their specific head unit sends (or doesn't send) on wake.
     *
     * 2. **Universal wake detection:** Uses ACTION_SCREEN_ON (which fires on ALL
     *    devices after hibernate) combined with screen-off duration tracking to
     *    detect hibernate wakes and trigger auto-start — regardless of which OEM
     *    boot/ACC intents the device sends.
     *
     * ACTION_SCREEN_ON can only be received by dynamically registered receivers,
     * not manifest-declared ones — that's why the manifest-based BootCompleteReceiver
     * can't catch it and we need this service-based approach.
     */
    private val wakeDetectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return

            when (action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffTimestamp = SystemClock.elapsedRealtime()
                    AppLog.i("WakeDetect: SCREEN_OFF")
                }
                Intent.ACTION_SCREEN_ON -> {
                    val now = SystemClock.elapsedRealtime()
                    val offDuration = if (screenOffTimestamp > 0) now - screenOffTimestamp else -1L
                    val offSec = if (offDuration >= 0) offDuration / 1000 else -1L
                    screenOffTimestamp = 0

                    AppLog.i("WakeDetect: SCREEN_ON (screen was off for ${offSec}s)")

                    val settings = App.provide(this@AapService).settings

                    // "Start on screen on" — triggers on every SCREEN_ON, designed for
                    // head units that never truly power off (quick boot / always-on).
                    if (settings.autoStartOnScreenOn) {
                        AppLog.i("WakeDetect: start-on-screen-on enabled, triggering auto-start")
                        onScreenOnAutoStart()
                    } else if (offDuration > HIBERNATE_WAKE_THRESHOLD_MS) {
                        // Hibernate wake detection — only for longer sleeps
                        AppLog.i("WakeDetect: hibernate wake detected (off for ${offSec}s > ${HIBERNATE_WAKE_THRESHOLD_MS / 1000}s threshold)")
                        onHibernateWake(action, "SCREEN_ON after ${offSec}s sleep", hibernateWake = true)
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    AppLog.i("WakeDetect: USER_PRESENT")
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    AppLog.i("WakeDetect: POWER_CONNECTED")
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    AppLog.i("WakeDetect: POWER_DISCONNECTED")
                }
                else -> {
                    // OEM boot/ACC/wake intents — log with extras for diagnostics
                    AppLog.i("WakeDetect: $action")
                    val extras = intent.extras
                    if (extras != null && !extras.isEmpty) {
                        val extrasStr = extras.keySet().joinToString { "$it=${extras.get(it)}" }
                        AppLog.i("WakeDetect: extras: $extrasStr")
                    }
                    // Any OEM boot/ACC intent received dynamically = definite wake
                    onHibernateWake(action, action)
                }
            }
        }
    }

    /**
     * Called when we've confidently detected a hibernate wake (screen was off for
     * a long time, or an OEM boot/ACC intent was received by the dynamic receiver).
     *
     * 与 BootCompleteReceiver 同一统一闸门（「开机进上次协议」开关/上次协议/
     * boot-loop/防重复/锁屏）：旧实现只看旧键 autoStartOnBoot 就拉首页，
     * 绕过全部闸门、盖住 CarPlay 投屏页、HiCar 也不按档位拨号/等插线。
     * 长熄屏亮屏（[hibernateWake]）等同 ACC 点火判定。
     */
    private fun onHibernateWake(action: String?, trigger: String, hibernateWake: Boolean = false) {
        // Debounce: don't re-trigger within 10 seconds (covers BootCompleteReceiver + this)
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeHandledTimestamp < 10_000) {
            AppLog.i("WakeDetect: wake already handled ${(now - lastWakeHandledTimestamp) / 1000}s ago, skipping ($trigger)")
            return
        }
        lastWakeHandledTimestamp = now

        if (alreadyProjectingOrConnecting()) {
            AppLog.i("WakeDetect: already connected/connecting/projecting, skipping ($trigger)")
            return
        }

        val plan = com.andrerinas.openheadunit.app.AutoEnterCarPlay
            .evaluateLastProtocol(this, action, hibernateWake)
        if (!plan.decision.enter) {
            AppLog.i("WakeDetect: 统一闸门不进（${plan.decision.reason}，trigger=$trigger）")
            return
        }
        AppLog.i("WakeDetect: 统一闸门放行，进上次协议 ${plan.target}（trigger=$trigger）")
        com.andrerinas.openheadunit.app.AutoEnterCarPlay.launchLastProtocol(this, plan)
        if (plan.decision.takeBootLoopStrike) {
            // 与 BootCompleteReceiver 同一套 strike：真冷启动记一笔，服务活满
            // HEALTHY_RUN_MS 后清（scheduleBootLoopStrikeClear 在 onCreate 排）。
            val strikes = BootLoopPolicy.nextStrikes(Settings.getBootLoopStrikes(this))
            Settings.setBootLoopStrikes(this, strikes)
            AppLog.i("WakeDetect: auto-enter ${plan.target} boot-start #$strikes since the last healthy run")
        }
    }

    /**
     * 已有协议在连接/投屏：唤醒拉起只会盖住正在投的画面（旧实现拉首页盖
     * CarPlay 投屏页就是这么来的）。CarLink 看 CommManager，CarPlay 看
     * 会话状态，HiCar 看已建调度器的投屏阶段（不为查状态新建调度器）。
     */
    private fun alreadyProjectingOrConnecting(): Boolean {
        if (commManager.isConnected ||
            commManager.connectionState.value is CommManager.ConnectionState.Connecting) {
            return true
        }
        if (com.andrerinas.openheadunit.carplay.CarPlayRuntime.state.value.connected) return true
        val hiCarApp = application as? com.qplay.hicar.HiCarApp
        return hiCarApp?.hiCarProjectingIfCreated() == true
    }

    /**
     * Called on every SCREEN_ON when "Start on screen on" is enabled.
     * Designed for head units that never truly power off — screen on = car turned on.
     */
    private fun onScreenOnAutoStart() {
        // Debounce: don't re-trigger within 5 seconds
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeHandledTimestamp < 5_000) {
            AppLog.i("WakeDetect: screen-on auto-start already handled recently, skipping")
            return
        }
        lastWakeHandledTimestamp = now

        // Acquire wake lock to resist power saving cleanup on Quick Boot devices
        acquireBootWakeLock()

        if (alreadyProjectingOrConnecting()) {
            AppLog.i("WakeDetect: already connected/connecting/projecting, skipping screen-on auto-start")
            return
        }

        // 「亮屏自动打开」是独立显式开关，不看统一开关；但拉起目标走上次协议
        // （CarPlay 直进投屏页、HiCar 按档位拨号/等插线），不再拉首页盖投屏页。
        AppLog.i("WakeDetect: launching last protocol on screen on")
        com.andrerinas.openheadunit.app.AutoEnterCarPlay.launchLastProtocolForScreenOn(this)
    }

    override fun onBind(intent: Intent): IBinder? = null

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        AppLog.i("AapService creating...")

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, createNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, createNotification())
            }
        } catch (e: Exception) {
            AppLog.e("ForegroundServiceStartNotAllowedException/Exception caught in onCreate: ${e.message}", e)
            stopSelf()
            return
        }
        setupNightMode()
        registerReceivers()

        // Handle immediate WiFi auto-start check (e.g. if already connected on boot/wake)
        WifiAutoStartReceiver.checkAndStart(this)

        settingsPrefs = getSharedPreferences("settings", MODE_PRIVATE).also { prefs ->
            prefs.registerOnSharedPreferenceChangeListener(settingsPreferenceListener)
        }

        AppLog.init(settings, this)
        syncLogBackendState()

        if (BuildConfig.ICCOA_ONLY) {
            AppLog.i("AapService: ICCOA-only build — the Android Auto stack has been removed; keep-alive only.")
        }
        scheduleBootLoopStrikeClear()
    }

    /** Initialises [NightModeManager] (signal sources + resend hook for the night-mode UI). */
    private fun setupNightMode() {
        nightModeManager = NightModeManager(this, App.provide(this).settings) { isNight ->
            AppLog.i("NightMode update: $isNight")
            // Also notify local components (the ICCOA session's own day/night channel is
            // driven by com.qplay.app.DayNightProbe, independently of this callback).
            val intent = Intent(ACTION_NIGHT_MODE_CHANGED).apply {
                setPackage(packageName)
                putExtra("isNight", isNight)
            }
            sendBroadcast(intent)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun registerReceivers() {
        ContextCompat.registerReceiver(
            this, nightModeUpdateReceiver,
            IntentFilter(ACTION_REQUEST_NIGHT_MODE_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // WiFi Auto-start: Dynamic registration for reliability on Android 8+
        wifiAutoStartReceiver = WifiAutoStartReceiver()
        ContextCompat.registerReceiver(
            this, wifiAutoStartReceiver,
            IntentFilter(android.net.wifi.WifiManager.NETWORK_STATE_CHANGED_ACTION),
            ContextCompat.RECEIVER_EXPORTED
        )
        AppLog.i("Registered dynamic WiFi Auto-start receiver")

        // 蓝牙链路双向观测：动态注册，绕开 Android 8+ 对隐式广播的限制。
        // 静态注册的那条（AutoStartReceiver）只处理 ACL_CONNECTED，掉线时刻在报表里是空白 ——
        // 而 ICCOA 的控制通道跑在蓝牙上，断连原因的头号嫌疑正好落在那个空白里。
        ContextCompat.registerReceiver(
            this, com.qplay.app.BtLinkMonitor(),
            com.qplay.app.BtLinkMonitor.filter(),
            ContextCompat.RECEIVER_EXPORTED
        )
        AppLog.i("Registered dynamic BT link monitor (ACL 连/断 + A2DP/HFP)")

        // USB 插拔观测（0.7.14，0.7.18 改幂等）：ICCOA 有线检测在 SDK 内部，插没插上线报表里之前是空白。
        // 动态注册接 ATTACH/DETACH，连 VID/PID 和当前档位一起进日志；0.7.18 起无权限时主动调
        // requestPermission()（CarLink 同款），不再只靠清单过滤器自动授权。
        com.qplay.app.UsbPlugMonitor.ensureRegistered(this)

        // Wake detection receiver: catches SCREEN_ON, SCREEN_OFF, POWER_CONNECTED,
        // and all known OEM boot/ACC intents. Enables hibernate wake detection on
        // Quick Boot head units where BOOT_COMPLETED never fires.
        val wakeFilter = IntentFilter().apply {
            // Screen events (only receivable by dynamic receivers on Android 8+)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            // Power events
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            // Standard boot (dynamic duplicate — BootCompleteReceiver handles manifest side)
            addAction(Intent.ACTION_BOOT_COMPLETED)
            addAction(Intent.ACTION_LOCKED_BOOT_COMPLETED)
            // Quick boot variants
            addAction("android.intent.action.QUICKBOOT_POWERON")
            addAction("com.htc.intent.action.QUICKBOOT_POWERON")
            // MediaTek IPO (Instant Power On)
            addAction("com.mediatek.intent.action.QUICKBOOT_POWERON")
            addAction("com.mediatek.intent.action.BOOT_IPO")
            // FYT / GLSX head units (ACC ignition wake)
            addAction("com.fyt.boot.ACCON")
            addAction("com.glsx.boot.ACCON")
            addAction("android.intent.action.ACTION_MT_COMMAND_SLEEP_OUT")
            // Microntek / MTCD / PX3 head units (ACC wake)
            addAction("com.cayboy.action.ACC_ON")
            addAction("com.carboy.action.ACC_ON")
        }
        ContextCompat.registerReceiver(
            this, wakeDetectReceiver,
            wakeFilter,
            ContextCompat.RECEIVER_EXPORTED
        )
        AppLog.i("Registered wake detection receiver (${wakeFilter.countActions()} actions)")
    }

    private fun acquireWifiLock() {
        if (wifiLock == null) {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "HeadunitRevived:Connection")
        }
        if (wifiLock?.isHeld == false) {
            wifiLock?.acquire()
            AppLog.i("WifiLock acquired (HIGH_PERF)")
        }
    }

    private fun releaseWifiLock() {
        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
            AppLog.i("WifiLock released")
        }
    }

    /**
     * Acquires a partial wake lock to resist MediaTek/Reglink background power
     * saving that force-stops third-party apps when ACC is off.
     * The wake lock has a 10-minute timeout as a safety net.
     */
    private fun acquireBootWakeLock() {
        if (bootWakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        bootWakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "HeadunitRevived::BootAutoStart"
        ).apply {
            acquire(10 * 60 * 1000L) // 10 minute timeout
        }
        AppLog.i("Boot WakeLock acquired (10min timeout)")

        // Log battery optimization status for diagnostics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val exempt = pm.isIgnoringBatteryOptimizations(packageName)
            AppLog.i("Battery optimization exempt: $exempt")
        }
    }

    private fun releaseBootWakeLock() {
        if (bootWakeLock?.isHeld == true) {
            bootWakeLock?.release()
            AppLog.i("Boot WakeLock released")
        }
        bootWakeLock = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        com.andrerinas.openheadunit.hud.BydNavigationOutputs.stop()
        com.andrerinas.openheadunit.cluster.ClusterProjectionController.onSessionStopped()
        AppLog.i("AapService: onTaskRemoved — attempting restart")
        try {
            val restartIntent = Intent(this, AapService::class.java)
            ContextCompat.startForegroundService(this, restartIntent)
        } catch (e: Exception) {
            AppLog.e("AapService: failed to restart after task removal: ${e.message}")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        com.andrerinas.openheadunit.hud.BydNavigationOutputs.stop()
        com.andrerinas.openheadunit.cluster.ClusterProjectionController.onSessionStopped()
        AppLog.i("AapService destroying... (wakeLock held=${bootWakeLock?.isHeld == true})")
        isDestroying = true
        settingsPrefs?.unregisterOnSharedPreferenceChangeListener(settingsPreferenceListener)
        settingsPrefs = null
        releaseBootWakeLock()
        releaseWifiLock()
        stopForeground(true)
        commManager.destroy()
        nightModeManager?.stop()
        stopService(GpsLocationService.intent(this))
        try {
            unregisterReceiver(nightModeUpdateReceiver)
        } catch (_: Exception) {}
        try { unregisterReceiver(wakeDetectReceiver) } catch (_: Exception) {}
        try { wifiAutoStartReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        // 监测点随服务一起消失，报告里的注册时刻必须同步清零，否则会把「没在监听」误读成「在监听但没事件」。
        com.qplay.app.UsbPlugMonitor.markRegistered(0L)
        try { serviceScope.cancel() } catch (_: Exception) {}
        try { LogExporter.stopCapture() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, createNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, createNotification())
            }
        } catch (e: Exception) {
            AppLog.e("ForegroundServiceStartNotAllowedException/Exception caught in onStartCommand: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        // Handle stop before re-posting the notification to avoid a flash
        if (intent?.action == ACTION_STOP_SERVICE) {
            AppLog.i("Stop action received. Broadcasting finish request to activities.")
            sendBroadcast(Intent("com.andrerinas.openheadunit.ACTION_FINISH_ACTIVITIES").apply {
                setPackage(packageName)
            })
            isDestroying = true
            if (commManager.isConnected) commManager.disconnect(sendByeBye = true)
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        // Acquire a partial wake lock on any boot/screen-on start to resist
        // aggressive power saving on MediaTek/Reglink head units that force-stop
        // third-party apps when ACC is off after a Quick Boot reboot.
        if (intent?.getBooleanExtra(BootCompleteReceiver.EXTRA_BOOT_START, false) == true ||
            intent?.action == ACTION_CHECK_USB) {
            acquireBootWakeLock()
        }

        if (intent?.getBooleanExtra(BootCompleteReceiver.EXTRA_BOOT_START, false) == true) {
            // 旧入口（现无发送方，保留兼容）：同样走统一闸门进上次协议，
            // 不再无条件拉首页绕过开关/boot-loop/防重复。
            onHibernateWake(Intent.ACTION_BOOT_COMPLETED, "EXTRA_BOOT_START")
        }

        when (intent?.action) {
            ACTION_START_WIRELESS,
            ACTION_START_WIRELESS_SCAN,
            ACTION_STOP_WIRELESS,
            ACTION_NATIVE_AA_POKE,
            ACTION_NEARBY_CONNECT,
            ACTION_BT_AUTO_START          -> {
                // Android Auto 的连接方式已随 AA 栈移除。保留这些 action 常量是为了不破坏
                // 仍会发送它们的自启接收器 / UI；ICCOA 构建里它们只是空操作。
                if (SystemClock.elapsedRealtime() - lastRearmLogAtMs > REARM_LOG_THROTTLE_MS) {
                    lastRearmLogAtMs = SystemClock.elapsedRealtime()
                    AppLog.i("AapService: AA-only action '${intent?.action}' ignored (ICCOA-only build).")
                }
            }
            ACTION_DISCONNECT            -> {
                AppLog.i("Disconnect action received.")
                // disconnect() has its own early-return when already Disconnected.
                commManager.disconnect()
            }
            ACTION_CHECK_USB             -> {
                // AA USB accessory 机制已移除；保留 action 以兼容 BootCompleteReceiver /
                // AutomationActivity 的既有发送方。这里仅承担 boot 唤醒保活的职责（上方已处理）。
                AppLog.d("AapService: ACTION_CHECK_USB is a no-op (AA USB removed).")
            }
            else                         -> {
                // Plain start (no action): keep-alive only.
            }
        }
        return START_STICKY
    }

    // -------------------------------------------------------------------------
    // Notification
    // -------------------------------------------------------------------------

    private fun createNotification(): Notification {
        val stopPendingIntent = PendingIntent.getService(
            this, 0,
            Intent(this, AapService::class.java).apply { action = ACTION_STOP_SERVICE },
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val contentText = if (commManager.isConnected)
            getString(R.string.notification_projection_active)
        else
            getString(R.string.notification_service_running)

        return NotificationCompat.Builder(this, App.defaultChannel)
            .setSmallIcon(R.drawable.ic_stat_aa)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(PendingIntent.getActivity(
                this, 101, notificationIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            ))
            .addAction(R.drawable.ic_exit_to_app_white_24dp, getString(R.string.exit), stopPendingIntent)
            .build()
    }

    private fun updateNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.notify(1, createNotification())
    }

    // -------------------------------------------------------------------------
    // Boot-loop guard
    // -------------------------------------------------------------------------

    /**
     * Clears the strikes once this run has lasted long enough to count as healthy.
     *
     * Deliberately time-based rather than hung off a successful connection: on the head unit this
     * guard was written for, one cycle reached a complete projection session with audio playing and
     * the system died anyway, so a connection-based signal would reset the count every pass.
     */
    private fun scheduleBootLoopStrikeClear() {
        if (Settings.getBootLoopStrikes(this) == 0) return
        serviceScope.launch {
            delay(BootLoopPolicy.HEALTHY_RUN_MS)
            AppLog.i("AapService: This run has lasted ${BootLoopPolicy.HEALTHY_RUN_MS / 1000}s. Clearing the boot-loop strikes.")
            Settings.setBootLoopStrikes(this@AapService, 0)
        }
    }

    // -------------------------------------------------------------------------
    // Companion
    // -------------------------------------------------------------------------

    companion object {
        /** 「re-arming / no-op action」日志节流：BT ACL 每连一次都会触发，5 分钟内只记第一次。 */
        private const val REARM_LOG_THROTTLE_MS = 300_000L

        /**
         * If set to `true`, the service will call [System.exit] at the very end of [onDestroy].
         * Unused on ICCOA-only builds: only the removed AA disconnect path ever set it.
         * Kept as part of the service's companion surface.
         */
        var killProcessOnDestroy: Boolean = false

        // Service action strings used with startService() and sendBroadcast()
        const val ACTION_START_WIRELESS            = "com.andrerinas.openheadunit.ACTION_START_WIRELESS"
        const val ACTION_BT_AUTO_START              = "com.andrerinas.openheadunit.ACTION_BT_AUTO_START"
        const val ACTION_START_WIRELESS_SCAN       = "com.andrerinas.openheadunit.ACTION_START_WIRELESS_SCAN"
        const val ACTION_STOP_WIRELESS             = "com.andrerinas.openheadunit.ACTION_STOP_WIRELESS"
        const val ACTION_NATIVE_AA_POKE            = "com.andrerinas.openheadunit.ACTION_NATIVE_AA_POKE"
        const val ACTION_NEARBY_CONNECT             = "com.andrerinas.openheadunit.ACTION_NEARBY_CONNECT"
        const val ACTION_CHECK_USB                 = "com.andrerinas.openheadunit.ACTION_CHECK_USB"
        const val ACTION_STOP_SERVICE              = "com.andrerinas.openheadunit.aap.action.STOP_SERVICE"
        const val ACTION_DISCONNECT                = "com.andrerinas.openheadunit.ACTION_DISCONNECT"
        const val ACTION_REQUEST_NIGHT_MODE_UPDATE = "com.andrerinas.openheadunit.aap.action.REQUEST_NIGHT_MODE_UPDATE"
        const val ACTION_NIGHT_MODE_CHANGED      = "com.andrerinas.openheadunit.ACTION_NIGHT_MODE_CHANGED"

        /** Screen-off duration (ms) above which SCREEN_ON is treated as a hibernate wake.
         *  60 seconds filters out normal screen timeouts while catching any hibernate/quick boot. */
        private const val HIBERNATE_WAKE_THRESHOLD_MS = 60_000L
    }
}

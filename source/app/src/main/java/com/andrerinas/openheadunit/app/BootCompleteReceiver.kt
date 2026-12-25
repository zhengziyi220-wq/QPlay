package com.andrerinas.openheadunit.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.BootLoopPolicy
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import android.os.UserManager
import android.os.Build

class BootCompleteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in BOOT_ACTIONS) return

        AppLog.i("Boot auto-start: received action=$action")

        val isLocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && 
                      !(context.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked

        if (isLocked) {
            AppLog.w("BootCompleteReceiver: Device is locked. Cannot start AapService yet. Waiting for user unlock.")
            return
        }

        val screenOnEnabled = Settings.isAutoStartOnScreenOnEnabled(context)
        val usbEnabled = Settings.isAutoStartOnUsbEnabled(context)
        val wifiEnabled = Settings.isAutoStartOnWifiEnabled(context)

        // 「开机进上次协议」统一开关（0.12.0 合并三套旧开机自启）：开着时按上次实际
        // 协议进（CarPlay 直进投屏页，HiCar/CarLink/CarLife 进首页对应 Tab 起链）。
        // 旧「开机自启拉首页」分支已并入这里，不再单独走；亮屏/USB/WiFi 监听分支保留。
        val plan = AutoEnterCarPlay.evaluateLastProtocol(context, action)
        val autoEnter = plan.decision
        if (autoEnter.enter) {
            AutoEnterCarPlay.launchLastProtocol(context, plan)
            if (autoEnter.takeBootLoopStrike) {
                // 与下面 boot 分支同一套 strike：真冷启动记一笔，AapService 活满
                // HEALTHY_RUN_MS 后清；自动进入若把系统带崩，攒满后判定会暂停进入。
                val strikes = BootLoopPolicy.nextStrikes(Settings.getBootLoopStrikes(context))
                Settings.setBootLoopStrikes(context, strikes)
                AppLog.i("Boot auto-start: auto-enter ${plan.target} boot-start #$strikes since the last healthy run")
            }
            // 服务照常起来保活（也负责清 strike），但不带 EXTRA_BOOT_START：
            // 那会让 AapService 再拉首页，和刚拉起的投屏页抢前台。借 ACTION_CHECK_USB
            // 的保活 + boot wake lock（该 action 本身是 no-op），其余自启分支
            // （亮屏 / USB / WiFi 监听）靠服务活着即可，不再单独走。
            try {
                val serviceIntent = Intent(context, AapService::class.java).apply {
                    this.action = AapService.ACTION_CHECK_USB
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: RuntimeException) {
                // ACC 广播在部分系统上不在前台服务豁免名单里；投屏页已经拉起，
                // 服务没起来只丢保活，不能把接收器带崩。
                AppLog.w("Boot auto-start: auto-enter keep-alive service start failed: ${e.message}")
            }
            return
        }
        if (autoEnter.reason != com.qplay.app.UsbArbitrationPolicy.BootEnterReason.DISABLED) {
            AppLog.i("Boot auto-start: auto-enter last protocol not entered (${autoEnter.reason}, target=${plan.target})")
        }

        // 统一开关关着（或 boot-loop 暂停/重复广播）时不再拉首页；
        // 只保留亮屏/USB/WiFi 监听服务的注册分支。
        if (screenOnEnabled) {
            // "Start on screen on" needs the service alive to register its dynamic
            // SCREEN_ON receiver. On Quick Boot devices this is a real reboot, so
            // the service must be started after boot to listen for future SCREEN_ON.
            AppLog.i("Boot auto-start: screen-on auto-start enabled, starting AapService to register SCREEN_ON receiver (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java)
            ContextCompat.startForegroundService(context, serviceIntent)
        } else if (usbEnabled) {
            // On hibernating head units, USB_DEVICE_ATTACHED may not fire after wake.
            // Start the service in the background so it can register its UsbReceiver
            // and check for already-connected USB devices.
            AppLog.i("Boot auto-start: USB auto-start enabled, starting AapService to check USB (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java).apply {
                this.action = AapService.ACTION_CHECK_USB
            }
            ContextCompat.startForegroundService(context, serviceIntent)
        } else if (wifiEnabled) {
            // Start the service to listen for WiFi connectivity changes dynamically.
            AppLog.i("Boot auto-start: WiFi auto-start enabled, starting AapService to listen for WiFi (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java)
            ContextCompat.startForegroundService(context, serviceIntent)
        } else {
            AppLog.i("Boot auto-start: disabled, skipping")
        }
    }

    companion object {
        const val EXTRA_BOOT_START = "com.andrerinas.openheadunit.EXTRA_BOOT_START"

        // 开机 + 各厂 ACC action 的单一出处在 AutoEnterCarPlayPolicy（纯逻辑、可单测），
        // 与 AndroidManifest 里本接收器的 intent-filter 一一对应，改一处要改两处。
        private val BOOT_ACTIONS = AutoEnterCarPlayPolicy.ALL_ACTIONS
    }
}

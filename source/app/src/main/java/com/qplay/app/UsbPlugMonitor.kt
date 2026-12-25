package com.qplay.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.andrerinas.openheadunit.carplay.CarPlayLinkPreferences
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ProjectionMode
import com.andrerinas.openheadunit.utils.Settings
import com.qplay.app.UsbArbitrationPolicy.DeviceKind
import com.qplay.app.UsbArbitrationPolicy.PermissionAction
import com.qplay.app.UsbArbitrationPolicy.Protocol
import com.qplay.hicar.HiCarApp
import com.qplay.hicar.WirelessPreferences
import com.shilapi.xcertplay.network.PrivilegedPaths

/**
 * 当前协议 + 档位的单一读法（USB 仲裁用）：HiCar Tab 优先，其次投屏模式；
 * 档位各协议读自己的键（CarLink/CarLife=usbLinkPreferred，CarPlay=独立键，
 * HiCar=hicarWired），互不串扰。
 */
object CurrentProtocol {
    fun protocol(context: Context): Protocol = try {
        if (WirelessPreferences(context).homeHiCarTab) Protocol.HICAR
        else when (ProjectionMode.current(context)) {
            ProjectionMode.CARLINK -> Protocol.CARLINK
            ProjectionMode.CARLIFE -> Protocol.CARLIFE
            ProjectionMode.CARPLAY -> Protocol.CARPLAY
        }
    } catch (_: Throwable) {
        Protocol.CARLINK
    }

    fun gearWired(context: Context, protocol: Protocol = protocol(context)): Boolean = try {
        when (protocol) {
            Protocol.HICAR -> WirelessPreferences(context).hicarWired
            Protocol.CARPLAY -> CarPlayLinkPreferences(context).transportWired
            Protocol.CARLINK, Protocol.CARLIFE -> Settings(context).usbLinkPreferred
        }
    } catch (_: Throwable) {
        false
    }

    fun kindOf(device: UsbDevice): DeviceKind = UsbArbitrationPolicy.classifyDevice(
        vendorId = device.vendorId,
        deviceClass = device.deviceClass,
        interfaceClasses = (0 until device.interfaceCount).map {
            device.getInterface(it).interfaceClass
        },
    )
}

/**
 * USB 插拔观测点（0.7.14，QQ 群报障「OPPO 车联有线死活检测不到」催生）。
 *
 * <h3>为什么非补不可</h3>
 *
 * <p>ICCOA 的有线检测（`enableUsbDeviceDetection`）整个跑在 SDK 内部，插没插线、系统有没有
 * 枚举到设备，报表里之前一片空白。报障日志里只见「已启用 USB 有线通道：插上数据线即可尝试连接」
 * 反复刷屏、没有任何接入事件 —— 分不清是「车机口/线不通数据」还是「通了但协议没接上」，
 * 而这两种情况的处置完全不同。手机用数据线接到主机口，哪怕手机端选「仅充电」，系统层也一定会
 * 枚举出 USB 设备；连 ATTACH 事件都没有，基本可断定数据没到车机（充电口/充电线）。
 *
 * <h3>0.7.18 新增：主动请求 USB 授权</h3>
 *
 * <p>拆包对照 CarLink 2.0（com.syncore.carlink 13.0515）：它有 [UsbPlugForwarder] 在设备接入时
 * 主动调 [UsbManager.requestPermission] → 系统弹「要允许…访问…吗？」框 → 用户点允许 → 权限到手。
 * 我们注入的 SDK 从头到尾没调过 requestPermission，只靠清单 USB 过滤器自动授权——标准 ROM 上通，
 * 定制 ROM（车友那台 OPPO，Android 9 test-keys）上不通（perms 一直 false、不弹框、认线卡死）。
 * 这里补上主动请求：接入无权限就调 requestPermission，跟 CarLink 同款机制。
 *
 * <h3>0.12.0 门控（模块 A）</h3>
 *
 * <p>主动授权只在 CarLink 有线档 + 像手机的设备时发（[UsbArbitrationPolicy.decidePermissionRequest]）：
 * HiCar/CarLife/CarPlay 各自有授权路径，监测点再弹就是双框；U 盘/外设、忽略列表、无线档不弹。
 * 另外补扫已插设备（[scanAlreadyPlugged]）：先插线后开 App 时没有 ATTACH 广播，
 * 开 App 时扫一遍 deviceList 按同一套门控处理。
 * HiCar 有线档插上华为/荣耀手机时，在这里先让无线等待让位
 * （yieldToWired(plugged=true)），跳页判定在 MainActivity.handleUsbAttachIntent。
 */
class UsbPlugMonitor : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                val device = extractDevice(intent)
                if (device == null) {
                    AppLog.i("USB 接入（广播未携带设备信息）｜ 当前档位：${currentTabLabel(context)}")
                    return
                }
                handleAttach(context, device, "接入")
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val device = extractDevice(intent)
                if (device == null) {
                    AppLog.i("USB 拔出（广播未携带设备信息）｜ 当前档位：${currentTabLabel(context)}")
                    return
                }
                requestedDevices.remove(deviceKey(device))
                logAttach(context, device, "拔出")
            }
            "android.hardware.usb.action.USB_PERMISSION" -> {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val device = extractDevice(intent)
                val name = device?.deviceName ?: "?"
                if (device != null) requestedDevices.remove(deviceKey(device))
                if (granted) AppLog.i("USB 授权已授予：$name ｜ SDK 将在下次轮询拿到设备")
                else AppLog.i("USB 授权被拒绝：$name")
            }
        }
    }

    private fun handleAttach(context: Context, device: UsbDevice, verb: String) {
        val protocol = CurrentProtocol.protocol(context)
        val gearWired = CurrentProtocol.gearWired(context, protocol)
        val kind = CurrentProtocol.kindOf(device)
        val ignored = try {
            Settings(context).isUsbDeviceIgnored(device.vendorId, device.productId)
        } catch (_: Throwable) {
            false
        }

        // 插线优先：HiCar 有线档真插上华为/荣耀手机，无线还在等扫码/拨号的先让位
        // （无线投屏中 yieldWaiting 自己会挡住，不抢画面）。跳页与否由 MainActivity
        // 按四条件判定，这里只做让位这一件广播侧的事。
        if (protocol == Protocol.HICAR && gearWired && kind == DeviceKind.HUAWEI_PHONE && !ignored) {
            // 无线 CONNECTING/投屏中/STOPPING 收尾中不让位、不双跑（与 decideAttach
            // 同一口径）；只在等扫码/拨号时让位给有线。
            val wireless = (context.applicationContext as? HiCarApp)?.wireless
            val phase = wireless?.state?.value?.phase
            if (phase != com.qplay.hicar.wireless.WirelessPhase.CONNECTING &&
                phase != com.qplay.hicar.wireless.WirelessPhase.PROJECTING &&
                phase != com.qplay.hicar.wireless.WirelessPhase.STOPPING
            ) {
                wireless?.yieldToWired(plugged = true)
            } else {
                AppLog.i("USB $verb：HiCar 无线 $phase 中，插线不让位不双跑")
                if (phase == com.qplay.hicar.wireless.WirelessPhase.CONNECTING ||
                    phase == com.qplay.hicar.wireless.WirelessPhase.STOPPING
                ) {
                    // 记待办：无线结束（且没投上屏）后自动续有线，手机已插着
                    // 不会再有第二次接入广播。
                    (context.applicationContext as? HiCarApp)
                        ?.connection?.notePendingWiredAfterWireless()
                }
            }
        }

        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        val hasPermission = usbManager?.hasPermission(device) == true
        when (UsbArbitrationPolicy.decidePermissionRequest(
            protocol = protocol,
            gearWired = gearWired,
            kind = kind,
            ignored = ignored,
            hasPermission = hasPermission,
        )) {
            PermissionAction.REQUEST -> {
                if (usbManager == null) {
                    logAttach(context, device, verb)
                    return
                }
                if (PrivilegedPaths.tryGrantUsbPermission(context, usbManager, device)) {
                    // 特权自授权成功（priv-app 才可能），不弹窗。
                    logAttach(context, device, "$verb（USB 自授权）")
                } else if (!requestedDevices.add(deviceKey(device))) {
                    // 同一设备广播+补扫重复到达：授权框只弹一次。
                    logAttach(context, device, "$verb（已请求过授权，不重复弹框）")
                } else {
                    AppLog.i("USB $verb：${device.deviceName}（无权限）→ 主动请求 USB 授权")
                    val pi = PendingIntent.getBroadcast(
                        context, 0,
                        Intent(context, UsbPlugMonitor::class.java).apply {
                            setAction("android.hardware.usb.action.USB_PERMISSION")
                        },
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                        else
                            PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    usbManager.requestPermission(device, pi)
                }
            }
            PermissionAction.OWNER_MANAGES ->
                logAttach(context, device, "$verb（授权由 $protocol 自己管，监测点不抢弹窗）")
            PermissionAction.NOT_NEEDED ->
                logAttach(context, device, verb)
        }
    }

    private fun logAttach(context: Context, device: UsbDevice, verb: String) {
        val aoaHint = if (device.vendorId == 0x18D1) "（AOA 配件模式）" else ""
        val ids = "vid=0x%04X pid=0x%04X class=${device.deviceClass}".format(device.vendorId, device.productId)
        AppLog.i("USB $verb：${device.deviceName} $ids$aoaHint ｜ 当前档位：${currentTabLabel(context)}")
    }

    private fun extractDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    /** 档位标签：HiCar Tab 优先，其次投屏模式（CarLink/CarPlay），再带无线/有线。 */
    private fun currentTabLabel(context: Context): String {
        val protocol = CurrentProtocol.protocol(context)
        val link = if (CurrentProtocol.gearWired(context, protocol)) "有线" else "无线"
        val tab = when (protocol) {
            Protocol.HICAR -> "HiCar"
            Protocol.CARLINK -> ProjectionMode.CARLINK.label
            Protocol.CARLIFE -> ProjectionMode.CARLIFE.label
            Protocol.CARPLAY -> ProjectionMode.CARPLAY.label
        }
        return "$tab·$link"
    }

    companion object {
        /**
         * 本监测点最近一次被注册的时刻（0 = 没注册）。
         *
         * <p>0.7.16：这个监测点挂在 {@code AapService} 里动态注册，而 AapService 只在
         * 「开机自启 / 亮屏自启」打开时才启动 —— 关着的时候它压根不存在，报障日志里
         * 一条 USB 行都没有，很容易被误读成「车机没枚举到手机」。把注册时刻摄进设备信息
         * 报告，就能一眼分清「没事件」是没人监听还是真的没插上。
         *
         * <p>0.7.18：改由 [ensureRegistered] 幂等注册，ICCOA SDK 就绪时（[IccoaManager.onInitSuccess]）
         * 也会调一次 —— 不依赖 AapService 自启开关，SDK 活着监测点就活着。
         * 0.12.0：MainActivity.onCreate 也调一次，HiCar/CarPlay 用户（ICCOA 不起链）
         * 同样有监测点 + 补扫。
         */
        @Volatile
        var registeredAt: Long = 0L
            private set

        /** 已请求过授权、还没收到回执的设备（防广播+补扫双框）。 */
        private val requestedDevices = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        /** 本进程是否已补扫过已插设备（先插线后开 App 只扫一次，避免反复弹框）。 */
        @Volatile
        private var scannedAlreadyPlugged = false

        private fun deviceKey(device: UsbDevice): String =
            "${device.deviceName}|${device.vendorId}:${device.productId}"

        /** 唯一注册实例：注册在 applicationContext 上，进程内只注册一次。 */
        private var registeredInstance: UsbPlugMonitor? = null

        @JvmStatic
        fun markRegistered(at: Long) {
            // 旧调用方（AapService.onDestroy）传 0 表示「服务没了」：监测点注册在
            // applicationContext 上并不随服务消失，清零只会让下一次 ensureRegistered
            // 再注册一个新实例——重复广播、实例泄漏。已注册时忽略清零。
            if (at == 0L && registeredInstance != null) return
            registeredAt = at
        }

        @JvmStatic
        @Synchronized
        fun ensureRegistered(context: Context) {
            if (registeredInstance != null) return
            // RECEIVER_EXPORTED 必须带：USB_PERMISSION 回执是系统跨进程发来的，Android 14+
            // 强制要求非纯系统广播的动态注册显式声明导出标志，否则 SecurityException（AapService
            // 创建即崩）。0.7.18 首版漏了这行，K20 Pro（API 36）实测打开 APP 崩溃。
            // 注册在 applicationContext：不绑某个 Service/Activity 的生命周期，
            // 也不随它们销毁而失效/重复注册。
            val instance = UsbPlugMonitor()
            androidx.core.content.ContextCompat.registerReceiver(
                context.applicationContext, instance, filter(),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            registeredInstance = instance
            registeredAt = System.currentTimeMillis()
            AppLog.i("USB 插拔监测点 + 主动授权请求已注册")
        }

        /**
         * 补扫已插设备：先插线后开 App 时没有 ATTACH 广播，deviceList 里已经躺着手机。
         * 按与广播完全相同的门控处理（授权请求/HiCar 让位），本进程只扫一次；
         * 之后的新插拔走广播。调用方：MainActivity.onCreate。
         */
        /**
         * 补扫已插设备并返回设备列表（调用方再按 decideAttach 做跳页判定）。
         * [force]=true 时绕过「本进程只扫一次」（切协议/切档后补扫）；
         * 授权框仍由 requestedDevices 去重，不会重复弹。
         */
        @JvmStatic
        fun scanAlreadyPlugged(context: Context, force: Boolean = false): List<UsbDevice> {
            if (scannedAlreadyPlugged && !force) return emptyList()
            scannedAlreadyPlugged = true
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
            val devices = try {
                usbManager.deviceList.values.toList()
            } catch (_: Throwable) {
                emptyList()
            }
            if (devices.isEmpty()) {
                AppLog.i("USB 补扫：当前没有已插设备")
                return emptyList()
            }
            AppLog.i("USB 补扫：已插 ${devices.size} 台设备，按插线门控逐台处理")
            val monitor = registeredInstance ?: UsbPlugMonitor()
            devices.forEach { monitor.handleAttach(context, it, "补扫发现") }
            return devices
        }

        fun filter(): IntentFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction("android.hardware.usb.action.USB_PERMISSION")
        }
    }
}

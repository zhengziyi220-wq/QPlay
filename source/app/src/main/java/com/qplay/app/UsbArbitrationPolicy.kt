package com.qplay.app

/**
 * USB 仲裁 / 协议切换 / 开机进上次协议的判定纯函数（0.12.0 模块 A）。
 *
 * Android 侧（MainActivity / HomeFragment / UsbPlugMonitor / BootCompleteReceiver /
 * ModeSettingsFragment）只负责读偏好与会话状态、执行动作；「该不该跳页、该不该弹
 * 授权框、切协议要停谁、切回 CarLink 怎么起链」全部收口在这里，JVM 单测覆盖。
 *
 * 背景（审计定位）：
 * - HiCar 档插任何 USB 设备都跳 HiCar 页：U 盘也跳、无线投屏中也抢。
 * - UsbPlugMonitor 对任何设备主动 requestPermission：HiCar/CarLife 自己也会弹，
 *   双框；U 盘也弹；先插线后开 App 时没人补扫已插设备。
 * - 协议切换互斥不全：离开 HiCar 只停无线不停止线，进 HiCar 只停 CarLink。
 * - 切回 CarLink 不起链：disconnectSession 不清 IcocaBridge.started，
 *   `if (!isStarted) start` 永远走不到。
 * - CarLife 模式拨连接方式档位会误起 ICCOA（switchLinkChannel 无模式门控）。
 * - CarLink 有线档被蓝牙权限门挡（有线根本不需要蓝牙广播）。
 */
object UsbArbitrationPolicy {

    /** 四种协议。HiCar 不在 ProjectionMode 里，单独成一档。 */
    enum class Protocol { CARLINK, CARLIFE, CARPLAY, HICAR }

    /** USB 设备从投屏仲裁角度的分类。 */
    enum class DeviceKind {
        /** Apple 设备（VID 0x05AC）：CarPlay 有线归协议层自管授权。 */
        APPLE,

        /** 华为 / 荣耀（0x12D1 / 0x339B）：HiCar 有线手机。 */
        HUAWEI_PHONE,

        /** AOA 配件模式（0x18D1）：手机已被切成配件，CarLink/CarLife 通道。 */
        AOA_ACCESSORY,

        /** 像手机的复合设备（MTP/厂商类/CDC 等接口）。 */
        PHONE_LIKE,

        /** U 盘 / 移动硬盘等大容量存储：不跳页、不弹授权。 */
        MASS_STORAGE,

        /** 键盘、声卡、集线器等其它外设：不跳页、不弹授权。 */
        OTHER,
    }

    const val VENDOR_APPLE = 0x05AC
    const val VENDOR_HUAWEI = 0x12D1
    const val VENDOR_HONOR = 0x339B
    const val VENDOR_AOA = 0x18D1

    // USB 接口类（UsbConstants.USB_CLASS_* 的值，纯函数不依赖 Android 类）。
    private const val CLASS_AUDIO = 1
    private const val CLASS_COMM = 2
    private const val CLASS_HID = 3
    private const val CLASS_STILL_IMAGE = 6
    private const val CLASS_PRINTER = 7
    private const val CLASS_MASS_STORAGE = 8
    private const val CLASS_HUB = 9
    private const val CLASS_CDC_DATA = 10
    private const val CLASS_VIDEO = 14
    private const val CLASS_WIRELESS = 224
    private const val CLASS_VENDOR = 255

    /** 手机复合设备常见的接口类：MTP/PTP、厂商类（ADB 等）、CDC 网卡、无线控制器。 */
    private val PHONE_INTERFACE_CLASSES = setOf(
        CLASS_STILL_IMAGE, CLASS_VENDOR, CLASS_COMM, CLASS_CDC_DATA, CLASS_WIRELESS,
    )

    /** 纯外设接口类：只有这些接口的设备不是手机。 */
    private val PERIPHERAL_INTERFACE_CLASSES = setOf(
        CLASS_AUDIO, CLASS_HID, CLASS_PRINTER, CLASS_HUB, CLASS_VIDEO,
    )

    /**
     * 按 VID + 设备类 + 接口类分类。
     *
     * U 盘判据要宽：deviceClass=8，或接口里有大容量存储且没有 MTP（6）——
     * 手机开「文件传输」是 MTP(6)+厂商类，没有 8；手机开大容量存储模式时
     * 本来就只是个 U 盘，不该跳投屏页。带 8 又带 6 的复合设备按手机算。
     */
    fun classifyDevice(
        vendorId: Int,
        deviceClass: Int,
        interfaceClasses: List<Int>,
    ): DeviceKind {
        when (vendorId) {
            VENDOR_APPLE -> return DeviceKind.APPLE
            VENDOR_HUAWEI, VENDOR_HONOR -> return DeviceKind.HUAWEI_PHONE
            VENDOR_AOA -> return DeviceKind.AOA_ACCESSORY
        }
        if (deviceClass == CLASS_MASS_STORAGE) return DeviceKind.MASS_STORAGE
        if (interfaceClasses.isNotEmpty()) {
            val classes = interfaceClasses.toSet()
            if (CLASS_MASS_STORAGE in classes && CLASS_STILL_IMAGE !in classes) {
                return DeviceKind.MASS_STORAGE
            }
            if (classes.all { it in PERIPHERAL_INTERFACE_CLASSES }) return DeviceKind.OTHER
            if (classes.any { it in PHONE_INTERFACE_CLASSES }) return DeviceKind.PHONE_LIKE
            return DeviceKind.OTHER
        }
        // 拿不到接口信息时只认明确的手机类设备类，其余保守当外设（不跳、不弹）。
        return if (deviceClass in PHONE_INTERFACE_CLASSES) DeviceKind.PHONE_LIKE
        else DeviceKind.OTHER
    }

    // ---------------------------------------------------------------- 插线跳页

    enum class AttachAction {
        /** 进 HiCar 页（有线会话由页面/控制器接管）。 */
        OPEN_HICAR,

        /** 进 CarPlay 投屏页拉起有线流程。 */
        OPEN_CARPLAY,

        /** 留在首页：当前协议/档位自己待机接管，或不该打扰。 */
        STAY_HOME,

        /** 忽略列表里的设备：不跳转、不打扰。 */
        IGNORED,
    }

    data class AttachDecision(
        val action: AttachAction,
        /** 跳 HiCar 前先让无线等待让位（yieldToWired(plugged=true)）。 */
        val yieldWirelessToWired: Boolean = false,
        /**
         * 无线 CONNECTING 中插线被挡：记一笔待办，无线结束（且没投上屏）后
         * 自动续有线——手机已经插着，不会再有第二次接入广播来叫醒有线。
         */
        val pendingWiredAfterWireless: Boolean = false,
        /** 日志用原因，一眼能看懂为什么跳/不跳。 */
        val reason: String,
    )

    /**
     * 插线跳页四条件判定：模式 + 档位 + 设备类型 + 会话状态，缺一不跳。
     *
     * - HiCar：模式=HiCar Tab、档位=有线、设备=华为/荣耀手机、
     *   且无线没有正在投屏/连接中（投屏中不抢、CONNECTING 不双跑；
     *   无线只是在等扫码/拨号时让位给有线）。
     * - CarPlay：模式=CarPlay、档位=有线、设备=Apple。
     * - CarLink/CarLife：首页待机自行接管，永不跳页。
     * - U 盘/外设/忽略列表：永不跳页。
     */
    fun decideAttach(
        protocol: Protocol,
        gearWired: Boolean,
        kind: DeviceKind,
        ignored: Boolean,
        wirelessProjecting: Boolean,
        wirelessActive: Boolean,
        wirelessConnecting: Boolean = false,
        wirelessStopping: Boolean = false,
    ): AttachDecision {
        if (ignored) return AttachDecision(AttachAction.IGNORED, reason = "设备在 USB 忽略列表")
        if (kind == DeviceKind.MASS_STORAGE || kind == DeviceKind.OTHER) {
            return AttachDecision(AttachAction.STAY_HOME, reason = "不是手机设备（$kind），不跳页")
        }
        return when (protocol) {
            Protocol.HICAR -> when {
                !gearWired ->
                    AttachDecision(AttachAction.STAY_HOME, reason = "HiCar 无线档，插线不跳页")
                kind != DeviceKind.HUAWEI_PHONE ->
                    AttachDecision(AttachAction.STAY_HOME, reason = "HiCar 有线档但不是华为/荣耀手机（$kind）")
                wirelessProjecting ->
                    AttachDecision(AttachAction.STAY_HOME, reason = "HiCar 无线投屏中，插线不抢画面")
                wirelessConnecting || wirelessStopping ->
                    AttachDecision(
                        AttachAction.STAY_HOME,
                        pendingWiredAfterWireless = true,
                        // STOPPING 也算忙：无线还在收尾（拆热点/蓝牙/解码器），这时起有线
                        // 就是双跑抢同一台手机；记待办，等无线真正结束再续有线。
                        reason = "HiCar 无线正在${if (wirelessStopping) "收尾（STOPPING）" else "连接（CONNECTING）"}，插线不双跑，无线结束后自动续有线",
                    )
                else -> AttachDecision(
                    AttachAction.OPEN_HICAR,
                    yieldWirelessToWired = wirelessActive,
                    reason = "HiCar 有线档插上华为/荣耀手机" +
                        if (wirelessActive) "，无线等待先让位" else "",
                )
            }
            Protocol.CARPLAY -> when {
                !gearWired ->
                    AttachDecision(AttachAction.STAY_HOME, reason = "CarPlay 无线档，插线不跳页")
                kind != DeviceKind.APPLE ->
                    AttachDecision(AttachAction.STAY_HOME, reason = "CarPlay 有线档但不是 Apple 设备（$kind）")
                else -> AttachDecision(AttachAction.OPEN_CARPLAY, reason = "CarPlay 有线档插上 Apple 设备")
            }
            Protocol.CARLINK, Protocol.CARLIFE ->
                AttachDecision(AttachAction.STAY_HOME, reason = "$protocol 首页待机自行接管，不跳页")
        }
    }

    // ---------------------------------------------------------------- 授权弹窗

    enum class PermissionAction {
        /** 监测点主动 requestPermission（只有 CarLink 有线档需要：ICCOA SDK 自己不弹）。 */
        REQUEST,

        /** 归当前协议自己管（HiCar 有线控制器 / CarLife AOA / CarPlay 协议层），监测点不抢框。 */
        OWNER_MANAGES,

        /** 不需要授权框：已有权限、忽略列表、U 盘/外设、无线档插线。 */
        NOT_NEEDED,
    }

    /**
     * UsbPlugMonitor 是否主动请求 USB 授权：按模式/档位/忽略列表/设备类型门控。
     *
     * 只有 CarLink 有线档 + 像手机的设备才弹——这是当初补主动授权的场景
     * （ICCOA SDK 从不调 requestPermission，定制 ROM 上认线卡死）。
     * HiCar/CarLife/CarPlay 各自有授权路径，监测点再弹就是双框。
     */
    fun decidePermissionRequest(
        protocol: Protocol,
        gearWired: Boolean,
        kind: DeviceKind,
        ignored: Boolean,
        hasPermission: Boolean,
    ): PermissionAction {
        if (hasPermission || ignored) return PermissionAction.NOT_NEEDED
        if (kind == DeviceKind.MASS_STORAGE || kind == DeviceKind.OTHER) {
            return PermissionAction.NOT_NEEDED
        }
        return when (protocol) {
            Protocol.HICAR, Protocol.CARLIFE, Protocol.CARPLAY ->
                PermissionAction.OWNER_MANAGES
            Protocol.CARLINK ->
                if (gearWired) PermissionAction.REQUEST else PermissionAction.NOT_NEEDED
        }
    }

    // ---------------------------------------------------------------- 协议切换互斥

    /**
     * 切到 [target] 协议时必须停掉的协议集合：除目标外全部。
     *
     * 不看「从哪来」：残留会话可能来自任何旧协议（例如进 HiCar 前 CarPlay
     * 会话还占着 Wi-Fi/USB），完整互斥就是每次切换把其它三条都收干净。
     * 调用方对每条做「在跑才停」的守卫，停没在跑的必须是无副作用的。
     */
    fun protocolsToStop(target: Protocol): Set<Protocol> =
        Protocol.entries.toSet() - target

    /**
     * 首页/设置页拨「连接方式」档位时，能不能切 ICCOA 通道。
     * 只有当前协议就是 CarLink 时才行；CarLife/CarPlay/HiCar 下拨档位
     * 只写偏好（下次进 CarLink 生效），绝不误起 ICCOA。
     */
    fun shouldSwitchIccoaChannel(current: Protocol): Boolean = current == Protocol.CARLINK

    // ---------------------------------------------------------------- CarLink 起链

    enum class LinkRestart {
        /** 链路没起过（或分辨率改档拆过 SDK）：完整起链（量屏+封顶+start）。 */
        START_FRESH,

        /** 起过但被停机（disconnectSession 后 started 仍为 true、phase=Disconnected）：
         *  走 connect()/resumeLink 恢复广播或 USB 检测。 */
        RESUME,

        /** 链路正在跑（广播/等插线/投屏中）：只刷新热点就绪态，不重起。 */
        ALREADY_RUNNING,
    }

    /**
     * 切回 CarLink / 改分辨率后怎么恢复链路。
     *
     * [phaseName] 是 IcocaBridge.Phase 的名字（纯函数不依赖桥接层类型）。
     * 关键事实：disconnectSession 不清 started，所以「started=true +
     * phase=Disconnected/Idle」是停机态，必须 RESUME，不能当已在跑跳过——
     * 这正是「切回 CarLink 自动起链」失效的根源。
     */
    fun decideLinkRestart(isStarted: Boolean, phaseName: String?): LinkRestart = when {
        !isStarted -> LinkRestart.START_FRESH
        phaseName == "Disconnected" || phaseName == "Idle" -> LinkRestart.RESUME
        else -> LinkRestart.ALREADY_RUNNING
    }

    /**
     * CarLink 起链要不要先过蓝牙权限门：只有无线档要（BLE 广播）。
     * 有线档只开 USB 检测，被蓝牙权限挡住是误伤。
     */
    fun carLinkNeedsBluetoothPermission(gearWired: Boolean): Boolean = !gearWired

    // ---------------------------------------------------------------- HiCar 自动拨号 / 恢复有线

    /**
     * HiCar 无线自动拨号（蓝牙连上 / 回到界面拨最近连成功过的手机）能不能跑。
     *
     * 旧的 wiredOnly / connectOnBluetooth 两个偏好恒为默认值、没有 UI 能改，
     * 等于「任何协议、任何档位都自动拨」——切到 CarPlay/CarLink 后手机蓝牙
     * 一连上，HiCar 还在后台拨号抢蓝牙/热点。改按协议+档位推导，一眼能懂：
     * 只有当前协议是 HiCar 且档位是无线时才自动拨；有线档只等插线。
     */
    fun hiCarAutoDialAllowed(protocol: Protocol, hicarWired: Boolean): Boolean =
        protocol == Protocol.HICAR && !hicarWired

    /**
     * 无线尝试结束/没拨成后，要不要让有线回到等插线（之前为无线让出来的）。
     * 恢复前必须复查：协议还是 HiCar、档位已是有线（无线档恢复有线等待
     * 等于双跑）、不是用户主动停的（点了停止就别自己把有线拉起来）、
     * 有线没在跑。[stopReasonName] 为 WirelessController.StopReason 的名字，
     * 自然结束为 null。
     */
    fun shouldResumeWiredAfter(
        protocol: Protocol,
        hicarWired: Boolean,
        stopReasonName: String?,
        wiredActive: Boolean,
    ): Boolean =
        protocol == Protocol.HICAR && hicarWired && !wiredActive &&
            (stopReasonName == null || stopReasonName == "RESTART")

    // ---------------------------------------------------------------- 开机进上次协议

    /**
     * 上次实际协议：HiCar Tab 选中优先（它不在 ProjectionMode 里，
     * 只看模式会把上次 HiCar 误判成 CarLink）；否则看投屏模式名。
     * 认不出的模式名回落 CarLink（与 ProjectionMode.fromName 一致）。
     */
    fun lastProtocol(homeHiCarTab: Boolean, lastModeName: String?): Protocol = when {
        homeHiCarTab -> Protocol.HICAR
        lastModeName == "CARPLAY" -> Protocol.CARPLAY
        lastModeName == "CARLIFE" -> Protocol.CARLIFE
        else -> Protocol.CARLINK
    }

    /** 开机自启合并迁移的当前版本。v1 = 0.12.0 首版迁移（有全员变开的 bug），v2 = 本次纠正。 */
    const val BOOT_MIGRATION_VERSION = 2

    /**
     * 三套旧开机自启合并迁移（v2，只认显式写过的值）。
     *
     * v1 的 bug：通用旧键 `auto-start-on-boot` 在普通 prefs 里默认开，App 冷启动又把
     * 这个默认值同步进设备保护存储，迁移读设备保护存储那份，于是没碰过开关的人
     * 也被迁成开。所以 v2 的输入全部是「显式写过没有」：
     * - [autoStartExplicit]：普通 prefs 里有没有这个键（null = 从没写过）。
     *   设备保护存储那份已被默认值污染，不能当证据。
     * - [unifiedExplicit]：统一 key `auto-enter-carplay` 在迁移前有没有值
     *   （null = 没写过）。只在 v0（从没迁过）时算证据——v1 迁移自己写过它，
     *   v1 用户身上的这个值分不清是用户开的还是误迁的。
     * - [hiCarBootStart]：HiCar 开机接收器组件是否显式启用。同样只在 v0 算证据
     *   （v1 之后它由统一开关同步，跟着误迁结果走）。
     *
     * [legacyBootEvidence]：v1 迁移没覆盖、也没污染过的旧显式痕迹（接线方查）：
     * HiCar「开机静默连接」旧键显式为开，或 HiCar 开机接收器在 v1 前真收到过
     * 开机广播留下的记录（v1 起接收器不再写这条记录，有记录 = v1 前接收器
     * 启用过且真开过机）。这类人是真开过开机自启的，纠正时不许误关。
     *
     * 三类用户：
     * - 显式开过任一旧开关（v0）→ 开；显式关的 → 关。
     * - 从没碰过（v0，三项皆无）→ 关（默认关，不再全员变开）。
     * - 已被 v1 误迁（[migrationVersion] == 1）：普通 prefs 里从没写过通用旧键
     *   且没有 [legacyBootEvidence] → 纠正为关；写过（迁移前显式设过，或迁移后
     *   拨过统一开关——拨动会同步写通用旧键）或有旧痕迹 → 保持迁移结果
     *   [currentUnified] 不动（保持而不是强制开：v1 期间把开关拨关的人不复活）。
     * - 已是 v2 → 保持 [currentUnified]。
     *
     * 分不开、只能取舍的一类（承认误关，靠更新说明提醒手动重开）：v1 前只开过
     * 「开机直进 CarPlay」（统一 key 本身）或只启用过 HiCar 开机接收器、且没在
     * 自动启动页保存过、也没留下上面两种痕迹的人——v1 迁移把统一 key 和接收器
     * 状态都按误迁结果重写过，与从没碰过开关的人在数据上一模一样。纠正为关会
     * 误关他们；不纠正则是全员误开（开机抢前台更扰人）。取纠正，更新说明里
     * 必须写明这类人要到设置里手动重开「开机进上次协议」。
     * 另一类分不开：v1 期间在自动启动页打开又退出、保存时被无条件 setEnabled
     * 写过一遍的人，与真拨过开关的人分不开，只能保持现状（保存侧已改为只在
     * 真改动时写，不再新增这类）。
     */
    fun migratedBootEnabled(
        migrationVersion: Int,
        currentUnified: Boolean,
        autoStartExplicit: Boolean?,
        unifiedExplicit: Boolean?,
        hiCarBootStart: Boolean,
        legacyBootEvidence: Boolean = false,
    ): Boolean = when {
        migrationVersion >= BOOT_MIGRATION_VERSION -> currentUnified
        migrationVersion == 1 ->
            if (autoStartExplicit == null && !legacyBootEvidence) false else currentUnified
        else -> autoStartExplicit == true || unifiedExplicit == true || hiCarBootStart ||
            legacyBootEvidence
    }

    /**
     * 无线 CONNECTING 中插线被挡的待办，无线结束后要不要自动续有线。
     * 续之前复查：协议还是 HiCar、档位还是有线、手机还插着、无线已不忙
     * （CONNECTING/投屏中都不续；投上屏说明无线成了，待办作废）、有线没在跑。
     * 不看无线停止原因：插线本身就是要用有线的意思，用户停无线后照样续。
     */
    fun shouldResumePendingWired(
        protocol: Protocol,
        hicarWired: Boolean,
        phonePlugged: Boolean,
        wirelessBusy: Boolean,
        wiredActive: Boolean,
        wirelessRestartPending: Boolean = false,
    ): Boolean =
        protocol == Protocol.HICAR && hicarWired && phonePlugged && !wirelessBusy && !wiredActive &&
            // 插线之后用户又切了频段/热点方式要无线重连：这是比插线更新的明确意图，
            // 续有线先起会让重连被「有线在跑」挡掉。待办作废，无线重连优先。
            !wirelessRestartPending

    enum class BootEnterReason {
        ENTER,
        DISABLED,
        NOT_BOOT_OR_ACC,
        LOCKED,
        BOOT_LOOP_PAUSED,
        DUPLICATE,
    }

    data class BootEnterDecision(
        val enter: Boolean,
        val reason: BootEnterReason,
        /** 本次进入要不要记 boot-loop strike（只有真冷启动记）。 */
        val takeBootLoopStrike: Boolean = false,
    )

    /**
     * 「开机进上次协议」判定：与原「开机直进 CarPlay」同一套闸
     * （触发源/锁屏/boot-loop/防重复，复用 AutoEnterCarPlayPolicy 的纯逻辑），
     * 只是不再要求上次模式是 CarPlay——进哪个协议由 [lastProtocol] 决定。
     */
    fun decideBootEnter(
        enabled: Boolean,
        action: String?,
        userUnlocked: Boolean,
        bootLoopStrikes: Int,
        nowElapsedMs: Long,
        bootCount: Int,
        lastLaunchElapsedMs: Long?,
        lastLaunchBootCount: Int,
        hibernateWake: Boolean = false,
    ): BootEnterDecision {
        val policy = com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy
        // 长熄屏后亮屏（休眠唤醒，AapService 动态接收器判定）等同 ACC 点火：
        // action 本身是 SCREEN_ON，不在开机/ACC 广播表里，靠调用方显式标记。
        // 不记 boot-loop strike（不是真冷启动），防重复/暂停闸门照常过。
        val trigger = if (hibernateWake) {
            com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy.Trigger.ACC_WAKE
        } else {
            policy.triggerOf(action)
        }
        fun no(reason: BootEnterReason) = BootEnterDecision(enter = false, reason = reason)
        if (!enabled) return no(BootEnterReason.DISABLED)
        if (trigger == com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy.Trigger.OTHER) return no(BootEnterReason.NOT_BOOT_OR_ACC)
        if (!userUnlocked) return no(BootEnterReason.LOCKED)
        if (bootLoopStrikes >= policy.STRIKES_BEFORE_PAUSE) {
            return no(BootEnterReason.BOOT_LOOP_PAUSED)
        }
        if (policy.isDuplicate(nowElapsedMs, bootCount, lastLaunchElapsedMs, lastLaunchBootCount)) {
            return no(BootEnterReason.DUPLICATE)
        }
        return BootEnterDecision(
            enter = true,
            reason = BootEnterReason.ENTER,
            takeBootLoopStrike = trigger == com.andrerinas.openheadunit.app.AutoEnterCarPlayPolicy.Trigger.BOOT &&
                nowElapsedMs < policy.FRESH_BOOT_LIMIT_MS,
        )
    }
}

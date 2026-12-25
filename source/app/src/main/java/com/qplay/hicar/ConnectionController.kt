package com.qplay.hicar

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.qplay.hicar.AppIntents
import com.qplay.hicar.IdentityLoader
import com.qplay.hicar.AudioOutput
import com.qplay.hicar.MicInput
import com.qplay.hicar.MicPermission
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import com.qplay.hicar.MediaKeys
import com.qplay.hicar.stack.UsbSocketRunner
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredNetwork
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import com.qplay.hicar.AppSettings
import com.qplay.app.ProtocolEpoch
import com.qplay.hicar.AudioPreferences
import com.qplay.hicar.ClarityPreferences
import com.qplay.hicar.MediaKeyPreferences
import com.qplay.hicar.VideoPreferences
import com.qplay.hicar.FileTrustStore
import com.qplay.hicar.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、按设置和 VPN 授权定有线路由（TUN 或用户态协议栈，见 [WiredRoutePolicy]）、打开信任库、
 *    定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务。TUN 档用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 *    用户态协议栈档 [SocketRunner] 全程不启动，直接进第 3 步；
 * 3. TUN 档收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession]
 *    等手机（监听事先绑在通配地址上，网卡就绪时不用再绑）。用户态协议栈档没有内核监听，立刻发 carInfo，
 *    等手机切成 USB 网卡、链路交上来时才建 [Attempt.usbRunner]，由它在用户态栈上开监听并跑协议；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(
    context: Context,
    /** 无线正在连接/投屏/收尾（CONNECTING/PROJECTING/STOPPING）：有线开始前查，防插线双跑。 */
    private val wirelessBusy: () -> Boolean = { false },
    /** 无线在 CONNECTING/STOPPING（还没投上屏）：这时插线被挡要记待办，无线真正结束后续有线。 */
    private val wirelessConnecting: () -> Boolean = { false },
    /** 无线正在投屏：待办作废（插线多半只是在充电，不抢画面）。 */
    private val wirelessProjecting: () -> Boolean = { false },
    /** 无线有待办的按新设置重连（切频段等）：比插线更新的意图，续有线不许抢先。 */
    private val wirelessRestartPending: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false

    /**
     * 无线 CONNECTING 中插线被挡的待办：无线结束（且没投上屏）后自动续有线。
     * 手机已经插着，不会再有第二次接入广播。任意线程读（无线状态变化时先看
     * 有没有待办再投递），只在调度线程写。
     */
    @Volatile
    private var pendingWiredAfterWireless = false

    /**
     * 待办记下时的协议/档位世代：期间切过协议/档位，这笔待办就是过期意图，
     * 续之前核对丢弃（切回来也不会复活旧待办）。只在调度线程读写。
     */
    private var pendingWiredEpoch = 0L

    /** 用户在手机插着时点了「停止」：这次插入不再自动开始。只在 [handler] 线程上读写。 */
    private var stoppedWhilePlugged = false
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。捕获世代：排队期间切了协议/档位，这次开始作废。 */
    fun start() {
        val epoch = ProtocolEpoch.capture()
        post {
            if (!ProtocolEpoch.isCurrent(epoch)) {
                Log.i(TAG, "排队的有线开始已作废（期间切过协议/档位）")
                return@post
            }
            stoppedWhilePlugged = false
            onStartRequest(StartTrigger.BUTTON)
        }
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() {
        val epoch = ProtocolEpoch.capture()
        post {
            if (!ProtocolEpoch.isCurrent(epoch)) {
                Log.i(TAG, "排队的插线开始已作废（期间切过协议/档位）")
                return@post
            }
            // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
            if (gateOpen()) stoppedWhilePlugged = false
            onStartRequest(StartTrigger.USB_ATTACH)
        }
    }

    /**
     * 无线 CONNECTING/STOPPING 中插上了手机、有线被挡：记待办，无线结束后续有线
     * （[onWirelessStateChanged]）。插线判定三处入口（首页广播/补扫、HiCar 页、
     * UsbPlugMonitor）都调，重复记无副作用。
     *
     * 置位时复查无线状态（竞态：记待办的任务排队期间无线可能已经结束，
     * 那之后不会再有状态变化来叫醒待办，置了位就悬空、还可能被之后无关的
     * 无线结束误触发）：无线已不忙就当场按续有线复查直接续；已投上屏或
     * 有待办无线重连（更新的意图）就丢弃这笔插线意图。
     */
    fun notePendingWiredAfterWireless() {
        val epoch = ProtocolEpoch.capture()
        post {
            if (attempt != null) return@post
            if (!ProtocolEpoch.isCurrent(epoch)) {
                Log.i(TAG, "插线待办已过期（期间切过协议/档位），丢弃")
                return@post
            }
            when {
                wirelessProjecting() ->
                    Log.i(TAG, "无线已投上屏，插线不记待办（不抢画面）")
                wirelessRestartPending() ->
                    Log.i(TAG, "无线要按新设置重连，插线待办不记（重连是更新的意图）")
                wirelessBusy() -> {
                    if (!pendingWiredAfterWireless) {
                        Log.i(TAG, "无线正在连接/收尾中插线：记待办，无线结束后自动续有线")
                    }
                    pendingWiredAfterWireless = true
                    pendingWiredEpoch = epoch
                }
                else -> {
                    // 无线先结束了、待办还没置位：当场续，不等下一次状态变化。
                    Log.i(TAG, "无线已结束才轮到记插线待办：当场复查续有线")
                    tryResumePendingWired(epoch)
                }
            }
        }
    }

    /** 清掉续有线待办（无线按新设置重连等更新的意图产生时）。任意线程可调。 */
    fun clearPendingWiredAfterWireless(why: String) = post {
        if (pendingWiredAfterWireless) {
            pendingWiredAfterWireless = false
            Log.i(TAG, "清掉插线待办（$why）：无线结束后不再自动续有线")
        }
    }

    /**
     * 无线状态变了（HiCarApp 转来）：有待办且无线已不忙就复查续有线；
     * 无线投上屏了说明无线成了，待办作废（插线多半只是在充电）；
     * 有待办无线重连（切频段等更新的意图）待办也作废，不挡重连。
     */
    fun onWirelessStateChanged(wirelessProjecting: Boolean) {
        if (!pendingWiredAfterWireless) return
        post {
            if (!pendingWiredAfterWireless) return@post
            // 投屏判定以通知时刻为准（参数）或此刻状态为准，任一为真都作废：
            // 无线成过一次，之后再结束也不该把充电的插线续成有线。
            if (wirelessProjecting || this.wirelessProjecting()) {
                pendingWiredAfterWireless = false
                Log.i(TAG, "无线已投上屏，插线待办作废（不抢画面）")
                return@post
            }
            if (wirelessRestartPending()) {
                pendingWiredAfterWireless = false
                Log.i(TAG, "无线要按新设置重连，插线待办作废（不挡重连）")
                return@post
            }
            if (wirelessBusy()) return@post
            val epoch = pendingWiredEpoch
            pendingWiredAfterWireless = false
            tryResumePendingWired(epoch)
        }
    }

    /** 续有线前的统一复查（待办置位复查与无线结束共用）。只在调度线程调。 */
    private fun tryResumePendingWired(epoch: Long) {
        if (!ProtocolEpoch.isCurrent(epoch)) {
            Log.i(TAG, "插线待办已过期（期间切过协议/档位），不续有线")
            return
        }
        val resume = com.qplay.app.UsbArbitrationPolicy.shouldResumePendingWired(
            protocol = com.qplay.app.CurrentProtocol.protocol(app),
            hicarWired = WirelessPreferences(app).hicarWired,
            phonePlugged = phonePresent(),
            wirelessBusy = wirelessBusy(),
            wiredActive = attempt != null || connectionWanted,
            wirelessRestartPending = wirelessRestartPending(),
        )
        if (!resume) {
            Log.i(TAG, "插线待办不续有线（协议/档位已变、手机已拔下、无线仍忙/要重连或有线已在跑）")
            return
        }
        Log.i(TAG, "无线结束，续上插线时被挡的有线连接")
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = attempt == null && !connectionWanted && gateOpen()
        mainHandler.post { result(real) }
    }

    /** 车机上插着华为 / 荣耀手机（首页据此给出「连接插着的手机」）。任意线程可调。 */
    fun phonePlugged(): Boolean = phonePresent()

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() {
        val epoch = ProtocolEpoch.capture()
        post {
            if (!ProtocolEpoch.isCurrent(epoch)) return@post
            if (attempt != null) return@post
            gate.disarm()
            connectionWanted = true
            beginAttempt()
        }
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        pendingWiredAfterWireless = false
        connectionWanted = false
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() {
        val epoch = ProtocolEpoch.capture()
        post {
            if (!ProtocolEpoch.isCurrent(epoch)) return@post
            if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
            gate.disarm()
            connectionWanted = true
            beginAttempt()
        }
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     *
     * 必须走 [Attempt.post] 而不是直接 `runner.submit`：用户态协议栈模式下 [Attempt.runner] 从未启动，
     * 真正在跑的是手机切成 USB 网卡之后才建的 [Attempt.usbRunner]。直接投给 runner 的话任务永远不执行，
     * 表现就是「画面能看、触摸完全没反应」。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.post {
            try {
                current.session.sendInput(input)
            } catch (e: IllegalStateException) {
                // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        // 无线 CONNECTING/投屏中/STOPPING 收尾中插线不双跑。CONNECTING/STOPPING
        // 时记待办，无线真正结束自动续有线（手机已插着，没有第二次接入广播）；
        // 投屏中不记且清旧待办，插线多半只是在充电，无线成了就不该再抢。
        // 有待办无线重连（切频段等更新的意图）时也不记，免得挡重连。
        if (wirelessBusy()) {
            if (wirelessConnecting() && !wirelessRestartPending()) {
                pendingWiredAfterWireless = true
                pendingWiredEpoch = ProtocolEpoch.capture()
                Log.i(TAG, "无线正在连接/收尾，有线记待办：无线结束后自动续上")
                return block(Notice.StartFailed("无线正在连接/收尾，结束后自动改用有线"))
            }
            pendingWiredAfterWireless = false
            Log.i(TAG, "无线投屏中或要按新设置重连，有线不开始（防双跑/不挡重连）")
            return block(Notice.StartFailed("无线投屏中，先停无线再用有线"))
        }
        pendingWiredAfterWireless = false
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 有线走哪条路由设置决定（自动 / 总是 TUN / 总是用户态协议栈，见 [WiredRoutePolicy]）。
        // VPN 授权只有走 TUN 才需要：自动模式下没授权就降级到用户态协议栈，用户态协议栈档完全不碰 VPN。
        // 这里算一次、存进 Attempt.route，后面 startWired 复用同一个结果——两处各算一遍会在中途授权状态
        // 变化时分叉，出现「先启了内核 runner，再建 UsbSocketRunner 调 session.start」的撞车。
        // 移植自 LinkeZhang/OpenHC 0.3.4（2026-12-13 用户要求吸收用户态协议栈有线档）。
        val vpnGranted = VpnConsent.isGranted(app)
        val wiredRoute = WiredRoutePolicy.decide(WiredNetworkPreferences(app).mode, vpnGranted)
        Log.i(TAG, "VPN 授权：${if (vpnGranted) "有" else "无"}；有线方式：${wiredRoute.reason}")
        // 每次开始前都重查：别的 VPN 应用被启用后，本应用的授权会被取代。走用户态协议栈时不需要授权。
        if (!wiredRoute.userStack) {
            when (val consent = VpnConsent.check(app)) {
                VpnConsent.Status.Granted -> Unit
                is VpnConsent.Status.NeedsUserConsent -> return block(Notice.VpnConsentRequired)
                is VpnConsent.Status.Unavailable -> return block(Notice.VpnUnavailable(consent.reason))
            }
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
        val fullScreen = settings.fullScreen
        val display = try {
            DisplayPlan.resolve(DisplayArea.screenFor(app, fullScreen), ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        val port = try {
            pickControlPort()
        } catch (e: IOException) {
            return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, identity, config, grace)
        attempt = current
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        Log.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        Log.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        apply(ConnectionSignal.AttemptStarted(current.id))
        current.route = wiredRoute
        current.userStackMode = wiredRoute.userStack
        if (current.userStackMode) {
            // 用户态协议栈模式没有内核监听，等不来 ControlListening 事件，必须自己先把有线流程推起来：
            // 发 carInfo 让手机切成 USB 网卡 → 链路交上来 → 才建 UsbSocketRunner（它会调用 session.start，
            // 那个 Listen 动作由它自己在用户态栈上开，端口就是 carInfo 里这个）。
            startWired(current, port)
        } else {
            // TUN 模式：runner 先起，控制监听绑在通配地址上，等 ControlListening 再走有线。
            current.runner.start()
        }
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        Log.w(TAG, "不能开始：$notice")
        connectionWanted = false
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
    ) {
        val sink = ForwardingSink()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id") { key ->
            if (!tearingDown) post { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         */
        val audio: AudioOutput = AudioOutput(app, id, mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) }) { change ->
            post { session.sendAudioFocus(change) }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        val session: ReceiverSession = ReceiverSession(config, sink, audio, mic)

        /**
         * 有线连接的用户态协议栈执行器。
         *
         * 只有 [WiredSessionConfig.NetworkMode.USER_STACK] 模式才会创建：那时没有 TUN，
         * 由它自己从 USB 网卡读帧、跑 TCP、把数据交给 [session]。TUN 模式是 null，走 [runner]。
         */
        var usbRunner: UsbSocketRunner? = null

        /**
         * 这次连接的有线部分走用户态协议栈。
         *
         * 这时 [runner] 全程不启动：一个 [session] 只能被 start 一次，两个执行器都启会撞车；
         * 而且 [runner] 用的是内核 socket，手机在 USB 网卡上的流量根本到不了它，启了也没用。
         * 协议线程、收发、定时全由 [usbRunner] 一个人管。
         */
        var userStackMode: Boolean = false

        /**
         * 这次连接定的有线路由（设置 + VPN 授权一起决定，[beginAttempt] 里算一次）。
         *
         * [userStackMode] 与它同源：[startWired] 直接用它，不再自己算一遍。中途授权状态变化不会让两者分叉。
         */
        var route: WiredRoute = WiredRoute(userStack = false, reason = "")

        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Session-$id", log = { Log.i(TAG_SESSION, "[$id] $it") }),
        )

        /**
         * 把任务投到当前真正在跑的那个执行器上。
         *
         * 上层（触摸、媒体键、音频焦点、麦克风）只认这个入口，不关心走的是 TUN 还是用户态协议栈。
         * 用户态协议栈模式要等手机切成 USB 网卡、[usbRunner] 建好才开始收任务；在那之前丢掉即可
         * （那时会话还没连上手机，输入本来也没意义）。
         */
        fun post(task: (Long) -> List<SessionOutput>) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            (usbRunner ?: return).submit(task)
        }

        init {
            mic.attach { bytes, done ->
                post { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false

        /** 有线会话走到过「发 carInfo」或之后的状态：可能已经用掉了这次插入（有线会话没按时报结束时据此判断要不要拔线重插）。 */
        var carInfoMaybeSent = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG_SESSION, "[${current.id}] $event") else Log.i(TAG_SESSION, "[${current.id}] $event")
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            SessionEvent.ProjectionPaused -> CarHome.onProjectionPaused("有线 #${current.id}")
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            else -> Unit
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        // 用 beginAttempt 里算好的那份路由，不在这里重算：重算会在中途授权状态变化时和 userStackMode 分叉，
        // 出现「两个执行器都启」的撞车（session.start 只能调用一次）。
        val route = current.route
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            networkMode = if (route.userStack) {
                WiredSessionConfig.NetworkMode.USER_STACK
            } else {
                WiredSessionConfig.NetworkMode.VPN_TUN
            },
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
        )
        Log.i(TAG, "有线方式：${route.reason}")
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            // 用户态协议栈模式：网卡就绪时把链路接给 UsbSocketRunner，由它自己收发帧。
            override fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {
                val usbRunner = UsbSocketRunner(
                    current.session,
                    { event -> onProtocolEvent(current, event) },
                    link,
                    CAR_ADDRESS.address,
                    UsbSocketRunner.Options(
                        threadName = "OpenHC-UsbStack-${current.id}",
                        log = { Log.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                    ),
                )
                current.usbRunner = usbRunner
                usbRunner.start()
                Log.i(TAG, "用户态协议栈已启动，开始处理手机连接")
            }
            // TUN 模式下控制监听事先绑在通配地址上，网卡就绪时不用再绑。
        })
        current.wired = wired
        Log.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        if (state is WiredState.SendingCarInfo || state is WiredState.WaitingForPhoneSwitch ||
            state is WiredState.OpeningNetwork || state is WiredState.Connected
        ) {
            current.carInfoMaybeSent = true
        }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看：手机连续不在 [REPLUG_ABSENT_MS] 就结束这次连接，
     * 这段离开算作已经满足拔线重插，马上开始下一次等插线。正常切换只断开一两秒，等用户在手机上点「连接」时手机一直在。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    current.switchWatchRunning = false
                    Log.i(TAG, "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线")
                    current.replugSatisfied = true
                    current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                    return
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
            try {
                // 用户态协议栈模式下 runner 根本没启动，等它永远等不到；要等的是真正在跑的那个。
                while (!awaitRunnerTermination(current, WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    /** 等这次连接真正在跑的执行器结束。[current] 里那个是哪个，取决于走的是 TUN 还是用户态协议栈。 */
    private fun awaitRunnerTermination(current: Attempt, sliceMillis: Long): Boolean {
        if (!current.userStackMode) return current.runner.awaitTermination(sliceMillis)
        // usbRunner 是手机切成 USB 网卡之后才建的；在那之前一直等（除非这次连接已经在收尾）。
        val runner = current.usbRunner ?: return current.tearingDown || current.finished
        return runner.awaitTermination(sliceMillis)
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        // 用户态协议栈模式下真正在跑的是 usbRunner，它的失败才是这次连接的失败。
        val failure = if (current.userStackMode) current.usbRunner?.failure else current.runner.failure
        failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        // 用户态协议栈模式下真正在跑协议的是 usbRunner，要关它；runner 从未启动，close 会立即返回。
        current.usbRunner?.close()
        current.runner.close()
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio.close()
        current.mic.close()
        // 2. 解码器：执行器停了就不会再有帧送进来；关闭超时、强行放弃时协议线程可能还在建，见 [Attempt.decoderLock]。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, LINK_DRAIN_MS)
            handler.postDelayed({
                if (!current.finished && !current.wiredEnded) {
                    Log.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                    current.wiredEnded = true
                    // 它的结束报告之后才到也没人收了：发 carInfo 时就当这次插入已经用掉，宁可多要一次拔线重插。
                    current.replugRequired = current.carInfoMaybeSent
                    maybeFinish(current)
                }
            }, WIRED_STOP_TIMEOUT_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        if (current.userStackMode) {
            // 用户态协议栈模式下 runner 从未启动（它的 isTerminated 永远是 false），要等的是 usbRunner。
            if (current.usbRunner?.isTerminated == false) return
        } else if (!current.runner.isTerminated) {
            return
        }
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        val keepConnecting = connectionWanted && current.replugRequired && cause !is EndCause.UserStop
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied
        Log.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，要拔线等 5 秒再插"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        if (!keepConnecting) {
            releaseForeground()
        } else if (!replugPending) {
            beginAttempt()
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 拔线重插

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PRESENT_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int = ServerSocket().use { probe ->
        probe.reuseAddress = true
        probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
        probe.localPort
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "OpenHC"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}

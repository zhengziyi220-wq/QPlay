package com.andrerinas.openheadunit.carplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Surface
import com.andrerinas.openheadunit.utils.CarPlayMfi
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.CarPlayDisplayPreferences
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.SafeAreaPolicy
import com.shilapi.xcertplay.media.AudioCodecAvailability
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayHevcPolicy
import com.shilapi.xcertplay.media.HevcDecoderAvailability
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.qplay.diagnostics.DiagnosticSessionManager
import com.qplay.diagnostics.ModuleCPreferences
import com.qplay.hicar.AppSettings
import com.qplay.hicar.DeviceInfo
import com.shilapi.xcertplay.media.MediaCommand
import com.shilapi.xcertplay.vehicle.AndroidVehicleSignalProvider
import com.shilapi.xcertplay.vehicle.SuppressingVehicleStatusProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * CarPlay 接收端运行时（2026-12-03）。
 *
 * 协议栈（airplay / mfi / iap2 / transport / orchestration）来自 wheelplay（GPL-3.0），
 * 这里只做三件胶水活：
 *
 *   1. 把 assets 里的 Apple 配件身份装成软件 MFi 认证器（[CarPlayMfi]）；
 *   2. 组装 `CarPlayController` —— 传 Surface 解码后端与状态回调；
 *   3. 把状态、触摸、连接结果翻译成 QPlay 侧能直接显示的 [State]。
 *
 * ## 链路（无线，默认）
 *
 * ```
 * 蓝牙配对 → iAP2 会话（MFi 软签名）→ 下发 Wi-Fi 配置
 *   → iPhone 加入车机热点 → mDNS 公告 _airplay._tcp
 *   → RTSP 握手 → AirPlay 加密流 → H.264 解密 → AndroidMediaSink → Surface
 * ```
 *
 * ## 链路（有线，[CarPlayLinkPreferences.transportWired] 开启时）
 *
 * ```
 * USB 插入 iPhone → 授权 → vendor request 重枚举（CarPlay 接口 3）
 *   → iAP2 控制通道 + NCM 网络（lwIP 免 VPN / TUN）→ AirPlay → Surface
 * ```
 *
 * transport 与身份预设（默认红旗 H5）都在 [start] 时读独立 prefs 组装，
 * 见 [CarPlayLinkPreferences] / [CarPlayLinkPolicy]。
 *
 * 所有解码/音频/加密都在 [AndroidMediaSink] 与 [com.shilapi.xcertplay.airplay.CarPlayMediaEngine]
 * 里，这里不碰码流。
 */
object CarPlayRuntime {

    private const val TAG = "CarPlayRuntime"
    private const val PREFS = "carplay_runtime"

    data class State(
        val running: Boolean = false,
        val connected: Boolean = false,
        val failed: Boolean = false,
        val status: String = "",
        /** 热点的 SSID / 地址，给用户对手机看。 */
        val hotspot: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val main = Handler(Looper.getMainLooper())

    /**
     * 启停同步门：锁串行化 start/stop 主体，世代令牌让排队任务（重试/重启/
     * 异步手动重连）与旧 controller 回调在被 stop/新 start 超越后自动失效。
     * 见 [CarPlaySessionGate]。
     */
    private val gate = CarPlaySessionGate()

    /**
     * attachSurface 锁忙时的后台排队（单线程保序：surfaceCreated 后紧跟
     * surfaceDestroyed 不能乱序执行）。主线程只 tryLock、绝不等锁。
     */
    private val attachExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-attach").apply { isDaemon = true }
    }

    /** attach 调用序号：快路径可能越过先排队的异步 attach，旧序号执行时丢弃。 */
    private val attachSequence = java.util.concurrent.atomic.AtomicLong(0L)

    /** 已执行的最新 attach 序号；只在 gate 锁内读写。 */
    private var appliedAttachSequence = 0L

    /**
     * 最新 attach 意图（投屏页当前 Surface）：排队 attach 被新 start 世代丢弃后
     * 靠它补挂，免得新会话 sink 上挂旧/空 Surface 黑屏靠重进。见 [LatestAttachIntent]。
     */
    private val attachIntents = LatestAttachIntent<Surface>()

    @Volatile
    private var controller: CarPlayController? = null

    @Volatile
    private var sink: AndroidMediaSink? = null

    @Volatile
    private var lastSurface: Surface? = null

    /** 当前挂在解码器上的 Surface（用户退到首页时置 null，但会话不断）。 */
    @Volatile
    private var attachedSurface: Surface? = null
    @Volatile
    private var lastWidth = 1280

    @Volatile
    private var lastHeight = 720

    @Volatile
    private var lastContext: Context? = null

    /**
     * 自动重试计数。
     *
     * 链路起来后最常见的「失败」不是真故障，而是**选错了蓝牙目标**：controller 会挑
     * 当前已配对的设备连 iAP2 RFCOMM，如果那台是安卓机（没有 CarPlay 的
     * `…deca-fade…` 服务），socket 立刻断，状态就变 Failed。iPhone 一到、配对完成，
     * 同一次重试就能连上 —— 所以这里必须自动回退到等待态，不能等用户手点。
     */
    @Volatile
    private var retryCount = 0

    /**
     * 自动重试（独立线程，不挂主线程 Handler）。
     *
     * 早先版本用 `Handler.postDelayed` —— 实测在 MediaCodec / Wi-Fi P2P 组管理占用主线程时
     * 这个延时任务会一直排不上（界面上转圈动画还在动，说明主线程没死，只是调度被推迟）。
     * 重试本身要重走 MFi 加载 + 重新建组，是个重活，本来就该在后台线程做。
     */
    private fun scheduleRetry(delayMillis: Long, sessionGeneration: Long) {
        // 快照在排队时定格：执行时 lastSurface/lastContext 可能已被新会话改掉，
        // 拿新会话的 Surface 去重启旧意图正是串话来源。
        val ctx = lastContext
        if (ctx == null) {
            Log.w(TAG, "无法重试：lastContext 已清空")
            return
        }
        val surface = lastSurface
        val width = lastWidth
        val height = lastHeight
        // Surface 快照的意图序号：快照之后投屏页换了 Surface（新 attach 意图），
        // 重试 start 不许把旧快照记成最新意图，补挂要以新 Surface 为准。
        val surfaceIntentSequence = attachSequence.get()
        Thread({
            try {
                Thread.sleep(delayMillis)
            } catch (_: InterruptedException) {
                return@Thread
            }
            // 睡醒先核对世代：中途 stop()（用户点断开）或新一轮 start() 接管，
            // 都不能再自己把会话拉起来。start 内部拿锁后还会再核对一次，
            // 堵住「核对通过、拿锁前被 stop」的窗口。
            if (!gate.isCurrent(sessionGeneration)) {
                Log.i(TAG, "丢弃过期的自动重试（会话已被停止或重启）")
                return@Thread
            }
            if (_state.value.connected || everRendered) return@Thread
            Log.i(TAG, "自动重试中…")
            runCatching {
                start(ctx, surface, width, height, manual = false,
                    expectedGeneration = sessionGeneration,
                    surfaceIntentSequence = surfaceIntentSequence)
            }.onFailure { Log.e(TAG, "重试失败", it) }
        }, "carplay-retry").apply { isDaemon = true }.start()
    }

    @Volatile
    private var activeSession: AirPlaySession? = null

    /**
     * 这一轮是否已经连上过 iPhone。
     *
     * OpenXPlay 明确记过一条坑：「等待 iPhone 自行重连」那一项还要「防止上一次会话排队的
     * 重建结束新的会话」。我们原来的 5 秒自动重试正是这种干扰 —— iPhone 刚建好会话，
     * 5 秒一到就把整个 controller 重来一遍，等于自己把会话拆了。所以连上过就不再自动重建。
     */
    @Volatile
    private var everConnected = false

    /** 已经出过画面 —— 此时任何「失败」都不该再推倒重建。 */
    @Volatile
    private var everRendered = false

    fun isRunning(): Boolean = controller != null

    /**
     * 本轮会话宣告的身份名（identification name / AirPlay deviceName）。
     * 失败文案里要告诉用户去 iPhone 设置里找哪个名字，必须与实际宣告一致——
     * 身份预设默认红旗 H5 后再写死「QPlay」会把用户指错地方。
     */
    @Volatile
    private var currentIdentityName: String = CarPlayIdentityPreset.HONGQI_H5.identificationName

    /**
     * 会话正在跑时按当前偏好重启一轮（首页切有线/无线档用）：复用上次的
     * Surface 与尺寸，在后台线程重走 [start]（MFi 加载是重活，不卡主线程）。
     * 没在跑返回 false，调用方提示「下次连接生效」即可。
     */
    fun restartIfRunning(context: Context): Boolean {
        if (controller == null) return false
        val app = context.applicationContext
        val surface = lastSurface
        val width = lastWidth
        val height = lastHeight
        // 世代号在意图产生时（调用线程）捕获：排队期间用户点了断开或新会话已起，
        // 这次重启执行时核对不上就放弃，不复活、不拆新会话。
        val expectedGeneration = gate.capture()
        val surfaceIntentSequence = attachSequence.get()
        Log.i(TAG, "按新偏好重启 CarPlay 会话（transport/identity 以 prefs 当前值为准）")
        Thread({
            runCatching {
                start(app, surface, width, height, manual = true,
                    expectedGeneration = expectedGeneration,
                    surfaceIntentSequence = surfaceIntentSequence)
            }.onFailure { Log.e(TAG, "重启 CarPlay 会话失败", it) }
        }, "carplay-restart").apply { isDaemon = true }.start()
        return true
    }

    /**
     * 后台线程启动（投屏页点屏幕手动重连用）：世代号在调用线程同步捕获，
     * 排队期间被 stop/新 start 超越就放弃，避免手动重连线程迟到复活已停会话。
     */
    fun startAsync(context: Context, surface: Surface?, width: Int, height: Int) {
        val app = context.applicationContext
        val expectedGeneration = gate.capture()
        val surfaceIntentSequence = attachSequence.get()
        Thread({
            runCatching {
                start(app, surface, width, height, manual = true,
                    expectedGeneration = expectedGeneration,
                    surfaceIntentSequence = surfaceIntentSequence)
            }.onFailure { Log.e(TAG, "手动重连失败", it) }
        }, "carplay-manual-retry").apply { isDaemon = true }.start()
    }

    /**
     * 启动接收端。可重复调用（会先停掉上一轮）。
     *
     * 任意线程可调：主体在 [gate] 锁内串行执行，四条启动线程并发也不会
     * 互相覆盖 controller 引用泄漏。排队意图（重试/重启/异步手动重连）传
     * [expectedGeneration]（意图产生时捕获），执行时已被超越就直接放弃。
     *
     * @param surface 视频输出目标；传 null 也能起（只建链，等 Activity 绑 Surface 再补）。
     */
    fun start(
        context: Context,
        surface: Surface?,
        width: Int,
        height: Int,
        manual: Boolean = true,
        expectedGeneration: Long? = null,
        surfaceIntentSequence: Long = attachSequence.get(),
    ): Boolean = gate.withLock {
        val token = gate.beginStart(expectedGeneration)
        if (token == null) {
            Log.i(TAG, "丢弃已被超越的排队启动（会话已被停止或重启）")
            false
        } else {
            startLocked(context, surface, width, height, manual, token, surfaceIntentSequence)
        }
    }

    /** [start] 主体，调用时已持有 [gate] 锁；[token] 是本轮会话世代令牌。 */
    private fun startLocked(
        context: Context,
        surface: Surface?,
        width: Int,
        height: Int,
        manual: Boolean,
        token: Long,
        surfaceIntentSequence: Long,
    ): Boolean {
        val app = context.applicationContext
        // 本轮 start 的 Surface 意图记账：序号比最新 attach 意图旧（快照型
        // start）时不覆盖，排队 attach 被本轮世代丢弃后补挂以最新意图为准；
        // 同号/更新时以 start 的 Surface 为最新，旧排队 attach 不再补挂盖它。
        attachIntents.record(surface, width, height, surfaceIntentSequence)
        if (surfaceIntentSequence > appliedAttachSequence) {
            appliedAttachSequence = surfaceIntentSequence
        }
        lastSurface = surface
        lastWidth = width
        lastHeight = height
        lastContext = app
        // 先拆上一轮再建新一轮：此前 MFi 失败时旧 controller 还活着、状态却已
        // 写成失败，isRunning 与界面互相矛盾；且旧 stop() 会顺手清 retryCount，
        // 让自动重试上限永远累积不上去。teardownLocked 只拆链路不动重试计数。
        teardownLocked()
        attachedSurface = null
        if (manual) {
            retryCount = 0
            everConnected = false
            everRendered = false
        }

        // 1) MFi：证书加载失败就别往下走了 —— 后面每一次握手都会被 iPhone 拒，
        //    症状是「连上了但一直黑屏」，极难反查，不如在这里明确失败。
        val mfi = CarPlayMfi.prepare(app)
        if (!mfi.ready) {
            Log.e(TAG, "MFi 未就绪：${mfi.detail}")
            _state.value = State(failed = true, status = "MFi 未就绪：${mfi.detail}")
            return false
        }
        val authenticator: MfiAuthenticator = CarPlayMfi.authenticatorOrNull() ?: run {
            _state.value = State(failed = true, status = "MFi 认证器为空")
            return false
        }

        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val identity = loadIdentity(prefs)
        // 链路与身份偏好（独立 prefs，不串扰 CarLink 的 usbLinkPreferred）：
        // transport 默认无线保持旧行为；身份默认红旗 H5。
        val linkPrefs = CarPlayLinkPreferences(app)
        val wired = linkPrefs.transportWired
        val preset = linkPrefs.identityPreset
        currentIdentityName = preset.identificationName
        // 蓝牙地址：复用 HiCar 四级自动渠道取真实地址（此前写死假地址
        // 02:00:00:00:00:02 且存进 prefs 沿用至今）；自动读不到退 HiCar 手填，
        // 再退存量真实地址，全无才回退假地址。旧假地址存量会被识别并刷新。
        val btChoice = CarPlayLinkPolicy.chooseBtMac(
            auto = runCatching { DeviceInfo.autoBluetoothAddress(app) }.getOrNull(),
            manual = runCatching { AppSettings(app).manualBluetoothAddress }.getOrNull(),
            stored = prefs.getString("bt_mac", null),
            storedSource = prefs.getString("bt_mac_source", null),
        )
        val btMac = btChoice.address
        if (btChoice.needsPersist) {
            // 地址与来源标记一并落盘：下次靠标记判定渠道可信度，防 bt_mac
            // 随自动渠道时有时无在两个地址间横跳（见 chooseBtMac）。
            prefs.edit()
                .putString("bt_mac", btMac)
                .putString("bt_mac_source", btChoice.persistSource)
                .apply()
        }
        Log.i(
            TAG,
            "CarPlay 蓝牙地址：$btMac（来源=${btChoice.source} ${btChoice.detail}" +
                "${if (btChoice.needsPersist) "，已刷新 prefs 存量" else ""}）",
        )
        Log.i(
            TAG,
            "CarPlay 链路：${if (wired) "有线(USB)" else "无线"}；身份预设=${preset.storedValue}" +
                "（name=${preset.identificationName} manufacturer=${preset.manufacturer} " +
                "model=${preset.modelIdentifier} deviceName=${preset.deviceName}）",
        )
        if (preset != CarPlayIdentityPreset.QPLAY) {
            // deviceName/name 变化影响 iPhone 侧配对记录归属：旧「QPlay」记录
            // 不会自动迁移，连不上时需在 iPhone 上忘记旧车后重新配对。
            Log.i(
                TAG,
                "CarPlay 身份已非旧版 QPlay：iPhone 若还记着旧配对（QPlay），" +
                    "请在 设置 → 通用 → CarPlay 车载 里忘记旧车后重新配对「${preset.identificationName}」",
            )
        }
        val ssid = prefs.getString("ssid", null) ?: DEFAULT_SSID.also {
            prefs.edit().putString("ssid", it).apply()
        }

        // 2) 配对记录持久化：iPhone 首次配对后会记一个长期公钥，丢了就得每次重新配对。
        val pairings = PairingStore { identifier, key ->
            prefs.edit().putString("pair_${identifier.take(64)}", Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        }
        prefs.all.forEach { (k, v) ->
            if (k.startsWith("pair_") && v is String) {
                runCatching {
                    pairings.save(k.removePrefix("pair_"), Base64.decode(v, Base64.NO_WRAP))
                }
            }
        }

        // 宣告给 iPhone 的显示尺寸：解码器、安全区键名、/info 三处必须用同一组值。
        // 基准尺寸查安全区；物理宽/缩放/帧率（0.11.0 H5 对齐）折算出宣告尺寸，
        // 解码器与 HEVC 探测用宣告尺寸，安全区键名仍用基准尺寸。
        val displayWidth = CarPlayDisplayPreferences.displayWidth(width)
        val displayHeight = CarPlayDisplayPreferences.displayHeight(height)
        // 安全区存键口径统一到运行时：把本轮 Surface 基准尺寸记下来，
        // 设置页按同一尺寸读写（此前设置页用屏幕尺寸，方向不同就查不到键）。
        CarPlayDisplayPreferences(app).recordRuntimeDisplaySize(displayWidth, displayHeight)
        val displayParams = CarPlayDisplayPreferences(app).mainDisplayParams()
        val advertised = CarPlayDisplayPreferences.applyMainDisplayParams(
            AirPlayDisplayConfig(widthPixels = displayWidth, heightPixels = displayHeight),
            displayParams,
        )
        Log.i(
            TAG,
            "CarPlay 显示参数：physicalWidthMm=${displayParams.physicalWidthMm} " +
                "scale=${displayParams.scale} fps=${displayParams.fps} " +
                "base=${displayWidth}x$displayHeight advertised=${advertised.widthPixels}x${advertised.heightPixels}",
        )

        val mediaSink = AndroidMediaSink(
            context = app,
            surface = surface,
            videoWidth = advertised.widthPixels,
            videoHeight = advertised.heightPixels,
            onScreenStreamActiveChanged = { type, active ->
                Log.i(TAG, "screen stream type=$type active=$active")
                // 模块 D：原生仪表副屏看门狗（110 起计时、111 到达算成功，6 秒超时降级镜像）。
                com.andrerinas.openheadunit.cluster.CarPlayClusterNativeController
                    .onStreamActive(type, active)
            },
            onClosed = { Log.i(TAG, "media sink closed") },
        )
        sink = mediaSink
        attachedSurface = surface

        val micPermitted = androidx.core.content.ContextCompat.checkSelfPermission(
            app, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val audioPrefs = com.shilapi.xcertplay.media.CarPlayAudioPreferences(app)
        Log.i(TAG, "CarPlay 麦克风：permission=$micPermitted codecPref=${audioPrefs.micCodecPreference}")
        val engine = com.shilapi.xcertplay.airplay.CarPlayMediaEngine(
            sink = mediaSink,
            microphoneEnabled = micPermitted,
        )

        // 回调带本轮令牌：旧 controller 的迟到回调（stop/新 start 之后）一律丢弃，
        // 不许把已停会话的状态写回「已连接」、也不许盖掉新会话状态。
        val listener = object : AirPlaySessionListener {
            override fun onSessionActive(session: AirPlaySession) {
                if (!gate.isCurrent(token)) return
                activeSession = session
                everConnected = true
                Log.i(TAG, "AirPlay 会话建立 controller=${session.controllerId}")
                main.post {
                    if (!gate.isCurrent(token)) return@post
                    _state.value = _state.value.copy(connected = true, failed = false, status = "已连接，正在出画面…")
                }
            }

            override fun onSessionEnded(session: AirPlaySession) {
                if (activeSession === session) activeSession = null
                if (!gate.isCurrent(token)) return
                Log.i(TAG, "AirPlay 会话结束")
                main.post {
                    if (!gate.isCurrent(token)) return@post
                    // 出过画面才算真用过；否则「会话结束」不要盖住上一条失败原因
                    // （iPhone 建完隧道立刻 TEARDOWN 时，失败文案会被这句覆盖掉）。
                    // connected 必须无条件清掉：重试线程和遮罩都靠它判断，否则卡在「已连接」。
                    if (!everRendered && _state.value.failed) {
                        _state.value = _state.value.copy(connected = false)
                    } else {
                        _state.value = _state.value.copy(connected = false, status = "会话已结束，等待重新连接")
                    }
                }
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                if (!gate.isCurrent(token)) return
                // 第一帧画面出来才算真的成功 —— 前面 connected 只代表信令通了。
                everRendered = true
                main.post {
                    if (!gate.isCurrent(token)) return@post
                    if (!_state.value.status.startsWith("已出画面")) {
                        _state.value = _state.value.copy(status = "已出画面")
                    }
                }
            }

            override fun onTransportError(message: String) {
                Log.w(TAG, "传输错误：$message")
                main.post {
                    if (gate.isCurrent(token)) {
                        _state.value = _state.value.copy(status = "传输错误：$message")
                    }
                }
            }

            override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
                Log.i(TAG, "iPhone 信息：$info")
            }

            override fun onDebugLog(message: String) {
                Log.d(TAG, message)
            }
        }

        // 2026-12-05 用户反馈 iCAR03 上 Wi-Fi Direct 起不来（老车机没有 P2P，CarLink 早上
        // 也改成了「手动开车机热点 + 手机加入」）。这里复用 QPlay「连接设置 → 车载热点」
        // 的选择：选了车机热点就用 MANUAL 模式（不再自己开 P2P 组），否则保持 Wi-Fi Direct。
        val qplay = com.andrerinas.openheadunit.utils.Settings(app)
        val manualHotspot = qplay.wifiConnectionMode == 3 &&
            qplay.nativeApTransport == 1 &&
            qplay.hotspotSsid.isNotBlank()
        // 有线档不碰热点：manual 字段全部置空，避免车机热点配置残缺时
        // CarPlayRuntimeConfig 的 MANUAL 校验把有线会话也拦下来。
        val manualSsid = if (!wired && manualHotspot) qplay.hotspotSsid else null
        val manualPassphrase =
            if (!wired && manualHotspot) qplay.hotspotPassword.ifBlank { null } else null
        Log.i(
            TAG,
            when {
                wired -> "CarPlay 有线：USB 数据线链路，不建热点（等 iPhone 插入/授权/重枚举）"
                manualHotspot ->
                    "CarPlay 热点：车机自带热点模式（ssid=${qplay.hotspotSsid}，密码${if (manualPassphrase == null) "无" else "已配置"}）"
                else -> "CarPlay 热点：Wi-Fi Direct（P2P）模式"
            }
        )

        // 模块 C：车辆信号开关在建链时读一次（下次连接生效，identification 随连接发出）。
        val moduleC = ModuleCPreferences(app)
        val vehicleStatusEnabled = moduleC.vehicleStatusEnabled
        if (vehicleStatusEnabled) {
            Log.i(TAG, "车辆信号上报已开启（VehicleStatus 组件随 identification 声明）")
        }
        val config = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            // transport 按独立偏好选（默认无线=旧行为；有线走协议层 WIRED 全链路：
            // USB 授权 → vendor request 重枚举 → iAP2/NCM → AirPlay）。
            transport = CarPlayLinkPolicy.transportFor(wired),
            // Wi-Fi Direct 建组：普通 App 就能拿到 AP 能力，不需要系统签名或 root。
            // iPhone 会以 STA 身份加入这个组，之后 mDNS 发现 + RTSP 建流。
            // 车机热点模式（MANUAL）则直接复用用户在系统设置里开好的热点，不自建网络。
            // 有线档此项无意义，保持默认 WIFI_P2P 且 manual 字段为空（见上）。
            wirelessHotspotMode =
                if (!wired && manualHotspot) com.shilapi.xcertplay.orchestration.WirelessHotspotMode.MANUAL
                else WirelessHotspotMode.WIFI_P2P,
            manualHotspotSsid = manualSsid,
            manualHotspotPassphrase = manualPassphrase,
            manualHotspotBand = com.shilapi.xcertplay.orchestration.ManualHotspotBand.AUTO,
            manualHotspotChannel = 0,
            manualHotspotSecurity =
                if (manualPassphrase == null) com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.OPEN
                else com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
            // identification 组装收口在 CarPlayLinkPolicy：有线 wireless=null +
            // 接口号 3；无线带 wireless 组件 + 接口号保持旧值 0。身份用预设。
            identification = CarPlayLinkPolicy.buildIdentification(
                preset = preset,
                wired = wired,
                serialNumber = identity.pairingId.replace("-", "").take(12).uppercase(),
                btMac = btMac,
                ssid = manualSsid ?: ssid,
                vehicleStatusEnabled = vehicleStatusEnabled,
            ),
            vehicleStatusReportingEnabled = vehicleStatusEnabled,
            label = preset.label,
            hostName = preset.hostName,
        )

        val opusMediaCodec = AudioCodecAvailability.opusMediaCodec
        val opusOutputAvailable = AudioCodecAvailability.opusDecoder
        val opusInputAvailable = AudioCodecAvailability.opusEncoder
        val pcmOutputMonoRates = AudioCodecAvailability.playableRates(1)
        val pcmOutputStereoRates = AudioCodecAvailability.playableRates(2)
        val pcmInputMonoRates = AudioCodecAvailability.recordableRates(1)
        Log.i(TAG, "CarPlay 音频能力：opusMediaCodec=$opusMediaCodec " +
            "opusSoftware=${opusOutputAvailable && !opusMediaCodec} " +
            "opusSoftwareBackend=${AudioCodecAvailability.opusSoftwareBackend} " +
            "opusEncode=$opusInputAvailable playMono=${pcmOutputMonoRates.sorted()} " +
            "playStereo=${pcmOutputStereoRates.sorted()} recordMono=${pcmInputMonoRates.sorted()}")

        // HEVC + 安全区（模块 A）：设置存独立 prefs（carplay_display），
        // 与 CarLink 投屏的 cast_hevc 互不影响。HEVC 默认开，但探测不到
        // 能解当前分辨率的硬/软解码器就自动关、退回 H.264，避免宣告了
        // 却解不出画面。安全区按显示分辨率存，未设置即全屏（旧行为）。
        val displayPrefs = CarPlayDisplayPreferences(app)
        // HEVC 探测在 alt 仪表流宣告之后做（见下方）：alt 尺寸须一并纳入探测，
        // 否则选中的解码器可能解不了仪表流。宣告结论仍只进 AirPlayConfig.hevc。
        val safeAreaRect = displayPrefs.safeArea(displayWidth, displayHeight)
        val safeAreaInsets = safeAreaRect?.let {
            SafeAreaPolicy.toInsets(it, displayWidth, displayHeight)
        }
        val drawUiOutsideSafeArea =
            displayPrefs.drawUiOutsideSafeArea(displayWidth, displayHeight)
        Log.i(
            TAG,
            "CarPlay 安全区：rect=$safeAreaRect insets=$safeAreaInsets " +
                "drawUIOutsideSafeArea=$drawUiOutsideSafeArea size=${displayWidth}x$displayHeight",
        )

        // 模块 D：原生仪表副屏（默认关；开启且探测到副屏才宣告 alt display，
        // 否则 cluster=null，/info 与旧行为一致）+ 局域网 Web 显示（默认关）。
        val clusterDisplay = com.andrerinas.openheadunit.cluster.CarPlayClusterNativeController
            .prepare(app, mediaSink, surface, displayWidth, displayHeight)
        // alt 尺寸告知 mediaSink 并纳入 HEVC 探测：探测与实际按名创建用同一
        // 候选顺序（HevcDecoderProbe.decoderNamesInCreationOrder）。
        if (clusterDisplay != null) {
            mediaSink.setAlternateVideoSize(clusterDisplay.widthPixels, clusterDisplay.heightPixels)
        }
        // 主屏与 alt 副屏分别按各自尺寸探测：两路是独立解码器实例，
        // 可以用不同解码器（主屏硬解 + 副屏软解也算可用），不要求同一台
        // 同时支持两尺寸。alt 探测用副屏宣告尺寸，与 alt 解码器实际
        // configure 的尺寸一致。
        val hevcProbe = HevcDecoderAvailability.probe(
            advertised.widthPixels, advertised.heightPixels,
        )
        val altHevcProbe = clusterDisplay?.let {
            HevcDecoderAvailability.probe(it.widthPixels, it.heightPixels)
        }
        val hevcDecision = CarPlayHevcPolicy.decide(
            displayPrefs.hevcEnabled, hevcProbe, altHevcProbe,
        )
        Log.i(
            TAG,
            "CarPlay HEVC：user=${displayPrefs.hevcEnabled} enabled=${hevcDecision.enabled} " +
                "reason=${hevcDecision.reason} selected=${hevcDecision.selectedDecoderName} " +
                "hw=${hevcProbe.hardwareNames} sw=${hevcProbe.softwareNames} " +
                "size=${advertised.widthPixels}x${advertised.heightPixels} " +
                "alt=${clusterDisplay?.let { "${it.widthPixels}x${it.heightPixels}" } ?: "none"} " +
                "altHw=${altHevcProbe?.hardwareNames} altSw=${altHevcProbe?.softwareNames}",
        )
        WebDisplayController.prepare(app) {
            WebDisplayController.FrameSource(attachedSurface, lastWidth, lastHeight)
        }

        val airPlayConfig = AirPlayConfig(
            // deviceName 随身份预设（默认「红旗 H5」）：iPhone 在 CarPlay 车载
            // 列表/mDNS 里看到的就是这个名字，换名影响旧配对记录归属（见上日志）。
            deviceName = preset.deviceName,
            deviceId = identity.pairingId.replace("-", "").take(12).uppercase(),
            btMac = btMac,
            // 2026-12-03：对齐上游 DiPlay 的真实 AirPlay 版本号。
            // 该值同时出现在 Bonjour srcvers TXT、/info 和 iAP2 0x4301 三处，
            // iPhone 27.2.1 可能据此判定接收端能力；原先的 "1.0.0" 是占位符。
            sourceVersion = "950.7.1",
            main = CarPlayDisplayPreferences.applyMainDisplayParams(
                AirPlayDisplayConfig(
                    widthPixels = displayWidth,
                    heightPixels = displayHeight,
                    safeArea = safeAreaInsets,
                    safeAreaDrawOutside = drawUiOutsideSafeArea,
                ),
                displayParams,
            ),
            cluster = clusterDisplay,
            // 右舵开关（设置页/引导页同一键）：进 /info rightHandDrive，下次连接生效。
            rightHandDrive = qplay.rightHandDrive,
            port = 7000,
            hevc = hevcDecision.enabled,
            opusOutputAvailable = opusOutputAvailable,
            opusInputAvailable = opusInputAvailable,
            pcmOutputMonoRates = pcmOutputMonoRates,
            pcmOutputStereoRates = pcmOutputStereoRates,
            pcmInputMonoRates = pcmInputMonoRates,
            microphone = micPermitted,
            microphoneOpus = audioPrefs.micCodecPreference !=
                com.shilapi.xcertplay.media.MicCodecPreference.LPCM,
            aacEldInputAvailable = micPermitted &&
                com.shilapi.xcertplay.media.AudioCodecAvailability.aacEldEncoder(48000, 2),
            aacEldOutputAvailable =
                com.shilapi.xcertplay.media.AudioCodecAvailability.aacEldDecoder(48000, 2),
            microphoneAacEld = audioPrefs.micCodecPreference ==
                com.shilapi.xcertplay.media.MicCodecPreference.AUTO ||
                audioPrefs.micCodecPreference ==
                com.shilapi.xcertplay.media.MicCodecPreference.AAC_ELD,
        )

        return try {
            val ctl = CarPlayController(
                context = app,
                config = config,
                airPlayConfig = airPlayConfig,
                identity = identity,
                pairings = pairings,
                listener = listener,
                media = engine,
                reportStatus = { status -> onStatus(status, token) },
                vehicleStatusProvider = if (vehicleStatusEnabled) {
                    // 只读诊断会话期间抑制上报：诊断不向手机发数据。
                    SuppressingVehicleStatusProvider(
                        delegate = AndroidVehicleSignalProvider(app) {
                            // GPS 填充是车辆信号的子开关：有效值 = 两者都开。
                            ModuleCPreferences(app).vehicleGpsSpeedEffective
                        },
                        suppress = { DiagnosticSessionManager.isActive() },
                    )
                } else {
                    null
                },
            )
            if (!gate.isCurrent(token)) {
                // 组装期间用户点了断开（stop 已递增世代、拆链路排队等锁）：
                // 本轮不许再发布 controller/状态，拆掉刚组装的半成品后放弃，
                // stop 的拆链路随后在锁内收尾。
                Log.i(TAG, "启动期间会话已被停止，放弃发布本轮 controller")
                runCatching { ctl.close() }
                teardownLocked()
                return false
            }
            controller = ctl
            ctl.start()
            _state.value = State(running = true, status = "正在启动…")
            Log.i(TAG, "CarPlayController started (mfi=${mfi.detail})")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "启动失败", t)
            val raw = t.message.orEmpty()
            // 车机热点模式下 SDK 抛的是英文原因；换成用户能照做的中文，避免「启动失败：The car
            // hotspot is off…」这种看不懂的提示（用户 2026-12-05 反馈）。
            val reason = when {
                raw.contains("car hotspot is off", ignoreCase = true) ->
                    "车机热点未开启：请先在车机设置里打开热点（名称/密码要与「连接设置 → 车载热点」一致），再回来重试"
                raw.contains("not connected to", ignoreCase = true) ->
                    "当前不在车机热点网络上：请先让车机连上自己的热点，再回来重试"
                raw.isBlank() -> "未知错误"
                else -> raw
            }
            _state.value = State(failed = true, status = "启动失败：$reason")
            teardownLocked()
            false
        }
    }

    /**
     * Surface 绑定 / 解绑（2026-12-03 晚：支持会话持续）。
     *
     * 用户要求 CarPlay 跟 CarLife/CarLink 一样：首页点「打开投屏」直接回到镜像画面，
     * 只有点「断开 CarPlay」才断开会话。所以退出投屏页只把 Surface 从解码器上摘掉，
     * 不 stop 协议栈；重新进入时把新 Surface 热挂回去 ——
     * [AndroidMediaSink.setSurface] 走 MediaCodec setOutputSurface，不重建会话。
     */
    fun attachSurface(surface: Surface?, width: Int, height: Int) {
        // 过世代门：意图产生时（调用线程，通常主线程）捕获世代号，真正
        // 执行时核对——排队期间被 stop/新 start 超越就整条丢弃，不把旧
        // Surface 挂到已停/新会话的 sink 上、不覆盖新会话的 lastSurface。
        // 主线程不等锁：锁空闲走 tryLock 快路径同步执行；锁被后台
        // start/stop 占着（start 可能正等主线程开窗）就转单线程后台排队，
        // 主线程立刻返回去跑开窗任务，避免互等超时。
        // 意图先记账：被新 start 世代丢弃后靠最新意图补挂（见 reapplyLatestLocked），
        // 这条往往正是投屏页当前 Surface，丢了就黑屏靠重进。
        val generation = gate.capture()
        val sequence = attachSequence.incrementAndGet()
        attachIntents.record(surface, width, height, sequence)
        val applied = gate.tryRunIfCurrent(generation) {
            attachSurfaceLocked(surface, width, height, sequence)
        }
        if (applied == null) {
            attachExecutor.execute {
                gate.withLock {
                    if (gate.isCurrent(generation)) {
                        attachSurfaceLocked(surface, width, height, sequence)
                    } else {
                        reapplyLatestLocked(sequence)
                    }
                }
            }
        } else if (!applied) {
            // 世代已变但锁空闲：同样转后台补挂判定，不在主线程等锁。
            attachExecutor.execute {
                gate.withLock { reapplyLatestLocked(sequence) }
            }
        }
    }

    /**
     * 排队 attach 被新世代丢弃后的补挂，调用时已持有 [gate] 锁。
     * 这条仍是最新意图且新会话已在跑、已挂的不是它，就把最新 Surface
     * 补挂到新会话 sink；stop 后无新会话/已有更新意图/已挂上则不补。
     */
    private fun reapplyLatestLocked(discardedSequence: Long) {
        val intent = attachIntents.shouldReapply(
            discardedSequence = discardedSequence,
            appliedSequence = appliedAttachSequence,
            sessionRunning = sink != null && controller != null,
            attachedSurface = attachedSurface,
        )
        if (intent == null) {
            Log.i(TAG, "丢弃过期的 attachSurface seq=$discardedSequence（会话已被停止或重启，无需补挂）")
            return
        }
        Log.i(TAG, "attachSurface seq=$discardedSequence 被新世代丢弃，用最新 Surface 补挂 ${intent.width}x${intent.height}")
        attachSurfaceLocked(intent.surface, intent.width, intent.height, intent.sequence)
    }

    /** attachSurface 本体，调用时已持有 [gate] 锁且世代仍为当前。 */
    private fun attachSurfaceLocked(surface: Surface?, width: Int, height: Int, sequence: Long) {
        if (sequence <= appliedAttachSequence) {
            // 更新的 attach 已先执行（快路径越过排队任务）：这条是旧意图，
            // 执行会把已销毁/已替换的 Surface 挂回去，丢弃。
            Log.i(TAG, "丢弃被更新 attach 超越的 attachSurface seq=$sequence")
            return
        }
        appliedAttachSequence = sequence
        val sameSurfaceSameSize = surface != null && surface === attachedSurface &&
            width == lastWidth && height == lastHeight
        lastSurface = surface
        if (width > 0) lastWidth = width
        if (height > 0) lastHeight = height
        // 降级镜像采的是主屏 Surface 快照：投屏页进出换 Surface 后必须通知副屏
        // 重绑，否则镜像永远采已销毁的旧 Surface 黑屏（协议栈未启动时为空操作）。
        com.andrerinas.openheadunit.cluster.CarPlayClusterNativeController
            .onMainSurfaceChanged(surface, lastWidth, lastHeight)
        val currentSink = sink
        if (currentSink == null) {
            Log.i(TAG, "attachSurface ${width}x${height} surface=${surface != null}（协议栈未启动，忽略）")
            return
        }
        if (surface == null) {
            val previous = attachedSurface
            if (previous != null) {
                runCatching { currentSink.clearSurface(STREAM_TYPE_MAIN_SCREEN, previous) }
                    .onFailure { Log.w(TAG, "clearSurface: ${it.message}") }
                attachedSurface = null
            }
            Log.i(TAG, "attachSurface: 画面已解绑，会话保持（重新进入投屏页会热挂回）")
            return
        }
        if (sameSurfaceSameSize) {
            // surfaceChanged 紧跟 surfaceCreated 同尺寸回调：已挂着，不重复
            // setSurface 折腾解码器。尺寸变了或换了 Surface 才真挂。
            Log.i(TAG, "attachSurface: 同 Surface 同尺寸 ${width}x${height}，已挂着不重复挂")
            return
        }
        runCatching { currentSink.setSurface(STREAM_TYPE_MAIN_SCREEN, surface) }
            .onFailure { Log.w(TAG, "setSurface: ${it.message}") }
        attachedSurface = surface
        Log.i(TAG, "attachSurface: 画面已热挂 ${width}x${height}")
    }

    /** 触摸回传：归一化坐标 → AirPlay HID。 */
    fun sendTouch(xFraction: Float, yFraction: Float, down: Boolean) {
        val session = activeSession ?: return
        val contact = AirPlayContact(
            id = 0,
            x = xFraction.toDouble().coerceIn(0.0, 1.0),
            y = yFraction.toDouble().coerceIn(0.0, 1.0),
            down = down,
        )
        runCatching { controller?.sendTouch(listOf(contact)) }
    }

    /** CarPlay 会话是否已建立（方向盘键接管判定用）。 */
    fun isMediaSessionActive(): Boolean = activeSession != null && _state.value.connected

    /**
     * 方向盘媒体键 → CarPlay HID media（现有 AirPlaySession.sendMedia 通道，
     * 按下+抬起一对报告）。无会话返回 false，调用方把按键还给系统。
     * 不走 CarPlayMediaCoordinator.sendMediaCommand：那条要求已有 NowPlaying
     * 元数据（state.available），切歌键在元数据到达前会被判 UNAVAILABLE。
     */
    fun sendMediaKey(command: MediaCommand): Boolean {
        val session = activeSession ?: return false
        return runCatching { session.sendMedia(command.hidIndex) }
            .onFailure { Log.w(TAG, "sendMediaKey $command failed: ${it.message}") }
            .getOrDefault(false)
    }

    fun stop() {
        // 关键：先递增世代让排队的重试/重启/异步启动与旧回调立刻失效，
        // 否则 stop 之后几秒会话又会被拉起来。副屏也先失效：组装中的 start
        // 若正卡在等主线程开窗，迟到的开窗任务会被副屏世代核对丢弃。
        val token = gate.beginStop()
        com.andrerinas.openheadunit.cluster.CarPlayClusterNativeController.stop()
        retryCount = 0
        attachedSurface = null
        // 故意不清 lastContext：那是 applicationContext，进程级生命周期，留着没有泄漏风险；
        // 清掉会导致「失败 → 想重试 → 发现 ctx 没了直接放弃」（实测 2026-12-03）。
        val onMain = Looper.myLooper() === Looper.getMainLooper()
        if (onMain && !gate.lock.tryLock()) {
            // 主线程不能等后台 start 放锁：start 可能正等主线程跑开窗任务，
            // 互等只能靠超时解。拆链路转后台线程排队（公平锁保证顺序），
            // 世代令牌保证它不会清掉期间新起的会话。
            Thread({ stopLocked(token) }, "carplay-stop").apply { isDaemon = true }.start()
            return
        }
        if (!onMain) gate.lock.lock()
        try {
            stopLockedBody(token)
        } finally {
            gate.lock.unlock()
        }
    }

    private fun stopLocked(token: Long) = gate.withLock { stopLockedBody(token) }

    /** 拆链路本体，调用时已持有 [gate] 锁。 */
    private fun stopLockedBody(token: Long) {
        if (!gate.isCurrent(token)) {
            // 排队期间已有更新的 start 接管：这次 stop 已被超越，
            // 新会话的 start 已自行拆过旧链路，这里不许清新会话。
            Log.i(TAG, "丢弃已被新会话超越的 stop")
            return
        }
        teardownLocked()
        _state.value = State()
    }

    /**
     * 只拆链路，不动重试状态。调用时必须已持有 [gate] 锁。
     *
     * 自动重试走的是 `start()`，而 `start()` 开头必须先把上一轮的 controller/sink 关掉；
     * 早先直接调 `stop()` 会把 [retryCount] 和 [lastContext] 一起清空 —— 结果就是
     * 「失败一次 → 重试一次 → 再无下文」（实测 2026-12-03）。
     */
    private fun teardownLocked() {
        // 模块 D：关原生副屏窗口/降级镜像与 Web 显示（未开启时为空操作）。
        com.andrerinas.openheadunit.cluster.CarPlayClusterNativeController.stop()
        WebDisplayController.stop()
        runCatching { controller?.close() }.onFailure { Log.w(TAG, "close controller: ${it.message}") }
        controller = null
        activeSession = null
        runCatching { sink?.close() }.onFailure { Log.w(TAG, "close sink: ${it.message}") }
        sink = null
    }

    // ------------------------------------------------------------------ 内部

    private fun onStatus(status: CarPlayStatus, sessionGeneration: Long) {
        // 世代号在回调产生时就已定格（reportStatus 闭包捕获本轮令牌）：
        // 旧 controller 的 Failed 不许在 stop+新 start 之后排重试误杀新会话。
        if (!gate.isCurrent(sessionGeneration)) {
            Log.i(TAG, "丢弃旧会话的迟到状态：$status")
            return
        }
        val text = when (status) {
            CarPlayStatus.DiscoveringMfi -> "正在查找 MFi 认证源…"
            CarPlayStatus.WaitingForMfi -> "等待 MFi 认证…"
            CarPlayStatus.RequestingMfiPermission -> "请求 MFi 权限…"
            CarPlayStatus.MfiReady -> "MFi 认证就绪（软件模拟）"
            CarPlayStatus.StartingHotspot -> "正在创建车机热点…"
            is CarPlayStatus.HotspotReady -> "热点已就绪：${status.ssid}"
            CarPlayStatus.WaitingForPairedIphone -> "等待已配对的 iPhone…"
            CarPlayStatus.ConnectingBluetooth -> "正在建立蓝牙连接…"
            CarPlayStatus.RunningWireless -> "无线通道已建立"
            CarPlayStatus.WirelessActive -> "无线链路已激活"
            CarPlayStatus.WirelessActiveFallback -> "无线链路已激活（回退模式）"
            CarPlayStatus.DiscoveringIphone -> "正在查找 iPhone…"
            CarPlayStatus.WaitingForIphone -> "等待 iPhone 连接…"
            CarPlayStatus.RequestingIphonePermission -> "请在 iPhone 上点「允许」"
            CarPlayStatus.WaitingForReenumeration -> "等待 iPhone 重新枚举…"
            CarPlayStatus.SelectingConfiguration -> "选择 USB 配置…"
            CarPlayStatus.OpeningDataPaths -> "打开数据通道…"
            CarPlayStatus.Pairing -> "正在配对…"
            CarPlayStatus.ConnectingControl -> "连接控制通道…"
            CarPlayStatus.AttachingNetwork -> "挂载网络通道…"
            is CarPlayStatus.NetworkAttached ->
                "网络通道已挂载（${if (status.actual == "TUN") "TUN/VPN" else "lwIP 用户态，免 VPN"}）"
            CarPlayStatus.RunningControl -> "控制通道已就绪"
            CarPlayStatus.ControlEnded -> "控制通道已断开"
            is CarPlayStatus.Failed -> "未连上：${friendlyFailure(status.message)}"
        }
        Log.i(TAG, "status: $text")
        main.post {
            // post 执行时再核对：排队期间 stop/新 start 已发生就整条丢弃，
            // 尤其不许再排自动重试（此前重试世代号在这里才捕获，必然是新世代）。
            if (!gate.isCurrent(sessionGeneration)) return@post
            _state.value = _state.value.copy(
                running = true,
                status = text,
                failed = status is CarPlayStatus.Failed,
                hotspot = if (status is CarPlayStatus.HotspotReady) "${status.ssid} @ ${status.address}" else _state.value.hotspot,
            )
            // 失败自动回退：等 5 秒重建（热点/mDNS/监听都会重来一遍）。
            // 不依赖 status.automaticRetry —— RFCOMM 被安卓机占住这条路径它给的是 false，
            // 但 iPhone 一配对成功就该重来，所以这里自己判。
            // 上限 8 次：手机一直不配合时不能无限刷日志和抢 Wi-Fi。
            // QPlay 修正：原先还要求 `!connected`，但 iPhone 拆会话的顺序是
            // 「Failed 状态先到 → 会话结束事件后到」，Failed 那一刻 connected 还是 true，
            // 于是永远排不上重试，界面停在「会话已结束，等待重新连接」成了死胡同
            // （2026-12-03 实测）。现在只看「没出过画面」，重试线程到点自己再判 connected。
            if (status is CarPlayStatus.Failed && !everRendered) {
                if (retryCount < MAX_RETRY) {
                    retryCount++
                    // OpenXPlay 的 IPHONE_RECONNECT_GRACE：会话在 RECORD 之前断掉时，
                    // iPhone 常常自己会回来重连（iOS 16+ 尤其明显）。这时如果按 5 秒就
                    // 重建整个栈，等于把它的重连路给堵了 —— 实测过「等待 iPhone 自行重连」
                    // 那一项必须配合更长的等待窗口。
                    val delay = if (everConnected) RECONNECT_GRACE_MS else RETRY_DELAY_MS
                    Log.i(TAG, "失败，${delay / 1000}s 后重试（${if (everConnected) "等 iPhone 自行重连" else "重建" }）")
                    scheduleRetry(delay, sessionGeneration)
                    if (!_state.value.connected) {
                        _state.value = _state.value.copy(
                            status = "$text（${delay / 1000} 秒后自动重试，也可点屏幕立即重连）",
                        )
                    }
                } else {
                    _state.value = _state.value.copy(
                        status = "$text（多次重试无果，请按返回再进一次）",
                    )
                }
            }
        }
    }

    /**
     * 把协议栈的英文异常翻成用户能照着做的一句话。
     *
     * 最常见的那条不是故障：controller 会挑当前已配对的蓝牙设备去连 iAP2 RFCOMM，
     * 如果挑中的是安卓手机（没有 CarPlay 的 deca-fade 服务），socket 立刻断 ——
     * 用户需要做的是「拿 iPhone 配对」，而不是"排查网络"。
     */
    private fun friendlyFailure(raw: String): String = when {
        raw.contains("socket might closed", true) || raw.contains("read failed", true) ->
            "蓝牙通道打不开。请拿 iPhone 与车机配对后再进来；若已配对，先在手机蓝牙里忽略此设备重配一次"
        raw.contains("AirPlay service", true) ->
            "AirPlay 服务未挂上（VPN 承载组件异常），退出重进一次"
        raw.contains("iAP tunnel is closed", true) || raw.contains("iAP2 tunnel", true) ->
            "iPhone 建好 Wi-Fi 隧道后又主动拆掉了会话（车机侧抓包确认 iPhone 没连隧道端口就撤了，" +
                "属于手机侧没放行）。请：① iPhone 解锁亮屏再试；② iPhone 设置 → 通用 → CarPlay 车载，" +
                "找到 $currentIdentityName，确认开关打开，或「忘记此车」后重连；③ 设置 → 蓝牙里忽略 $currentIdentityName 后重新配对，" +
                "留意手机上是否弹出「允许使用 CarPlay」"
        raw.contains("closed before tunnel iAP2 ready", true) ->
            "iPhone 在 Wi-Fi 控制通道就绪前断开了蓝牙。确认 iPhone 解锁亮屏，并在 设置 → 通用 → CarPlay 车载 里允许 $currentIdentityName"
        raw.contains("car hotspot is off", true) ->
            "车机热点未开启。请先在车机设置里打开热点（名称/密码要与「连接设置 → 车载热点」一致），" +
                "iPhone 连上该热点后再点「打开投屏」"
        raw.contains("not connected to", true) ->
            "车机没连在自己的热点上。请先打开车机热点并让车机连上它，再回来重试"
        raw.contains("First TCP", true) || raw.contains("first tcp", true) ->
            "iPhone 没有发起 AirPlay 连接。确认 iPhone 已加入上面的热点、蓝牙保持开启"
        else -> raw
    }

    private fun loadIdentity(prefs: android.content.SharedPreferences): AirPlayIdentity {        val priv = prefs.getString("id_priv", null)
        val pub = prefs.getString("id_pub", null)
        val pid = prefs.getString("id_pid", null)
        if (priv != null && pub != null && pid != null) {
            runCatching {
                return AirPlayIdentity(
                    Base64.decode(priv, Base64.NO_WRAP),
                    Base64.decode(pub, Base64.NO_WRAP),
                    pid,
                )
            }
        }
        val fresh = AirPlayIdentity.generate()
        prefs.edit()
            .putString("id_priv", Base64.encodeToString(fresh.privateKey, Base64.NO_WRAP))
            .putString("id_pub", Base64.encodeToString(fresh.publicKey, Base64.NO_WRAP))
            .putString("id_pid", fresh.pairingId)
            .apply()
        return fresh
    }

    /** AirPlay 主屏流类型（与协议栈里的 STREAM_TYPE_MAIN_SCREEN 一致）。 */
    private const val STREAM_TYPE_MAIN_SCREEN = 110

    /** WIFI_P2P 建组后真实 SSID 由系统给，这里只是 identification 的占位值。 */
    private const val DEFAULT_SSID = "QPlay-CarPlay"

    private const val MAX_RETRY = 8
    private const val RETRY_DELAY_MS = 5000L

    /** OpenXPlay `IPHONE_RECONNECT_GRACE`：会话在 RECORD 前结束时留给 iPhone 的重连窗口。 */
    private const val RECONNECT_GRACE_MS = 25_000L
}

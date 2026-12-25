package com.andrerinas.openheadunit.cluster

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceView
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.view.IProjectionView
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Owns the instrument-cluster mirror end to end.
 *
 * Android Auto gives a head unit one video stream, so there is nothing to decode twice: the mirror
 * is a sampled copy of the picture already on the main screen. That sets the whole shape of this
 * class — it needs three things alive at once and does nothing until all three are:
 *
 *  1. a **session** (`onSessionStarted`), so a disabled or disconnected unit costs nothing;
 *  2. a **source**, the projection view showing that stream (`onProjectionViewAvailable`);
 *  3. a **sink**, a window on the cluster display (`onSinkAvailable`).
 *
 * A fourth precondition, the cluster display itself, is re-checked on every display change, because
 * the projection layer comes and goes with the stock cluster UI.
 *
 * On top of those, `Settings.clusterMapTrigger` may withhold the mirror entirely while a map app is
 * idle or absent ([ClusterTriggerPolicy]). Because the mirror samples whatever the main picture
 * happens to be, it has no way of knowing that on its own. The gate is re-checked by [watcher] while
 * the mirror is off — the frame pump cannot do it, since it stops when there is no window to draw
 * into — and closing the window is what hands the stock cluster UI its layer back.
 *
 * All public entry points are safe to call from any thread and from any lifecycle state; the work is
 * marshalled onto the main looper, every step is idempotent, and every failure path tears down to
 * "feature off" rather than leaving a half-built window behind.
 */
object ClusterProjectionController {

    private const val TAG_PREFIX = "Cluster: "

    /** How long without a usable frame before the failure counter is reported. */
    private const val FAILURE_LOG_THRESHOLD = 30

    /** Interval of the throughput log while the mirror is live. */
    private const val RATE_LOG_INTERVAL_MS = 10_000L

    /**
     * How often the trigger is re-checked while the mirror is withheld.
     *
     * Half a second is far below the time it takes a driver to notice the cluster coming back, and
     * the cost of a tick is a volatile read plus a comparison, so this can be cheap enough to run for
     * as long as the session lasts.
     */
    private const val WATCH_INTERVAL_MS = 500L

    /** Where the mirror ended up being carried; also a diagnostic to report in the settings UI. */
    enum class Route { NONE, OVERLAY, PRESENTATION, ACTIVITY }

    private val handler = Handler(Looper.getMainLooper())

    // ---- inputs, all written on the main looper ----
    private var enabled = false
    private var applicationContext: Context? = null
    private var hostContext = WeakReference<Context>(null)
    private var sourceView: IProjectionView? = null
    private var sink: ClusterMirrorView? = null

    // CarPlay 原生副屏失败降级：主屏只有裸 Surface（无 IProjectionView）时从这里采样。
    // 非空即代表本会话由原生副屏降级强制启用镜像，不受 clusterMapEnabled 开关影响。
    private var externalSurface: android.view.Surface? = null
    private var externalWidth = 0
    private var externalHeight = 0

    // 降级镜像已武装（原生副屏失败、本会话强制镜像），但主屏 Surface 可能
    // 暂时不存在（投屏页退出/还没进）：armed 与 externalSurface 分开记，
    // Surface 回来时 updateMirrorFallbackSurface 重绑恢复，不再永久黑屏。
    private var mirrorFallbackArmed = false

    // 通用镜像帧源（修复项 12）：CarLink/HiCar/CarLife/CarPlay 投屏页的主画面
    // SurfaceView，由 ClusterMirrorFrameSource 生命周期监听喂进来。此前帧源入口
    // 零调用方，开关开了也不出镜像；现在开关（cluster-map-enabled）+ 投屏中
    // 即采样送副屏，原生 alt 流开启时按 ClusterMirrorPolicy 让行。
    private var mirrorSurfaceView: SurfaceView? = null
    private var mirrorKind: ClusterMirrorPolicy.SourceKind = ClusterMirrorPolicy.SourceKind.UNKNOWN

    /** 给设置页/诊断的中文状态文案（协调者 UI 直接读，与原生副屏 statusText 同口径）。 */
    @Volatile
    var statusText: String = "未开启"
        private set

    /** 镜像泵是否正在往副屏送帧（诊断用）。 */
    @Volatile
    var mirrorRunning: Boolean = false
        private set

    // ---- state derived from the inputs ----
    private var display: Display? = null
    private var viewport = ClusterDisplayPolicy.Viewport(0, 0, 0, 0)
    private var route = Route.NONE
    private var presentation: ClusterPresentation? = null
    private var overlayWindow: ClusterOverlayWindow? = null

    // overlay 在这块屏上失败过（被拒/落错屏）：本会话内不再重试 overlay，直接走
    // Presentation/Activity，避免每次 display 事件都重复失败一遍。设置刷新时清掉，
    // 这样用户中途授了悬浮窗权限还能切回 overlay 优先。
    private val overlayFailedDisplayIds = mutableSetOf<Int>()
    private var hostActivity = WeakReference<ClusterHostActivity>(null)
    private var grabber: ClusterFrameGrabber? = null
    private var grabberSource: IProjectionView? = null
    private var grabberMirrorView: SurfaceView? = null
    private var grabberExternalSurface: android.view.Surface? = null
    private var inFlight = false
    private var consecutiveFailures = 0
    private var failureReported = false
    private var consecutiveBlackFrames = 0
    private var blackReported = false
    private var lastDecision: ClusterMirrorPolicy.Decision? = null
    private var unavailableReported = false
    private var framesSinceLog = 0L
    private var lastRateLogMs = 0L
    private var displayListenerRegistered = false
    private var watching = false
    private var lastAllowed = true

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = reevaluate("display $displayId added")

        override fun onDisplayRemoved(displayId: Int) = reevaluate("display $displayId removed")

        override fun onDisplayChanged(displayId: Int) = reevaluate("display $displayId changed")
    }

    /**
     * Re-checks the trigger while the mirror is withheld, and only then.
     *
     * The frame pump would be the obvious place, but it stops re-arming itself when there is no
     * window to draw into, so it is structurally unable to notice navigation starting. This loop is
     * independent of it, and stops itself the moment the feature is switched off, so it cannot
     * outlive a session.
     */
    private val watcher = object : Runnable {
        override fun run() {
            if (!enabled) {
                watching = false
                return
            }
            val allowed = mirrorAllowed()
            if (allowed != lastAllowed) {
                lastAllowed = allowed
                reevaluate("navigation ${activityLabel()}")
            }
            handler.postDelayed(this, WATCH_INTERVAL_MS)
        }
    }

    private val pump = object : Runnable {
        override fun run() {
            if (!enabled) {
                mirrorRunning = false
                return
            }
            val view = sink
            if (view == null) {
                mirrorRunning = false
                return
            }
            val tickStartedMs = SystemClock.elapsedRealtime()
            val activeGrabber = grabber
            if (activeGrabber != null && !inFlight) {
                inFlight = true
                activeGrabber.grab { bitmap ->
                    inFlight = false
                    if (bitmap != null) {
                        consecutiveFailures = 0
                        failureReported = false
                        onFrameSampled(bitmap, activeGrabber)
                        val target = sink
                        if (target != null) {
                            target.submit(bitmap, placementFor(bitmap))
                            framesSinceLog++
                            mirrorRunning = true
                        }
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures >= FAILURE_LOG_THRESHOLD && !failureReported) {
                            failureReported = true
                            mirrorRunning = false
                            statusText =
                                "仪表镜像采样失败：${sourceLabel()} 画面采不到" +
                                    "（连续 $consecutiveFailures 次），副屏暂无镜像"
                            AppLog.w(
                                "${TAG_PREFIX}no frame from ${activeGrabber.label} after " +
                                    "$FAILURE_LOG_THRESHOLD attempts; the mirror is idle"
                            )
                        }
                    }
                    logRateIfDue()
                }
            }
            // 节流把本帧耗时算进去（ClusterMirrorPolicy.nextDelayMs），慢车机不叠加漂移。
            val elapsedMs = SystemClock.elapsedRealtime() - tickStartedMs
            handler.postDelayed(this, ClusterMirrorPolicy.nextDelayMs(fpsSetting(), elapsedMs))
        }
    }

    /**
     * 一帧采样成功后的黑屏判定：抽样像素近乎全黑且持续 [ClusterMirrorPolicy.BLACK_REPORT_THRESHOLD]
     * 帧，如实报状态；若是缩放采样，先退回原尺寸重试一次（个别固件缩放 PixelCopy 出黑图），
     * 仍黑则多半是投屏未出画面或 Surface 受保护，继续采样等它恢复，不关窗假装没事。
     */
    private fun onFrameSampled(bitmap: android.graphics.Bitmap, activeGrabber: ClusterFrameGrabber) {
        if (!ClusterMirrorPolicy.isBlackFrame(samplePixels(bitmap))) {
            if (blackReported) {
                AppLog.i("${TAG_PREFIX}mirror picture recovered from black frames")
                statusText = "仪表镜像已出画面（${sourceLabel()}）"
            }
            consecutiveBlackFrames = 0
            blackReported = false
            return
        }
        consecutiveBlackFrames++
        if (consecutiveBlackFrames < ClusterMirrorPolicy.BLACK_REPORT_THRESHOLD || blackReported) {
            return
        }
        if (activeGrabber.forceExactSize()) {
            // 已切原尺寸，给它一个新窗口证明自己，不立刻报黑。
            consecutiveBlackFrames = 0
            return
        }
        blackReported = true
        statusText =
            "仪表镜像采样到黑屏：${sourceLabel()} 主画面未出图或 Surface 受保护，副屏暂无画面"
        AppLog.w(
            "${TAG_PREFIX}mirror sampling black frames x$consecutiveBlackFrames " +
                "from ${activeGrabber.label} ${bitmap.width}x${bitmap.height}; " +
                "main picture may not be up yet or the surface is protected"
        )
    }

    /** 16x9 网格抽样像素给黑屏判定；整图 getPixels 在 1920x720 上太贵，抽样足够。 */
    private fun samplePixels(bitmap: android.graphics.Bitmap): IntArray {
        if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.isRecycled) return IntArray(0)
        val columns = 16
        val rows = 9
        val pixels = IntArray(columns * rows)
        var index = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5f) * bitmap.height / rows).toInt().coerceIn(0, bitmap.height - 1)
            for (column in 0 until columns) {
                val x = ((column + 0.5f) * bitmap.width / columns).toInt()
                    .coerceIn(0, bitmap.width - 1)
                pixels[index++] = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
            }
        }
        return pixels
    }

    private fun sourceLabel(): String = when {
        externalSurface != null || mirrorFallbackArmed -> "CarPlay 降级镜像"
        mirrorSurfaceView != null -> mirrorKind.label
        sourceView != null -> "Android Auto"
        else -> "投屏"
    }

    // ------------------------------------------------------------------ public API

    /** An Android Auto session came up. Does nothing unless the feature is switched on. */
    fun onSessionStarted(context: Context) = post {
        ClusterMirrorFrameSource.ensureRegistered(context)
        applicationContext = context.applicationContext
        // A latch left over from the previous session must not outlive it, or the mirror would come
        // up on the strength of a map app that walked away an hour ago. Reset before the early
        // return below: the signal is also what the diagnostics read.
        NavigationActivitySignal.reset()
        enabled = settingsOf(context)?.clusterMapEnabled == true || externalSurface != null ||
            mirrorFallbackArmed
        if (!enabled) {
            AppLog.i("${TAG_PREFIX}session started but the mirror is disabled")
            return@post
        }
        registerDisplayListener(context)
        evaluate(context, "session started")
        startWatcher()
    }

    /** The session went away (disconnect, task removed, service destroyed). Always tears down. */
    fun onSessionStopped() = post {
        // AA 会话结束不掐 CarPlay 降级镜像：armed 时保留帧源与窗口。
        if (!mirrorFallbackArmed) externalSurface = null
        NavigationActivitySignal.reset()
        if (mirrorFallbackArmed) {
            enabled = true
            applicationContext?.let { evaluate(it, "AA session stopped, fallback continues") }
            return@post
        }
        // AA 会话结束不该顺带掐掉正在跑的 CarLink/HiCar 通用镜像。
        val context = applicationContext
        if (mirrorSurfaceView != null && context != null &&
            settingsOf(context)?.clusterMapEnabled == true
        ) {
            enabled = true
            evaluate(context, "AA session stopped, generic mirror continues")
            return@post
        }
        enabled = false
        stopWatcher()
        teardown("session stopped")
    }

    /** The activity that shows the phone's picture is up; remember it as the frame source. */
    fun onProjectionViewAvailable(activity: Activity, view: IProjectionView) = post {
        hostContext = WeakReference(activity)
        val changed = sourceView !== view
        sourceView = view
        if (changed) releaseGrabber()
        if (applicationContext == null) applicationContext = activity.applicationContext
        if (enabled) evaluate(activity, "projection view available")
    }

    /** The projection view is going away; its surface is about to stop producing frames. */
    fun onProjectionViewLost(view: IProjectionView) = post {
        if (sourceView !== view) return@post
        sourceView = null
        releaseGrabber()
        teardown("projection view lost")
    }

    /**
     * 通用镜像帧源就绪：[ClusterMirrorFrameSource] 在 CarLink/HiCar/CarLife/CarPlay
     * 投屏页找到主画面 SurfaceView 时调用。开关开且原生 alt 流没占副屏时，
     * 立刻采样主画面送副屏（判定见 [ClusterMirrorPolicy.decide]）。
     */
    fun onMirrorSourceAvailable(
        activity: Activity,
        kind: ClusterMirrorPolicy.SourceKind,
        surfaceView: SurfaceView,
    ) = post {
        hostContext = WeakReference(activity)
        applicationContext = activity.applicationContext
        val changed = mirrorSurfaceView !== surfaceView
        mirrorSurfaceView = surfaceView
        mirrorKind = kind
        if (changed) releaseGrabber()
        enabled = settingsOf(activity)?.clusterMapEnabled == true || externalSurface != null ||
            mirrorFallbackArmed
        if (!enabled) {
            statusText = "未开启"
            mirrorRunning = false
            AppLog.i(
                "${TAG_PREFIX}${kind.label} projecting but mirror switch " +
                    "(cluster-map-enabled) is off"
            )
            teardown("mirror switch off", keepListener = true)
            return@post
        }
        registerDisplayListener(activity)
        evaluate(activity, "${kind.label} projection source available")
        startWatcher()
    }

    /** 投屏页离开（stopped/destroyed/finishing）：撤帧源，关镜像窗把副屏还给原车 UI。 */
    fun onMirrorSourceLost(surfaceView: SurfaceView) = post {
        if (mirrorSurfaceView !== surfaceView) return@post
        val kind = mirrorKind
        mirrorSurfaceView = null
        mirrorKind = ClusterMirrorPolicy.SourceKind.UNKNOWN
        releaseGrabber()
        if (externalSurface != null || mirrorFallbackArmed) {
            // CarPlay 降级镜像还在跑（或等新 Surface），通用帧源离开不影响它；
            // 重新进入投屏页时 updateMirrorFallbackSurface 会把新 Surface 绑回来。
            enabled = true
            applicationContext?.let { evaluate(it, "${kind.label} source lost, fallback continues") }
            return@post
        }
        enabled = false
        mirrorRunning = false
        stopWatcher()
        statusText = "已开启，等待投屏画面"
        teardown("${kind.label} projection source lost")
    }

    /**
     * CarPlay 原生 alt 流状态变化（宣告/出画面/降级/停止）时由
     * [CarPlayClusterNativeController] 转发：原生占副屏时通用镜像让行，
     * 原生撤下后若开关开且还在投屏，通用镜像自动接上。
     */
    fun onNativeAltStateChanged(context: Context) = post {
        applicationContext = context.applicationContext
        if (mirrorSurfaceView == null && externalSurface == null && !mirrorFallbackArmed) {
            return@post
        }
        enabled = settingsOf(context)?.clusterMapEnabled == true || externalSurface != null ||
            mirrorFallbackArmed
        if (!enabled) return@post
        registerDisplayListener(context)
        evaluate(context, "native alt state=${CarPlayClusterNativeController.state}")
    }

    /** A cluster window came up. */
    fun onSinkAvailable(view: ClusterMirrorView) = post {
        sink = view
        if (enabled) evaluate(view.context, "sink available")
    }

    /**
     * A cluster window went away (presentation dismissed, host activity finished, the stock cluster
     * UI taking its layer back).
     *
     * The sink is dropped and the pump stopped, but the display listener stays registered and no
     * window is reopened here. Reopening would race a carrier that is still tearing down, and on a
     * firmware that grants this layer and then revokes it repeatedly it would relaunch a window per
     * event. The same display change that takes the layer away is what brings it back, so
     * [evaluate] is left to reopen from there — one decision point, not two.
     */
    fun onSinkLost(view: ClusterMirrorView) = post {
        if (sink !== view) return@post
        sink = null
        route = Route.NONE
        handler.removeCallbacks(pump)
        releaseGrabber()
    }

    /**
     * CarPlay 原生仪表副屏失败后的降级入口：把主屏 Surface 采样镜像到副屏。
     *
     * 与 AA 镜像共用同一套窗口/泵，只是帧源是裸 Surface 且本会话强制启用
     * （用户开的是「原生副屏」，不该再要求他同时打开镜像开关）。
     * API < 24 没有 `PixelCopy(Surface)`，直接放弃并留日志。
     */
    fun startMirrorFallback(
        context: Context,
        surface: android.view.Surface?,
        width: Int,
        height: Int,
    ) = post {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            AppLog.w("${TAG_PREFIX}mirror fallback unavailable below API 24 (PixelCopy)")
            return@post
        }
        ClusterMirrorFrameSource.ensureRegistered(context)
        applicationContext = context.applicationContext
        // Surface 暂时没有（还没进投屏页/刚退出）也先武装：之后投屏页
        // attachSurface 会经 updateMirrorFallbackSurface 把新 Surface 绑回来，
        // 此前直接放弃，降级镜像整轮会话永久黑屏。
        mirrorFallbackArmed = true
        externalSurface = surface
        if (width > 0) externalWidth = width
        if (height > 0) externalHeight = height
        releaseGrabber()
        enabled = true
        statusText = if (surface != null) {
            "原生副屏失败，已降级为主屏镜像"
        } else {
            "原生副屏失败，已降级为主屏镜像（等待投屏画面）"
        }
        registerDisplayListener(context)
        AppLog.i(
            "${TAG_PREFIX}mirror fallback armed surface=${surface != null} " +
                "${externalWidth}x$externalHeight"
        )
        evaluate(context, "carplay native cluster fallback")
        startWatcher()
    }

    /**
     * 主屏 Surface 换绑（投屏页进出/旋转）：降级镜像武装中才处理。
     * 新 Surface 立刻重建采样器恢复出图；null 表示画面暂时离开，
     * 关窗等新 Surface，不采已销毁的旧 Surface。
     */
    fun updateMirrorFallbackSurface(
        context: Context,
        surface: android.view.Surface?,
        width: Int,
        height: Int,
    ) = post {
        if (!mirrorFallbackArmed) return@post
        if (externalSurface === surface && surface != null) return@post
        applicationContext = context.applicationContext
        externalSurface = surface
        if (width > 0) externalWidth = width
        if (height > 0) externalHeight = height
        releaseGrabber()
        enabled = true
        statusText = if (surface != null) {
            "原生副屏失败，已降级为主屏镜像"
        } else {
            "原生副屏失败，已降级为主屏镜像（等待投屏画面）"
        }
        registerDisplayListener(context)
        AppLog.i(
            "${TAG_PREFIX}mirror fallback surface ${if (surface != null) "rebound" else "lost"} " +
                "${externalWidth}x$externalHeight"
        )
        evaluate(context, "carplay fallback surface changed")
        startWatcher()
    }

    /** 原生副屏恢复/会话结束时撤掉降级镜像（不影响 AA 镜像开关本身）。 */
    fun stopMirrorFallback() = post {
        if (!mirrorFallbackArmed && externalSurface == null) return@post
        mirrorFallbackArmed = false
        externalSurface = null
        externalWidth = 0
        externalHeight = 0
        releaseGrabber()
        val context = applicationContext
        if (context == null || settingsOf(context)?.clusterMapEnabled != true ||
            (sourceView == null && mirrorSurfaceView == null)
        ) {
            enabled = false
            mirrorRunning = false
            stopWatcher()
            teardown("mirror fallback stopped")
        } else {
            evaluate(context, "mirror fallback stopped, mirror continues")
        }
    }

    /** The host activity hands itself over so [teardown] can finish it. */
    fun onHostActivityCreated(activity: ClusterHostActivity) = post {
        hostActivity = WeakReference(activity)
    }

    /** Settings changed while running; re-reads everything and rebuilds if needed. */
    fun refresh(context: Context) = post {
        // 设置页保存开关是现有活入口之一：顺带注册帧源监听，之后进
        // CarLink/HiCar 投屏页就能自动出镜像（此前这里只重读开关、无帧源，等于死开关）。
        ClusterMirrorFrameSource.ensureRegistered(context)
        applicationContext = context.applicationContext
        overlayFailedDisplayIds.clear()
        if (settingsOf(context)?.clusterMapEnabled != true && externalSurface == null &&
            !mirrorFallbackArmed
        ) {
            enabled = false
            mirrorRunning = false
            statusText = "未开启"
            stopWatcher()
            teardown("disabled")
            return@post
        }
        registerDisplayListener(context)
        enabled = true
        if (mirrorSurfaceView == null && sourceView == null && externalSurface == null &&
            !mirrorFallbackArmed
        ) {
            statusText = "已开启，等待投屏画面（进入 CarLink/HiCar 等投屏页后自动镜像）"
        }
        evaluate(context, "settings changed")
        startWatcher()
    }

    /** Last route used, for diagnostics. */
    fun currentRoute(): Route = route

    /**
     * Candidate displays plus the shared selection policy's verdict, for the
     * settings screen's availability text and diagnostics.
     */
    fun describeDisplays(context: Context): String {
        val infos = ClusterDisplayLocator.allCandidates(context).map { it.info() }
        val selection = ClusterDisplaySelection.select(infos)
        val verdict = selection?.let {
            " -> ${it.info.displayId}:${it.info.name} tier=${it.tier} reason=${it.reason}"
        } ?: " -> none"
        return "[${ClusterDisplaySelection.describe(infos)}]$verdict"
    }

    // ------------------------------------------------------------------ evaluation

    private fun evaluate(context: Context, reason: String) {
        if (!enabled) return
        val settings = settingsOf(context) ?: return

        // 通用镜像（CarLink/HiCar 等）统一过策略判定：原生 alt 流占副屏时让行，
        // 开关/API/帧源不满足时不开窗。AA 旧路与 CarPlay 降级路有自己的启用语义，不在此拦。
        if (mirrorSurfaceView != null && externalSurface == null && sourceView == null &&
            !mirrorFallbackArmed
        ) {
            val decision = ClusterMirrorPolicy.decide(
                ClusterMirrorPolicy.Inputs(
                    mirrorEnabled = settings.clusterMapEnabled,
                    sourceKind = mirrorKind,
                    sourcePresent = true,
                    nativeAltState = when (CarPlayClusterNativeController.state) {
                        CarPlayClusterNativeController.State.OFF ->
                            ClusterMirrorPolicy.NativeAltState.OFF
                        CarPlayClusterNativeController.State.DECLARED ->
                            ClusterMirrorPolicy.NativeAltState.DECLARED
                        CarPlayClusterNativeController.State.ACTIVE ->
                            ClusterMirrorPolicy.NativeAltState.ACTIVE
                        CarPlayClusterNativeController.State.FALLBACK ->
                            ClusterMirrorPolicy.NativeAltState.FALLBACK
                    },
                    apiLevel = Build.VERSION.SDK_INT,
                )
            )
            if (decision != lastDecision) {
                lastDecision = decision
                AppLog.i(
                    "${TAG_PREFIX}mirror decision=$decision kind=${mirrorKind.label} " +
                        "native=${CarPlayClusterNativeController.state} ($reason)"
                )
            }
            if (decision != ClusterMirrorPolicy.Decision.START) {
                mirrorRunning = false
                statusText = when (decision) {
                    ClusterMirrorPolicy.Decision.HOLD_NATIVE_ALT ->
                        "原生仪表副屏优先，镜像让行"
                    ClusterMirrorPolicy.Decision.STOP_DISABLED -> "未开启"
                    ClusterMirrorPolicy.Decision.UNSUPPORTED_API ->
                        "系统版本过低（需 Android 7+），仪表镜像不可用"
                    else -> "已开启，等待投屏画面"
                }
                teardown("mirror decision=$decision", keepListener = true)
                return
            }
        }

        // 没有任何帧源时不开窗：空窗只会盖住原车仪表 UI 还没画面（旧行为在
        // 设置页打开关、还没进投屏时就会开）。等帧源入口 evaluate 时再开。
        if (externalSurface == null && sourceView == null && mirrorSurfaceView == null) {
            mirrorRunning = false
            teardown("no frame source yet ($reason)", keepListener = true)
            return
        }

        // Withhold the mirror when the selected tier says so, and tear down rather than idle: a
        // window left open would keep the stock cluster UI from getting its layer back, and a
        // transparent window showing the last frame is worse than no mirror at all.
        if (!mirrorAllowed()) {
            teardown(
                "mirror idle, trigger=${triggerOf(settings)} activity=${activityLabel()}",
                keepListener = true,
            )
            return
        }

        // 与原生仪表流共用选屏策略；候选列表与选中理由由 Locator 打进日志。
        val located = ClusterDisplayLocator.select(
            context,
            preferredName = settings.clusterMapDisplayName,
            explicitDisplayId = settings.clusterMapDisplayId,
        )
        val candidate = located?.candidate
        if (candidate == null) {
            mirrorRunning = false
            statusText = "未探测到仪表副屏，镜像无处显示"
            if (!unavailableReported) {
                unavailableReported = true
                AppLog.i(
                    "${TAG_PREFIX}no cluster display yet ($reason); all displays=" +
                        ClusterDisplayLocator.describeAll(context)
                )
            }
            teardown("cluster display unavailable", keepListener = true)
            return
        }
        unavailableReported = false

        val (width, height) = ClusterDisplayLocator.sizeOf(candidate.display)
        val mode = viewportModeOf(settings)
        val resolved = ClusterDisplayPolicy.viewport(candidate.name, width, height, mode)

        // Rebuild the window only when something it depends on actually changed; the display list is
        // polled on every display event and rebuilding on each one would flicker.
        val reuse = display?.displayId == candidate.display.displayId &&
            viewport == resolved &&
            sink != null &&
            route != Route.NONE
        display = candidate.display
        viewport = resolved

        if (!reuse) {
            AppLog.i(
                "${TAG_PREFIX}$reason -> display ${candidate.display.displayId}:${candidate.name} " +
                    "${width}x${height} tier=${located?.selection?.tier} " +
                    "reason=${located?.selection?.reason} mode=$mode " +
                    "viewport=${resolved.left},${resolved.top}," +
                    "${resolved.width}x${resolved.height}" +
                    " trigger=${triggerOf(settings)} nav=${activityLabel()}"
            )
            openWindow(context, candidate.display, resolved, settings)
        }

        ensureGrabber()
        startPump()
        if (sink != null && grabber != null && !blackReported && !failureReported) {
            statusText = "仪表镜像已开启（${sourceLabel()} -> 副屏 ${width}x$height）"
        } else if (sink == null) {
            statusText = "仪表副屏窗口打开失败，镜像未显示"
        }
    }

    private fun openWindow(
        context: Context,
        target: Display,
        targetViewport: ClusterDisplayPolicy.Viewport,
        settings: Settings,
    ) {
        closeWindow()
        // A zero-width viewport means the resolution is not one the band offsets are known for; the
        // policy already falls back to the whole display in that case, so this is a real guard.
        if (targetViewport.isEmpty) {
            AppLog.w("${TAG_PREFIX}viewport is empty; not opening a window")
            return
        }

        if (!settings.clusterMapUseHostActivity &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1
        ) {
            // 1) overlay 悬浮窗优先（H5 呈现方式）：有悬浮窗权限时先试，能落在
            //    非 presentation 类别的屏上；无权限/被拒/落错屏再回退下面两条。
            if (target.displayId !in overlayFailedDisplayIds) {
                lateinit var overlay: ClusterOverlayWindow
                overlay = ClusterOverlayWindow(
                    context = context,
                    display = target,
                    onMisplaced = { onOverlayMisplaced(overlay, target.displayId) },
                ) { displayContext ->
                    ClusterMirrorView(displayContext).apply { setViewport(targetViewport) }
                }
                if (overlay.tryShow()) {
                    overlayWindow = overlay
                    route = Route.OVERLAY
                    sink = overlay.contentView as ClusterMirrorView
                    AppLog.i("${TAG_PREFIX}cluster window route=OVERLAY display=${target.displayId}")
                    return
                }
                if (ClusterOverlayWindow.canUse(context)) {
                    // 有权限还失败是这块屏的问题，本会话别再重试；无权限只是没授，
                    // 授了之后 refresh 会清掉失败记录，这里不记。
                    overlayFailedDisplayIds += target.displayId
                }
            }

            // 2) Presentation。Prefer a themed activity context: a service context cannot always create a window on a
            // secondary display even with SYSTEM_ALERT_WINDOW, and the projection activity is alive
            // exactly whenever there is something to mirror.
            val outer = hostContext.get() ?: context
            val created = runCatching {
                ClusterPresentation(outer, target, targetViewport)
            }.getOrElse { error ->
                AppLog.w("${TAG_PREFIX}presentation construction failed (${error.message})")
                null
            }
            if (created != null && created.tryShow()) {
                presentation = created
                route = Route.PRESENTATION
                AppLog.i("${TAG_PREFIX}cluster window route=PRESENTATION display=${target.displayId}")
                // Register the presentation's own view as the sink here rather than waiting for a
                // callback: the window is already up, so the next pump tick can draw immediately.
                sink = created.mirrorView
                return
            }
            runCatching { created?.dismiss() }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val options = ActivityOptions.makeBasic()
            options.setLaunchDisplayId(target.displayId)
            val intent = ClusterHostActivity.newIntent(context.applicationContext, targetViewport)
            val started = runCatching {
                context.applicationContext.startActivity(intent, options.toBundle())
                true
            }.getOrElse { error ->
                AppLog.w("${TAG_PREFIX}host activity launch failed (${error.message})")
                false
            }
            if (started) {
                route = Route.ACTIVITY
                AppLog.i("${TAG_PREFIX}cluster window route=ACTIVITY display=${target.displayId}")
                return
            }
        }

        AppLog.w("${TAG_PREFIX}could not open any cluster window on display ${target.displayId}")
        route = Route.NONE
    }

    /**
     * overlay 静默落到别的屏（窗口已被 [ClusterOverlayWindow] 撤掉）：记下这块屏
     * 本会话不再试 overlay，重新评估走 Presentation/Activity。
     */
    private fun onOverlayMisplaced(overlay: ClusterOverlayWindow, displayId: Int) = post {
        if (overlayWindow !== overlay) return@post
        overlayWindow = null
        sink = null
        route = Route.NONE
        overlayFailedDisplayIds += displayId
        handler.removeCallbacks(pump)
        releaseGrabber()
        AppLog.w("${TAG_PREFIX}overlay misplaced for display $displayId; retrying without overlay")
        val context = applicationContext ?: return@post
        if (enabled) evaluate(context, "overlay misplaced")
    }

    private fun closeWindow() {
        // Detach the state *before* tearing the window down. `Presentation.dismiss()` calls `onStop()`
        // synchronously, and that forwards here through [onSinkLost]; if the state still pointed at
        // the dying window, that callback would re-enter this class and could reopen a window from
        // inside the one being closed.
        val dyingPresentation = presentation
        val dyingOverlay = overlayWindow
        val dyingActivity = hostActivity.get()
        presentation = null
        overlayWindow = null
        hostActivity = WeakReference(null)
        sink = null
        route = Route.NONE

        dyingOverlay?.let { runCatching { it.dismiss() } }
        dyingPresentation?.let { runCatching { it.dismiss() } }
        dyingActivity?.let { activity -> runCatching { activity.finish() } }
    }

    // ------------------------------------------------------------------ frame pump

    private fun ensureGrabber() {
        // 帧源优先级：CarPlay 降级裸 Surface > AA 投影 View > 通用投屏 SurfaceView。
        val surface = externalSurface
        if (surface != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // 按 Surface 身份判重：换了新 Surface 必须重建采样器，
                // 此前只看类型，旧采样器一直采已销毁的 Surface 永久黑屏。
                if (grabber is SurfaceGrabber && grabberExternalSurface === surface) return
                releaseGrabber()
                grabber = SurfaceGrabber(
                    surface, externalWidth, externalHeight, viewport.width, viewport.height,
                )
                grabberExternalSurface = surface
                AppLog.i("${TAG_PREFIX}sampling the CarPlay main surface with the pixelcopy-surface backend")
            } else {
                releaseGrabber()
            }
            return
        }
        val view = sourceView
        if (view == null) {
            // 通用镜像：采样 CarLink/HiCar 等投屏页的主画面 SurfaceView（PixelCopy，
            // 与 Web 显示采样主屏 Surface 同一路），尺寸按副屏视口/1920x720 适配。
            val mirrorView = mirrorSurfaceView
            if (mirrorView != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                if (grabber is SurfaceViewGrabber && grabberMirrorView === mirrorView) return
                releaseGrabber()
                grabber = SurfaceViewGrabber(mirrorView, viewport.width, viewport.height)
                grabberMirrorView = mirrorView
                AppLog.i(
                    "${TAG_PREFIX}sampling ${mirrorKind.label} projection view " +
                        "with the pixelcopy backend viewport=${viewport.width}x${viewport.height}"
                )
            } else {
                releaseGrabber()
            }
            return
        }
        if (grabber != null && grabberSource === view) return
        releaseGrabber()
        val created = ClusterFrameGrabber.forView(view, viewport.width, viewport.height)
        if (created == null) {
            if (!failureReported) {
                failureReported = true
                AppLog.w(
                    "${TAG_PREFIX}the ${view.javaClass.simpleName} backend cannot be sampled on API " +
                        "${Build.VERSION.SDK_INT}; the mirror stays off"
                )
            }
            return
        }
        grabber = created
        grabberSource = view
        AppLog.i("${TAG_PREFIX}sampling the projection view with the ${created.label} backend")
    }

    private fun releaseGrabber() {
        grabber?.release()
        grabber = null
        grabberSource = null
        grabberMirrorView = null
        grabberExternalSurface = null
        inFlight = false
        consecutiveFailures = 0
        consecutiveBlackFrames = 0
    }

    private fun startPump() {
        handler.removeCallbacks(pump)
        if (sink == null || grabber == null) return
        framesSinceLog = 0
        lastRateLogMs = SystemClock.elapsedRealtime()
        handler.post(pump)
    }

    private fun placementFor(bitmap: android.graphics.Bitmap): ClusterCropPolicy.Placement {
        val settings = applicationContext?.let { settingsOf(it) }
        val request = ClusterCropPolicy.Request(
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            viewportWidth = viewport.width,
            viewportHeight = viewport.height,
            sourceLeftPercent = settings?.clusterMapSourceLeftPercent ?: 0f,
            sourceTopPercent = settings?.clusterMapSourceTopPercent ?: 0f,
            sourceRightPercent = settings?.clusterMapSourceRightPercent ?: 100f,
            sourceBottomPercent = settings?.clusterMapSourceBottomPercent ?: 100f,
            zoomPercent = settings?.clusterMapZoomPercent ?: 100,
            panXPercent = settings?.clusterMapPanXPercent ?: 0,
            panYPercent = settings?.clusterMapPanYPercent ?: 0,
            fit = if (settings?.clusterMapCenterCrop == true) {
                ClusterCropPolicy.Fit.CENTER_CROP
            } else {
                ClusterCropPolicy.Fit.FIT_CENTER
            },
        )
        return ClusterCropPolicy.compute(request)
    }

    /** 镜像帧率设置（cluster-map-fps，默认 10）；节流计算在 [ClusterMirrorPolicy]。 */
    private fun fpsSetting(): Int =
        applicationContext?.let { settingsOf(it)?.clusterMapFps } ?: ClusterMirrorPolicy.DEFAULT_FPS

    private fun logRateIfDue() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastRateLogMs
        if (elapsed < RATE_LOG_INTERVAL_MS) return
        val fps = framesSinceLog * 1000f / elapsed
        AppLog.i(
            "${TAG_PREFIX}${String.format(Locale.US, "%.1f", fps)} fps over ${elapsed}ms " +
                "route=$route viewport=${viewport.width}x${viewport.height} " +
                "nav=${activityLabel()} sinkDrawn=${sink?.drawnFrames ?: 0}"
        )
        framesSinceLog = 0
        lastRateLogMs = now
    }

    // ------------------------------------------------------------------ teardown

    private fun teardown(reason: String, keepListener: Boolean = false) {
        handler.removeCallbacks(pump)
        closeWindow()
        releaseGrabber()
        if (!keepListener) {
            unregisterDisplayListener()
            overlayFailedDisplayIds.clear()
            display = null
            viewport = ClusterDisplayPolicy.Viewport(0, 0, 0, 0)
        }
        AppLog.i("${TAG_PREFIX}stopped ($reason)")
    }

    // ------------------------------------------------------------------ plumbing

    private fun reevaluate(reason: String) {
        val context = applicationContext ?: return
        if (!enabled) return
        evaluate(context, reason)
    }

    private fun registerDisplayListener(context: Context) {
        if (displayListenerRegistered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        runCatching { manager.registerDisplayListener(displayListener, handler) }
            .onSuccess { displayListenerRegistered = true }
            .onFailure { AppLog.w("${TAG_PREFIX}display listener not registered (${it.message})") }
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val context = applicationContext ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        runCatching { manager.unregisterDisplayListener(displayListener) }
        displayListenerRegistered = false
    }

    /**
     * Settings are backed by credential-encrypted storage, which is unreadable while the device is
     * locked; a mirror is meaningless then anyway, so a failure is reported as "off".
     */
    private fun settingsOf(context: Context): Settings? = runCatching { Settings(context) }
        .getOrElse { error ->
            AppLog.w("${TAG_PREFIX}settings unavailable (${error.message})")
            null
        }

    private fun viewportModeOf(settings: Settings): ClusterDisplayPolicy.ViewportMode =
        when (settings.clusterMapViewport) {
            Settings.ClusterViewportMode.MAP_BAND -> ClusterDisplayPolicy.ViewportMode.MAP_BAND
            Settings.ClusterViewportMode.SIDE_CARD -> ClusterDisplayPolicy.ViewportMode.SIDE_CARD
            Settings.ClusterViewportMode.FULL_BLEED -> ClusterDisplayPolicy.ViewportMode.FULL_BLEED
            Settings.ClusterViewportMode.AUTO -> ClusterDisplayPolicy.ViewportMode.AUTO
        }

    private fun triggerOf(settings: Settings): ClusterTriggerPolicy.Trigger =
        when (settings.clusterMapTrigger) {
            Settings.ClusterTrigger.CRUISE_AND_NAV -> ClusterTriggerPolicy.Trigger.CRUISE_AND_NAV
            Settings.ClusterTrigger.NAV_ONLY -> ClusterTriggerPolicy.Trigger.NAV_ONLY
            Settings.ClusterTrigger.ALWAYS -> ClusterTriggerPolicy.Trigger.ALWAYS
        }

    /** Whether the tier selected right now lets the mirror be on. */
    private fun mirrorAllowed(): Boolean {
        // CarPlay 降级镜像与通用镜像（CarLink/HiCar 等）不吃导航触发档位：这些链路的
        // 导航状态没喂给 NavigationActivitySignal，按档位判定会把镜像永远扣住，副屏一直黑。
        // 档位只约束 AA 旧路（有导航信号的那条）。
        if (externalSurface != null || mirrorSurfaceView != null || mirrorFallbackArmed) {
            return true
        }
        val settings = applicationContext?.let { settingsOf(it) } ?: return false
        return ClusterTriggerPolicy.shouldMirror(
            triggerOf(settings),
            NavigationActivitySignal.snapshot(),
            SystemClock.elapsedRealtime(),
        )
    }

    /** The navigation state, as a log word rather than an enum ordinal. */
    private fun activityLabel(): String = when (
        ClusterTriggerPolicy.activity(
            NavigationActivitySignal.snapshot(),
            SystemClock.elapsedRealtime(),
        )
    ) {
        NavigationActivity.NONE -> "absent"
        NavigationActivity.CRUISE -> "cruising"
        NavigationActivity.NAVIGATION -> "navigating"
    }

    /**
     * Runs [watcher] only when it can change anything: with `ALWAYS` the answer is a constant yes, so
     * the loop would be pure overhead. The tier can be switched at runtime, so this is re-decided on
     * every settings change rather than only at startup.
     */
    private fun startWatcher() {
        val settings = applicationContext?.let { settingsOf(it) } ?: return
        if (triggerOf(settings) == ClusterTriggerPolicy.Trigger.ALWAYS) {
            stopWatcher()
            return
        }
        if (watching) return
        // Seed the comparison from reality so the first tick does not fire a redundant evaluation.
        // Deliberately *not* done when the loop is already running: a caller re-seeding it could
        // swallow a change that lands between two ticks, and the watcher would then have nothing left
        // to notice, leaving the mirror closed with the trigger saying it may be open.
        lastAllowed = mirrorAllowed()
        watching = true
        handler.post(watcher)
    }

    private fun stopWatcher() {
        watching = false
        handler.removeCallbacks(watcher)
    }

    private inline fun post(crossinline block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            block()
        } else {
            handler.post { block() }
        }
    }
}

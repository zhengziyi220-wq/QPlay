package com.andrerinas.openheadunit.cluster

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.andrerinas.openheadunit.utils.AppLog
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.media.AndroidMediaSink
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay 原生仪表副屏的接线层：宣告判定、副屏 Presentation、第二路解码 Surface、
 * 6 秒看门狗与失败降级到 [ClusterProjectionController] 镜像。
 *
 * 时序（由 CarPlayRuntime 驱动，全部主线程）：
 *  1. [prepare] 在组装 AirPlayConfig 前调用：读设置（默认关）→ 按共用选屏策略
 *     （[ClusterDisplaySelection]，与镜像投屏同一份）探测副屏 →
 *     两者都满足才返回宣告参数并立刻把副屏窗口开出来（overlay 悬浮窗优先，
 *     无权限/被拒回退 Presentation），让 Surface 赶在
 *     iPhone 建流前挂到第二路解码器（type 111），避免 alt 流先落到主屏 Surface。
 *  2. [onStreamActive] 收到主流（110）active 后启动 6 秒看门狗；副屏 Surface 就绪
 *     且 alt 流（111）active 才算成功。
 *  3. 超时/窗口被拒 → 关原生窗口、摘 Surface，降级为现有镜像
 *     （[ClusterProjectionController.startMirrorFallback]，采样主屏 Surface）。
 *  4. [stop] 会话 teardown 时调用：关窗口、摘 Surface、撤降级镜像。
 *
 * 无副屏或开关关时 [prepare] 返回 null，/info 里不出现第二块 display，
 * iPhone 行为与现在完全一致。
 */
object CarPlayClusterNativeController {

    private const val TAG = "ClusterNative: "
    const val STREAM_TYPE_MAIN = 110
    const val STREAM_TYPE_ALT = 111

    enum class State { OFF, DECLARED, ACTIVE, FALLBACK }

    @Volatile
    var state: State = State.OFF
        private set

    /** 给设置页/诊断的中文状态文案（协调者 UI 直接读）。 */
    @Volatile
    var statusText: String = "未开启"
        private set

    private val handler = Handler(Looper.getMainLooper())

    /**
     * 会话世代号：每次 [prepare]（新会话）与 [stop] 都递增。所有异步回调
     * （看门狗、stream active、overlay 落错屏、runOnMainBlocking 迟到任务、
     * 降级镜像）都带产生时的世代号，执行时核对不上就丢弃——迟到开窗不与
     * 降级镜像双抢副屏，迟到 stop 不清新会话。
     */
    private val sessionGeneration = AtomicLong(0L)

    /** 已降级镜像的会话世代；-1 表示本会话还没降级。FALLBACK 守卫按会话判，不跨会话残留。 */
    @Volatile
    private var fallbackGeneration = -1L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sink: AndroidMediaSink? = null
    private var presentation: NativeClusterPresentation? = null
    private var overlayWindow: ClusterOverlayWindow? = null

    /** 当前副屏窗口的载体（OVERLAY / PRESENTATION / NONE），日志与诊断用。 */
    @Volatile
    private var windowRoute: String = "NONE"
    private var altSurface: Surface? = null

    /** 主屏 Surface 快照：投屏页进出换 Surface 时由 [onMainSurfaceChanged] 更新，不是一次性快照。 */
    @Volatile
    private var mainSurface: Surface? = null

    @Volatile
    private var mainWidth = 0

    @Volatile
    private var mainHeight = 0
    private var watchdog: CarPlayClusterPolicy.Watchdog? = null
    private var declaration: CarPlayClusterPolicy.Declaration? = null

    /** 当前看门狗所属会话世代（watchdogTick 是共享 Runnable，靠它核对）。 */
    @Volatile
    private var watchdogGeneration = -1L

    private val watchdogTick = object : Runnable {
        override fun run() {
            val generation = watchdogGeneration
            if (generation != sessionGeneration.get()) return
            val dog = watchdog ?: return
            when (dog.evaluate(SystemClock.elapsedRealtime())) {
                CarPlayClusterPolicy.Watchdog.Verdict.OK -> {
                    state = State.ACTIVE
                    statusText = "原生仪表副屏已出画面"
                    AppLog.i("${TAG}alt screen active, native cluster up")
                    // 原生已占副屏：通知通用镜像让行（若它正开着）。
                    appContext?.let { ClusterProjectionController.onNativeAltStateChanged(it) }
                }
                CarPlayClusterPolicy.Watchdog.Verdict.FAILED ->
                    failToMirror("6 秒超时：${dog.failureReason()}", generation)
                CarPlayClusterPolicy.Watchdog.Verdict.WAITING ->
                    handler.postDelayed(this, WATCHDOG_POLL_MS)
            }
        }
    }

    /**
     * 决定是否宣告副屏。返回非 null 时调用方把它填进 `AirPlayConfig.cluster`。
     *
     * @param mainSurface 主屏 Surface（降级镜像的帧源），可为 null（降级时再放弃）。
     */
    fun prepare(
        context: Context,
        mediaSink: AndroidMediaSink,
        mainSurface: Surface?,
        mainWidth: Int,
        mainHeight: Int,
    ): AirPlayDisplayConfig? {
        // CarPlay 会话启动是现有活入口：顺带注册通用镜像帧源监听，之后切到
        // CarLink/HiCar 投屏时镜像开关（cluster-map-enabled）能真正出画面。
        ClusterMirrorFrameSource.ensureRegistered(context)
        // 新会话先递增世代：上一轮的看门狗/迟到开窗/迟到 stop 全部失效，
        // FALLBACK 状态也随之按会话重置（此前 keepStatus 把 FALLBACK 留到
        // 第二轮，窗口失败时 failToMirror 被守卫吞掉，副屏黑窗无镜像）。
        val generation = sessionGeneration.incrementAndGet()
        val cleaned = runOnMainBlocking(generation) {
            stopInternal(keepStatus = true, resetState = true); true
        }
        if (cleaned == null) {
            // 主线程 2 秒没跑上清理（或已被更新的会话超越）：不宣告、不降级，
            // 排一个普通清理任务等主线程空了再收旧窗口，世代核对防清新会话。
            if (generation == sessionGeneration.get()) {
                state = State.OFF
                statusText = "副屏窗口清理超时，未宣告仪表副屏"
                AppLog.w("${TAG}prepare aborted: main thread cleanup timed out")
                handler.post {
                    if (generation == sessionGeneration.get()) {
                        stopInternal(keepStatus = true, resetState = true)
                    }
                }
            }
            return null
        }
        if (generation != sessionGeneration.get()) return null
        appContext = context.applicationContext
        sink = mediaSink
        this.mainSurface = mainSurface
        this.mainWidth = mainWidth
        this.mainHeight = mainHeight

        val prefs = runCatching {
            context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        }.getOrNull()
        val enabled = prefs?.getBoolean(CarPlayClusterPolicy.KEY_ENABLED, false) == true
        if (!enabled) {
            state = State.OFF
            fallbackGeneration = -1L
            statusText = "未开启"
            return null
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) {
            state = State.OFF
            fallbackGeneration = -1L
            statusText = "系统版本过低，不支持副屏"
            AppLog.w("${TAG}disabled below API 17 (no Presentation)")
            return null
        }

        // 与镜像投屏共用选屏策略；候选列表与选中理由由 Locator 打进日志（真机排查）。
        val located = ClusterDisplayLocator.select(context)
        val selected = located?.let {
            CarPlayClusterPolicy.Candidate(
                it.candidate.display.displayId,
                it.candidate.name,
                it.candidate.width,
                it.candidate.height,
                it.candidate.flags,
            )
        }
        val declared = CarPlayClusterPolicy.declaration(
            enabled = true,
            candidate = selected,
            prefWidth = prefs?.getInt(CarPlayClusterPolicy.KEY_WIDTH, 0) ?: 0,
            prefHeight = prefs?.getInt(CarPlayClusterPolicy.KEY_HEIGHT, 0) ?: 0,
            prefFps = prefs?.getInt(CarPlayClusterPolicy.KEY_FPS, CarPlayClusterPolicy.DEFAULT_FPS)
                ?: CarPlayClusterPolicy.DEFAULT_FPS,
        )
        if (declared == null || selected == null) {
            // 开了开关但没副屏：不宣告，也不降级镜像（镜像同样没地方显示）。
            state = State.OFF
            fallbackGeneration = -1L
            statusText = "未探测到副屏，未宣告"
            AppLog.i(
                "${TAG}enabled but no secondary display; not declaring altScreen " +
                    "(presentations=${ClusterDisplayLocator.describeAll(context)})"
            )
            return null
        }

        declaration = declared
        watchdog = CarPlayClusterPolicy.Watchdog()
        watchdogGeneration = generation
        val display = located?.candidate?.display
        // prepare 可能在重试线程上被调；窗口必须在主线程开，同步等结果再决定宣告。
        // 超时则迟到任务被取消（见 runOnMainBlocking），不会在降级镜像之后又开窗双抢。
        val opened = display != null && runOnMainBlocking(generation) {
            openWindow(context, display, declared, generation)
        } == true
        if (generation != sessionGeneration.get()) {
            // 开窗期间会话已被 stop/新会话超越：不宣告，窗口由超越方的清理收尾。
            declaration = null
            watchdog = null
            return null
        }
        if (opened && windowRoute == "NONE") {
            // overlay 刚开就被发现落错屏并已降级镜像（主线程回调抢在宣告前）：
            // 不再宣告，避免状态被下面的 DECLARED 覆盖掉降级结论。
            declaration = null
            watchdog = null
            return null
        }
        if (!opened) {
            // 窗口都开不出来就别宣告了：宣告了 iPhone 会推流，画面却无处可去。
            // 直接走镜像降级（镜像有 Activity 兜底路线，Presentation 被拒时可能还行）。
            declaration = null
            watchdog = null
            failToMirror("副屏窗口打开失败", generation)
            return null
        }

        state = State.DECLARED
        // 已宣告即占副屏：通用镜像从现在起让行，不等 alt 流真正 active。
        ClusterProjectionController.onNativeAltStateChanged(context)
        statusText = "已宣告仪表副屏 ${declared.width}x${declared.height}@${declared.fps}，等待 iPhone 推流"
        AppLog.i(
            "${TAG}declaring altScreen display=${declared.displayId}:${selected.name} " +
                "${declared.width}x${declared.height}@${declared.fps}fps " +
                "tier=${located?.selection?.tier} reason=${located?.selection?.reason} " +
                "route=$windowRoute"
        )
        return AirPlayDisplayConfig(
            widthPixels = declared.width,
            heightPixels = declared.height,
            fps = declared.fps,
        )
    }

    /** CarPlayRuntime 的 screen-stream active 回调转发（type 110 主流 / 111 仪表流）。 */
    fun onStreamActive(type: Int, active: Boolean) {
        val generation = sessionGeneration.get()
        handler.post {
            if (generation != sessionGeneration.get()) return@post
            val dog = watchdog ?: return@post
            when {
                type == STREAM_TYPE_MAIN && active -> {
                    dog.onMainStreamActive(SystemClock.elapsedRealtime())
                    handler.removeCallbacks(watchdogTick)
                    handler.post(watchdogTick)
                }
                type == STREAM_TYPE_ALT && active -> {
                    dog.onAltStreamActive()
                    AppLog.i("${TAG}alt stream (111) active")
                }
                type == STREAM_TYPE_ALT && !active && state == State.ACTIVE -> {
                    // 仪表流中途停了（导航结束等）：保留窗口等它回来，不降级、不黑主屏。
                    statusText = "仪表流已暂停，等待恢复"
                    AppLog.i("${TAG}alt stream (111) inactive; keeping window")
                }
            }
        }
    }

    /** 会话 teardown：关原生窗口、摘 Surface、撤降级镜像。任意线程可调。 */
    fun stop() {
        // 先递增世代：排队中的开窗/看门狗/降级任务立刻失效；
        // 本次 stop 的清理任务若迟到且新会话已起，也会被核对丢弃，不清新会话。
        val generation = sessionGeneration.incrementAndGet()
        handler.post {
            if (generation == sessionGeneration.get()) stopInternal(keepStatus = false)
        }
    }

    /**
     * 主屏 Surface 变化（投屏页进出/旋转）：更新降级镜像帧源。
     * 已在降级镜像中就立刻重绑新 Surface（null=暂停等新 Surface）；
     * 还没降级只更新快照，之后 failToMirror 用的是最新 Surface。
     */
    fun onMainSurfaceChanged(surface: Surface?, width: Int, height: Int) {
        mainSurface = surface
        if (width > 0) mainWidth = width
        if (height > 0) mainHeight = height
        if (state != State.FALLBACK) return
        val context = appContext ?: return
        ClusterProjectionController.updateMirrorFallbackSurface(
            context, surface, mainWidth, mainHeight,
        )
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 开副屏窗口：overlay 悬浮窗优先（H5 呈现方式，有悬浮窗权限时），
     * 无权限/被拒/落错屏回退 Presentation；两者都不成才返回 false。
     */
    private fun openWindow(
        context: Context,
        display: Display,
        declared: CarPlayClusterPolicy.Declaration,
        generation: Long,
    ): Boolean {
        // overlay 内容与 Presentation 共用同一块黑底 SurfaceView 构造。
        lateinit var overlay: ClusterOverlayWindow
        overlay = ClusterOverlayWindow(
            context = context,
            display = display,
            onMisplaced = {
                // overlay 静默落到别的屏（多半是主屏）：窗口已被撤，
                // 原生流无处显示，降级镜像（镜像会再走 overlay→Presentation→Activity，
                // 其 overlay 若同样落错屏会被它记为失败并改走 Presentation）。
                if (generation == sessionGeneration.get() && overlayWindow === overlay) {
                    overlayWindow = null
                    windowRoute = "NONE"
                    failToMirror("overlay 落错屏", generation)
                }
            },
        ) { displayContext ->
            createAltSurfaceView(displayContext, declared.width, declared.height) { surface ->
                if (generation == sessionGeneration.get()) onAltSurface(surface)
            }
        }
        if (overlay.tryShow()) {
            overlayWindow = overlay
            windowRoute = "OVERLAY"
            AppLog.i("${TAG}cluster window route=OVERLAY display=${display.displayId}")
            return true
        }

        val created = runCatching {
            NativeClusterPresentation(context, display, declared.width, declared.height) { surface ->
                if (generation == sessionGeneration.get()) onAltSurface(surface)
            }
        }.getOrElse { error ->
            AppLog.w("${TAG}presentation construction failed (${error.message})")
            return false
        }
        if (!created.tryShow()) return false
        presentation = created
        windowRoute = "PRESENTATION"
        AppLog.i("${TAG}cluster window route=PRESENTATION display=${display.displayId}")
        return true
    }

    /** 副屏 SurfaceView 生命周期回调（主线程，overlay 与 Presentation 共用）。 */
    private fun onAltSurface(surface: Surface?) {
        val currentSink = sink ?: return
        if (surface != null) {
            altSurface = surface
            runCatching { currentSink.setSurface(STREAM_TYPE_ALT, surface) }
                .onFailure { AppLog.w("${TAG}setSurface(111) failed: ${it.message}") }
            watchdog?.onSurfaceReady()
            AppLog.i("${TAG}alt surface attached to decoder (111)")
        } else {
            altSurface?.let { old ->
                runCatching { currentSink.clearSurface(STREAM_TYPE_ALT, old) }
            }
            altSurface = null
        }
    }

    /**
     * 降级镜像：统一回主线程执行（此前 prepare 在重试线程直接调，窗口状态
     * 与主线程回调竞态）。守卫按会话世代判：同一会话只降级一次，上一轮的
     * FALLBACK 不许吞掉这一轮的降级；迟到降级（已被 stop/新会话超越）丢弃。
     */
    private fun failToMirror(reason: String, generation: Long) {
        handler.post {
            if (generation != sessionGeneration.get()) return@post
            if (fallbackGeneration == generation) return@post
            fallbackGeneration = generation
            handler.removeCallbacks(watchdogTick)
            watchdog = null
            closeWindow()
            state = State.FALLBACK
            statusText = "原生副屏失败，已降级为主屏镜像（$reason）"
            AppLog.w("${TAG}falling back to mirror: $reason")
            val context = appContext ?: return@post
            ClusterProjectionController.startMirrorFallback(
                context, mainSurface, mainWidth, mainHeight,
            )
        }
    }

    private fun closeWindow() {
        val dyingPresentation = presentation
        val dyingOverlay = overlayWindow
        presentation = null
        overlayWindow = null
        windowRoute = "NONE"
        altSurface?.let { old ->
            sink?.let { runCatching { it.clearSurface(STREAM_TYPE_ALT, old) } }
        }
        altSurface = null
        dyingOverlay?.let { runCatching { it.dismiss() } }
        dyingPresentation?.let { runCatching { it.dismiss() } }
    }

    private fun stopInternal(keepStatus: Boolean, resetState: Boolean = false) {
        handler.removeCallbacks(watchdogTick)
        watchdog = null
        watchdogGeneration = -1L
        declaration = null
        closeWindow()
        ClusterProjectionController.stopMirrorFallback()
        sink = null
        mainSurface = null
        if (resetState) {
            // 新会话开始：FALLBACK 按会话重置，上一轮残留不许影响这一轮判定。
            state = State.OFF
            fallbackGeneration = -1L
        }
        if (!keepStatus) {
            state = State.OFF
            fallbackGeneration = -1L
            statusText = "未开启"
        }
        // 原生撤下后，若镜像开关开且还在投屏，通用镜像自动接上副屏。
        appContext?.let { ClusterProjectionController.onNativeAltStateChanged(it) }
    }

    /**
     * 主线程同步执行并等结果，2 秒超时返回 null。
     *
     * 超时即取消：迟到任务执行前先看取消标记与会话世代，任一失效就丢弃——
     * 此前迟到开窗会在降级镜像已启动后又开原生窗双抢副屏，迟到清理会清掉
     * 新会话的窗口。取消后调用方按失败处理（不宣告/降级镜像），不会双抢。
     */
    private fun runOnMainBlocking(generation: Long, block: () -> Boolean): Boolean? {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            return if (generation == sessionGeneration.get()) block() else null
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        var result = false
        handler.post {
            if (!cancelled.get() && generation == sessionGeneration.get()) {
                result = runCatching { block() }.getOrDefault(false)
            } else {
                AppLog.w("${TAG}dropping late main-thread task (cancelled or stale session)")
            }
            latch.countDown()
        }
        val done = runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)
        if (!done) {
            cancelled.set(true)
            return null
        }
        return result
    }

    private const val SETTINGS_PREFS = "settings"
    private const val WATCHDOG_POLL_MS = 250L
}

/**
 * 副屏内容：全屏黑底 SurfaceView，第二路解码器直接渲染。
 * Surface 固定为宣告分辨率，合成器负责缩放到副屏实际尺寸。
 * overlay 与 Presentation 两个载体共用这一份构造。
 */
private fun createAltSurfaceView(
    context: Context,
    surfaceWidth: Int,
    surfaceHeight: Int,
    onSurface: (Surface?) -> Unit,
): FrameLayout {
    val surfaceView = SurfaceView(context)
    surfaceView.holder.setFixedSize(surfaceWidth, surfaceHeight)
    surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = onSurface(holder.surface)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = onSurface(null)
    })
    return FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }
}

/** 副屏窗口的 Presentation 载体（overlay 不可用时的回退）。 */
@RequiresApi(Build.VERSION_CODES.JELLY_BEAN_MR1)
private class NativeClusterPresentation(
    context: Context,
    display: Display,
    private val surfaceWidth: Int,
    private val surfaceHeight: Int,
    private val onSurface: (Surface?) -> Unit,
) : Presentation(context, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(createAltSurfaceView(context, surfaceWidth, surfaceHeight, onSurface))
    }

    fun tryShow(): Boolean = runCatching {
        show()
        true
    }.getOrElse { error ->
        AppLog.w(
            "ClusterNative: presentation rejected on display ${display.displayId} " +
                "(${error.javaClass.simpleName}: ${error.message})"
        )
        false
    }

    override fun onStop() {
        onSurface(null)
        super.onStop()
    }
}

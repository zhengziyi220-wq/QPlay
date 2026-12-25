package com.andrerinas.openheadunit.cluster

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.andrerinas.openheadunit.utils.AppLog
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仪表镜像的帧源发现层（修复项 12）：监听投屏 Activity 的生命周期，
 * 把 CarLink（Icoca）/ HiCar / CarLife / CarPlay 投屏页上的主画面 SurfaceView
 * 喂给 [ClusterProjectionController]，离开投屏页时撤掉。
 *
 * 为什么走生命周期监听而不是改各投屏页：镜像开关以前是死开关，根因就是帧源入口
 * （`onSessionStarted/onProjectionViewAvailable`）零调用方；各投屏链路又分属不同模块，
 * 在 Cluster 包内自注册监听可以一次性接上全部四条链路，且不侵入投屏页本身。
 *
 * 注册入口 [ensureRegistered] 幂等，现有活调用方都会调到：
 * 设置页保存镜像开关（`ClusterProjectionController.refresh`）、CarPlay 会话启动
 * （`CarPlayClusterNativeController.prepare`）、AA 会话/降级镜像入口。
 * 进程冷启动后若用户从不进设置页、也不开 CarPlay、直接进 CarLink/HiCar，
 * 仍需协调者在 App 启动处补一行 `ClusterMirrorFrameSource.ensureRegistered(this)`
 * 才能覆盖——接口已备好，见交付报告。
 *
 * 采样本身不在这里：控制器拿到 SurfaceView 后用与 Web 显示相同的 PixelCopy 路
 * （[SurfaceViewGrabber]）采样，帧率/尺寸/黑屏降级都在控制器与策略层。
 */
object ClusterMirrorFrameSource {

    private const val TAG = "ClusterMirrorSource: "

    /** 投屏页 resume 后 SurfaceView 可能还没建好/尺寸为 0，轮询等它就绪的上限。 */
    private const val SCAN_INTERVAL_MS = 250L
    private const val SCAN_MAX_ATTEMPTS = 20

    private val registered = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())

    // 当前已上报给控制器的帧源（主线程读写）。
    private var reportedActivity = WeakReference<Activity>(null)
    private var reportedView: SurfaceView? = null
    private var scanRunnable: Runnable? = null

    /** 幂等注册生命周期监听；任意线程可调，重复调用为空操作。 */
    fun ensureRegistered(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        val application = context.applicationContext as? Application
        if (application == null) {
            registered.set(false)
            AppLog.w("${TAG}application context unavailable; mirror frame source not registered")
            return
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        AppLog.i("${TAG}activity watcher registered (CarLink/HiCar/CarLife/CarPlay)")
    }

    /** 是否已注册（诊断/状态文案用）。 */
    fun isRegistered(): Boolean = registered.get()

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            val kind = ClusterMirrorPolicy.kindOfActivity(activity.javaClass.name)
            if (kind == ClusterMirrorPolicy.SourceKind.UNKNOWN) return
            scanForSurface(activity, kind, attempt = 0)
        }

        override fun onActivityPaused(activity: Activity) {
            // 只在真正离开（finish）时立刻撤；普通 pause（权限弹窗、副屏窗口开出等）
            // 不撤，避免镜像窗口与投屏页互相触发 pause 造成开/关抖动。
            // 回桌面等场景随后必有 onActivityStopped，在那里撤。
            if (activity.isFinishing) reportLost(activity, "finishing")
        }

        override fun onActivityStopped(activity: Activity) {
            reportLost(activity, "stopped")
        }

        override fun onActivityDestroyed(activity: Activity) {
            reportLost(activity, "destroyed")
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    /**
     * 在投屏页的 decorView 里找面积最大的可见 SurfaceView（主画面），
     * 等它的 Surface 有效且尺寸非零再上报；找不到就隔 [SCAN_INTERVAL_MS] 重扫，
     * 上限 [SCAN_MAX_ATTEMPTS] 次后如实留日志放弃（镜像状态会停在「等待投屏画面」）。
     */
    private fun scanForSurface(
        activity: Activity,
        kind: ClusterMirrorPolicy.SourceKind,
        attempt: Int,
    ) {
        cancelScan()
        val runnable = Runnable {
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            val candidate = largestSurfaceView(activity.window?.decorView)
            val surface = candidate?.holder?.surface
            val frame = candidate?.holder?.surfaceFrame
            val ready = candidate != null && surface != null && surface.isValid &&
                frame != null && frame.width() > 0 && frame.height() > 0
            if (candidate != null && ready) {
                if (reportedView !== candidate || reportedActivity.get() !== activity) {
                    reportedActivity = WeakReference(activity)
                    reportedView = candidate
                    AppLog.i(
                        "${TAG}${kind.label} projection surface found " +
                            "${frame?.width()}x${frame?.height()} in ${activity.javaClass.simpleName}"
                    )
                    ClusterProjectionController.onMirrorSourceAvailable(activity, kind, candidate)
                }
                return@Runnable
            }
            if (attempt + 1 >= SCAN_MAX_ATTEMPTS) {
                AppLog.w(
                    "${TAG}no usable SurfaceView in ${activity.javaClass.simpleName} " +
                        "after $SCAN_MAX_ATTEMPTS scans; mirror has no frame source"
                )
                return@Runnable
            }
            scanForSurface(activity, kind, attempt + 1)
        }
        scanRunnable = runnable
        if (attempt == 0) {
            handler.post(runnable)
        } else {
            handler.postDelayed(runnable, SCAN_INTERVAL_MS)
        }
    }

    private fun cancelScan() {
        scanRunnable?.let { handler.removeCallbacks(it) }
        scanRunnable = null
    }

    private fun reportLost(activity: Activity, reason: String) {
        if (reportedActivity.get() !== activity) return
        cancelScan()
        val view = reportedView
        reportedActivity = WeakReference(null)
        reportedView = null
        AppLog.i("${TAG}projection activity ${activity.javaClass.simpleName} $reason; source lost")
        if (view != null) ClusterProjectionController.onMirrorSourceLost(view)
    }

    /** 递归找可见 SurfaceView 中面积最大者（主画面通常全屏，缩略/占位小图不会胜出）。 */
    private fun largestSurfaceView(root: View?): SurfaceView? {
        if (root == null || root.visibility != View.VISIBLE) return null
        var best: SurfaceView? = null
        var bestArea = 0L
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view is SurfaceView) {
                val area = view.width.toLong() * view.height.toLong()
                if (area > bestArea) {
                    bestArea = area
                    best = view
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(root)
        return best
    }
}

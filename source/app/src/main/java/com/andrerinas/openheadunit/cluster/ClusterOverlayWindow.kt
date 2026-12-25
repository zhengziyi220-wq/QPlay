package com.andrerinas.openheadunit.cluster

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.AppPermissions

/**
 * 仪表副屏的 overlay 悬浮窗载体（H5 包的呈现方式）：在目标 display 的
 * `createDisplayContext` 上用 `TYPE_APPLICATION_OVERLAY` 全屏 addView。
 *
 * 这是原生仪表流与镜像投屏共同的第一选择（有悬浮窗权限时）；无权限或
 * addView 被拒时 [tryShow] 返回 false，调用方回退 Presentation / 副屏 Activity。
 * overlay 能落在非 presentation 类别的屏上，这是它排在 Presentation 前面的原因。
 *
 * 落错屏防护：个别 ROM 会把 overlay 静默放到主屏——原生流的黑底窗口盖住主屏
 * 是事故，所以 addView 后立即 + post 一次核对 `view.display`，确认落在别的屏
 * 就撤窗并回调 [onMisplaced] 让调用方走回退路线（调用方应记住该屏别再试 overlay）。
 *
 * 全部方法主线程调用。
 */
class ClusterOverlayWindow(
    private val context: Context,
    private val display: Display,
    private val onMisplaced: () -> Unit,
    createContent: (Context) -> View,
) {

    /** 内容 View，用目标 display 的 context 创建（密度/尺寸按副屏算）。 */
    val contentView: View = createContent(displayContextOrSelf())

    private var windowManager: WindowManager? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    /**
     * 尝试把窗口挂到副屏。无悬浮窗权限、系统太旧、addView 被拒都返回 false，
     * 调用方据此回退；不抛异常。
     */
    fun tryShow(): Boolean {
        if (isShowing) return true
        if (!canUse(context)) {
            AppLog.i(
                "Cluster overlay: no overlay permission (or API < 17); " +
                    "falling back for display ${display.displayId}"
            )
            return false
        }
        val displayContext = displayContextOrSelf()
        val manager = displayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (manager == null) {
            AppLog.w("Cluster overlay: no WindowManager for display ${display.displayId}")
            return false
        }
        val (width, height) = ClusterDisplayLocator.sizeOf(display)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val params = WindowManager.LayoutParams(
            if (width > 0) width else WindowManager.LayoutParams.MATCH_PARENT,
            if (height > 0) height else WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        val added = runCatching {
            manager.addView(contentView, params)
            true
        }.getOrElse { error ->
            AppLog.w(
                "Cluster overlay: addView rejected on display ${display.displayId} " +
                    "(${error.javaClass.simpleName}: ${error.message}); falling back"
            )
            false
        }
        if (!added) return false
        windowManager = manager
        isShowing = true
        AppLog.i(
            "Cluster overlay: up on display ${display.displayId}:${display.name} ${width}x$height"
        )
        if (landedOnWrongDisplay()) {
            dismiss()
            return false
        }
        // attach 是异步的，post 后再核对一次；那时确认落错屏就撤窗通知调用方回退。
        contentView.post {
            if (isShowing && landedOnWrongDisplay()) {
                AppLog.w(
                    "Cluster overlay: landed on display ${contentView.display?.displayId} " +
                        "instead of ${display.displayId}; removing and falling back"
                )
                dismiss()
                onMisplaced()
            }
        }
        return true
    }

    /** 撤窗；重复调用无害。 */
    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        val manager = windowManager
        windowManager = null
        manager?.let { runCatching { it.removeView(contentView) } }
    }

    /** 已 attach 且不在目标屏上才算落错；尚未 attach（display 为 null）不下结论。 */
    private fun landedOnWrongDisplay(): Boolean {
        val landed = contentView.display ?: return false
        return landed.displayId != display.displayId
    }

    private fun displayContextOrSelf(): Context =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            runCatching { context.createDisplayContext(display) }.getOrDefault(context)
        } else {
            context
        }

    companion object {
        /** overlay 路线是否可用：API 17+ 且悬浮窗权限已授（低版本为安装期权限）。 */
        fun canUse(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 &&
                AppPermissions.isOverlayGranted(context)
    }
}

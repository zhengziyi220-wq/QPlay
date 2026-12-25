package com.andrerinas.openheadunit.cluster

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.view.IProjectionView

/**
 * Produces the frames the cluster mirror draws.
 *
 * Android Auto hands a head unit exactly **one** video stream, so there is nothing to decode a second
 * time: the cluster copy is sampled from the view that is already showing that stream. The two
 * backends need different mechanisms, and this is the whole reason the grabber is an abstraction.
 *
 * `grab()` is asynchronous. It hands back the [Bitmap] the caller may draw, or null when no frame was
 * available (surface not up yet, projection gone, a device that refuses the copy). Callers must not
 * reuse a returned bitmap for anything else.
 */
sealed class ClusterFrameGrabber {

    /** Short backend name for logs. */
    abstract val label: String

    /** Width in pixels of the bitmaps [grab] returns, or 0 before the first successful grab. */
    abstract val frameWidth: Int

    /** Height in pixels of the bitmaps [grab] returns, or 0 before the first successful grab. */
    abstract val frameHeight: Int

    abstract fun grab(onDone: (Bitmap?) -> Unit)

    open fun release() {}

    /**
     * 放弃缩放采样、改回源尺寸原样采样。缩放采样在个别固件上可能被拒或采出黑屏，
     * 控制器发现连续失败/黑帧时调一次；返回 true 表示确实从缩放切到了原尺寸
     * （本来就是原尺寸时返回 false，控制器据此不再重试）。
     */
    open fun forceExactSize(): Boolean = false

    companion object {
        /**
         * Builds the grabber for a projection backend, or null when the backend cannot be sampled.
         *
         * Null is a legitimate outcome (e.g. SurfaceView below API 24, where `PixelCopy` does not
         * exist); the controller then reports the feature as unsupported instead of failing.
         */
        fun forView(
            view: IProjectionView,
            viewportWidth: Int = 0,
            viewportHeight: Int = 0,
        ): ClusterFrameGrabber? = when {
            view is TextureView -> TextureViewGrabber(view, viewportWidth, viewportHeight)
            view is SurfaceView && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ->
                SurfaceViewGrabber(view, viewportWidth, viewportHeight)
            else -> null
        }
    }
}

/**
 * `TextureView` keeps the last frame in its `SurfaceTexture`, so it can hand it back directly.
 *
 * This allocates one bitmap per grab, and that is deliberate: `getBitmap` has no into-bitmap form,
 * and reusing a single bitmap here would let the compositor read a frame while the next one is
 * being sampled. The size is the view's own, which on a DiAuto projection view is the negotiated
 * video size, so the allocation is bounded by what is already on screen.
 */
class TextureViewGrabber(
    private val view: TextureView,
    private val viewportWidth: Int = 0,
    private val viewportHeight: Int = 0,
) : ClusterFrameGrabber() {

    override val label: String = "texture"

    override val frameWidth: Int get() = view.width

    override val frameHeight: Int get() = view.height

    override fun grab(onDone: (Bitmap?) -> Unit) {
        // 按副屏视口/1920x720 上限缩放采样（见 ClusterMirrorPolicy.captureSize），
        // 源画面比副屏大时少拷一截；不放大。
        val (width, height) = ClusterMirrorPolicy.captureSize(
            view.width, view.height, viewportWidth, viewportHeight,
        )
        if (width <= 0 || height <= 0 || !view.isAvailable) {
            onDone(null)
            return
        }
        // getBitmap can throw if the texture is torn down between the check above and the call.
        val bitmap = runCatching { view.getBitmap(width, height) }.getOrElse { error ->
            AppLog.w("Cluster: TextureView.getBitmap failed (${error.message})")
            null
        }
        onDone(bitmap)
    }
}

/**
 * `SurfaceView` (and `GLSurfaceView`, which extends it) exposes no frame getter, so the picture is
 * copied out with `PixelCopy` — the same sampling route Web 显示 uses on the main surface
 * (`WebDisplayController`), here pointed at the CarLink/HiCar/CarLife/CarPlay projection view.
 *
 * The destination bitmap is sized by [ClusterMirrorPolicy.captureSize]: the source picture scaled
 * into the cluster viewport (capped at 1920x720), never upscaled. Some firmwares reject a
 * scaled `PixelCopy` or hand back black frames; the first failure (or the controller's
 * [forceExactSize] after a black streak) switches this grabber to exact source size for the
 * rest of the session and logs it, rather than mirroring black forever.
 *
 * Two bitmaps are kept and alternated: a frame being written is never the one the view is
 * currently drawing, which is what stops tearing without a per-frame allocation.
 */
class SurfaceViewGrabber(
    private val view: SurfaceView,
    private val viewportWidth: Int = 0,
    private val viewportHeight: Int = 0,
) : ClusterFrameGrabber() {

    override val label: String = "pixelcopy"

    private val handler = Handler(Looper.getMainLooper())
    private var slots = arrayOfNulls<Bitmap>(SLOT_COUNT)
    private var nextSlot = 0
    private var width = 0
    private var height = 0
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var exactSizeOnly = false
    private var scaledFailureLogged = false

    override val frameWidth: Int get() = width

    override val frameHeight: Int get() = height

    override fun forceExactSize(): Boolean {
        if (exactSizeOnly || (width == sourceWidth && height == sourceHeight)) return false
        exactSizeOnly = true
        slots = arrayOfNulls(SLOT_COUNT)
        nextSlot = 0
        AppLog.w(
            "Cluster: scaled PixelCopy ${width}x$height from ${sourceWidth}x$sourceHeight " +
                "looks unusable; retrying at exact source size"
        )
        return true
    }

    override fun grab(onDone: (Bitmap?) -> Unit) {
        val holder = view.holder
        val surface = holder?.surface
        if (surface == null || !surface.isValid) {
            onDone(null)
            return
        }
        val frame = holder.surfaceFrame
        val frameWidth = frame.width()
        val frameHeight = frame.height()
        if (frameWidth <= 0 || frameHeight <= 0) {
            onDone(null)
            return
        }
        sourceWidth = frameWidth
        sourceHeight = frameHeight
        val (captureWidth, captureHeight) = if (exactSizeOnly) {
            frameWidth to frameHeight
        } else {
            ClusterMirrorPolicy.captureSize(frameWidth, frameHeight, viewportWidth, viewportHeight)
        }
        if (captureWidth <= 0 || captureHeight <= 0) {
            onDone(null)
            return
        }
        if (captureWidth != width || captureHeight != height) {
            // The negotiated video size (or the capture size) changed; old bitmaps are stale.
            width = captureWidth
            height = captureHeight
            slots = arrayOfNulls(SLOT_COUNT)
            nextSlot = 0
        }
        val slot = nextSlot
        nextSlot = (nextSlot + 1) % SLOT_COUNT
        val target = slots[slot] ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            slots[slot] = it
        }
        val scaled = width != frameWidth || height != frameHeight
        val request = runCatching {
            PixelCopy.request(view, target, { result ->
                if (result == PixelCopy.SUCCESS) {
                    onDone(target)
                } else {
                    AppLog.w("Cluster: PixelCopy returned $result (scaled=$scaled ${width}x$height)")
                    if (scaled) forceExactSize()
                    onDone(null)
                }
            }, handler)
        }
        request.onFailure { error ->
            if (!scaledFailureLogged) {
                scaledFailureLogged = true
                AppLog.w("Cluster: PixelCopy request rejected (${error.message}) scaled=$scaled")
            }
            if (scaled) forceExactSize()
            onDone(null)
        }
    }

    override fun release() {
        slots.fill(null)
        width = 0
        height = 0
    }

    private companion object {
        const val SLOT_COUNT = 2
    }
}

/**
 * Samples a bare decoder [android.view.Surface] (no view) with `PixelCopy` — the CarPlay
 * native-cluster fallback path, where the main picture lives on the projection activity's
 * SurfaceView but only its Surface reaches the runtime. API 24+ (`PixelCopy` on a Surface);
 * below that the caller must not construct this.
 */
class SurfaceGrabber(
    private val surface: android.view.Surface,
    private val surfaceWidth: Int,
    private val surfaceHeight: Int,
    private val viewportWidth: Int = 0,
    private val viewportHeight: Int = 0,
) : ClusterFrameGrabber() {

    override val label: String = "pixelcopy-surface"
    override val frameWidth: Int get() = captureWidth
    override val frameHeight: Int get() = captureHeight

    private val handler = Handler(Looper.getMainLooper())
    private var slots = arrayOfNulls<Bitmap>(SLOT_COUNT)
    private var nextSlot = 0
    private var exactSizeOnly = false
    private var captureWidth = 0
    private var captureHeight = 0

    override fun forceExactSize(): Boolean {
        if (exactSizeOnly || (captureWidth == surfaceWidth && captureHeight == surfaceHeight)) {
            return false
        }
        exactSizeOnly = true
        slots = arrayOfNulls(SLOT_COUNT)
        nextSlot = 0
        AppLog.w(
            "Cluster: scaled PixelCopy(surface) ${captureWidth}x$captureHeight from " +
                "${surfaceWidth}x$surfaceHeight looks unusable; retrying at exact source size"
        )
        return true
    }

    override fun grab(onDone: (Bitmap?) -> Unit) {
        if (!surface.isValid || surfaceWidth <= 0 || surfaceHeight <= 0) {
            onDone(null)
            return
        }
        val (width, height) = if (exactSizeOnly) {
            surfaceWidth to surfaceHeight
        } else {
            ClusterMirrorPolicy.captureSize(surfaceWidth, surfaceHeight, viewportWidth, viewportHeight)
        }
        if (width <= 0 || height <= 0) {
            onDone(null)
            return
        }
        if (width != captureWidth || height != captureHeight) {
            captureWidth = width
            captureHeight = height
            slots = arrayOfNulls(SLOT_COUNT)
            nextSlot = 0
        }
        val slot = nextSlot
        nextSlot = (nextSlot + 1) % SLOT_COUNT
        val target = slots[slot] ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .also { slots[slot] = it }
        val scaled = width != surfaceWidth || height != surfaceHeight
        runCatching {
            PixelCopy.request(surface, target, { result ->
                if (result == PixelCopy.SUCCESS) {
                    onDone(target)
                } else {
                    AppLog.w(
                        "Cluster: PixelCopy(surface) returned $result " +
                            "(scaled=$scaled ${width}x$height)"
                    )
                    if (scaled) forceExactSize()
                    onDone(null)
                }
            }, handler)
        }.onFailure { error ->
            AppLog.w("Cluster: PixelCopy(surface) rejected (${error.message}) scaled=$scaled")
            if (scaled) forceExactSize()
            onDone(null)
        }
    }

    override fun release() {
        slots.fill(null)
    }

    private companion object {
        const val SLOT_COUNT = 2
    }
}

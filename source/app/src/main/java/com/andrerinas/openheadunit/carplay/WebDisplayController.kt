package com.andrerinas.openheadunit.carplay

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import com.shilapi.xcertplay.web.ImageEncodingOptions
import com.shilapi.xcertplay.web.ImageFormat
import com.shilapi.xcertplay.web.ImageFrameEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网 Web 显示接线：PixelCopy 采样 CarPlay 主屏 Surface → 已有
 * `com.shilapi.xcertplay.web.ImageFrameEncoder` 编 JPEG → [WebDisplayServer] MJPEG。
 *
 * 为什么不用同包的 `OffscreenVideoOutput`：它要独占解码器 Surface，而主屏解码
 * Surface 只有一个，抢过来主屏就黑了。PixelCopy 采样不抢 Surface，代价是
 * API 24+ 且每帧一次拷贝 —— 所以默认关、默认 15fps、无浏览器连接时不采样。
 *
 * 设置键（与 Settings 同一 "settings" prefs，UI 由协调者接）：
 *  - [KEY_ENABLED] Boolean 默认 false。文案：「局域网 Web 显示」/
 *    「同一局域网/车机热点下的浏览器可看主屏画面（明文 HTTP + token），勿在公共网络开启」
 *  - [KEY_PORT] Int 默认 [DEFAULT_PORT]（1024..65535）。文案：「Web 显示端口」
 *  - [KEY_TOKEN] String 默认 "" = 每次启动随机生成（见 [statusText]）。文案：「Web 显示 token（留空自动生成）」
 *  - [KEY_FPS] Int 默认 [DEFAULT_FPS]（1..30）。文案：「Web 显示帧率」
 *  - [KEY_QUALITY] Int 默认 75（1..100）。文案：「Web 显示画质」
 */
object WebDisplayController {

    const val KEY_ENABLED = "carplay-web-display-enabled"
    const val KEY_PORT = "carplay-web-display-port"
    const val KEY_TOKEN = "carplay-web-display-token"
    const val KEY_FPS = "carplay-web-display-fps"
    const val KEY_QUALITY = "carplay-web-display-quality"

    const val DEFAULT_PORT = 18080
    const val DEFAULT_FPS = 15
    const val DEFAULT_QUALITY = 75
    private const val MAX_CAPTURE_WIDTH = 1600
    private const val ADDRESS_REFRESH_INTERVAL_MS = 2_000L

    /** 主屏帧源快照（Runtime 提供，attachSurface 后自动更新）。 */
    data class FrameSource(val surface: Surface?, val width: Int, val height: Int)

    @Volatile
    var statusText: String = "未开启"
        private set

    @Volatile
    var running: Boolean = false
        private set

    /**
     * 当前可用的完整访问地址（含 token），未运行为 null。
     * 设置页「Web 显示地址」行显示并点按复制它 —— 这是 token 的唯一 UI 出口，
     * 不再只进日志（日志里已不写 token，见 prepare）。
     */
    @Volatile
    var accessUrl: String? = null
        private set

    // 当前服务参数（地址刷新用）：IP 会随热点/WiFi 变化，prepare 时算一次
    // 的地址很快过期（尤其启动时热点还没起、只能显示占位），必须周期刷新。
    @Volatile
    private var currentPort: Int = DEFAULT_PORT
    @Volatile
    private var currentToken: String? = null
    @Volatile
    private var currentHost: String? = null

    private var server: WebDisplayServer? = null
    private var captureThread: Thread? = null
    private val capturing = AtomicBoolean(false)
    private var copyThread: HandlerThread? = null
    private var copyHandler: Handler? = null

    /**
     * CarPlay 会话启动时调用（默认关则什么都不做）。
     * @param frameSource 每次采样时取最新主屏 Surface/尺寸。
     */
    fun prepare(context: Context, frameSource: () -> FrameSource) {
        stop()
        val prefs = runCatching {
            context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        if (!prefs.getBoolean(KEY_ENABLED, false)) {
            statusText = "未开启"
            accessUrl = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            statusText = "系统版本过低（需 Android 7+），Web 显示不可用"
            AppLog.w("WebDisplay: unavailable below API 24 (PixelCopy on Surface)")
            return
        }
        val port = sanitizePort(prefs.getInt(KEY_PORT, DEFAULT_PORT))
        val fps = sanitizeFps(prefs.getInt(KEY_FPS, DEFAULT_FPS))
        val quality = prefs.getInt(KEY_QUALITY, DEFAULT_QUALITY).coerceIn(1, 100)
        val configuredToken = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        val token = configuredToken.ifEmpty { generateToken() }

        val created = WebDisplayServer(port, token) { message -> AppLog.i(message) }
        try {
            created.start()
        } catch (e: Exception) {
            statusText = "Web 显示启动失败：端口 $port 被占用或不可用（${e.message}）"
            AppLog.w("WebDisplay: bind $port failed (${e.message})")
            return
        }
        server = created
        running = true
        currentPort = port
        currentToken = token
        currentHost = null
        refreshAccessUrl()
        // token 只出现在本机 UI（设置页地址行 / statusText），绝不进日志：
        // 日志会被分享给开发者，含 token 的 URL 等于把画面访问权一起发出去。
        AppLog.i("WebDisplay: listening port=$port fps=$fps quality=$quality (address in settings)")

        copyThread = HandlerThread("qplay-web-pixelcopy").apply { start() }
        copyHandler = Handler(copyThread!!.looper)
        capturing.set(true)
        captureThread = Thread({ captureLoop(created, frameSource, fps, quality) }, "qplay-web-capture")
            .apply { isDaemon = true; start() }
    }

    fun stop() {
        capturing.set(false)
        captureThread?.interrupt()
        captureThread = null
        server?.close()
        server = null
        copyThread?.quitSafely()
        copyThread = null
        copyHandler = null
        if (running) AppLog.i("WebDisplay: stopped")
        running = false
        accessUrl = null
        currentToken = null
        currentHost = null
        statusText = "未开启"
    }

    /**
     * 按当前局域网 IP 重算访问地址（IP 变了才更新 [accessUrl]/[statusText]）。
     * 挑不到 IP 时显示占位而不是留着已失效的旧 IP。未运行时返回 null。
     * 日志不写 IP/token（地址只进本机 UI，见 prepare）。
     */
    fun refreshAccessUrl(): String? {
        val token = currentToken ?: return null
        if (!running) return null
        val host = lanHost()
        if (host == currentHost && accessUrl != null) return accessUrl
        currentHost = host
        val url = WebDisplayServer.accessUrl(host ?: "<车机局域网IP>", currentPort, token)
        accessUrl = url
        statusText = "浏览器打开 $url（明文 HTTP，仅限车机热点/局域网，勿在公共网络开启）"
        AppLog.i("WebDisplay: access address refreshed (host ${if (host == null) "unavailable" else "updated"})")
        return url
    }

    private fun captureLoop(
        server: WebDisplayServer,
        frameSource: () -> FrameSource,
        fps: Int,
        quality: Int,
    ) {
        val encoder = ImageFrameEncoder()
        val intervalMs = (1000L / fps).coerceAtLeast(33L)
        var lastAddressRefreshAt = System.currentTimeMillis()
        var bitmap: Bitmap? = null
        var bitmapWidth = 0
        var bitmapHeight = 0
        while (capturing.get()) {
            val startedAt = System.currentTimeMillis()
            // 地址 IP 刷新：热点/WiFi 切换后旧 IP 失效，设置页地址必须跟上。
            // 采样线程周期重算（无连接时也在跑），不依赖设置页打开时机。
            if (startedAt - lastAddressRefreshAt >= ADDRESS_REFRESH_INTERVAL_MS) {
                lastAddressRefreshAt = startedAt
                refreshAccessUrl()
            }
            try {
                // 没人看就不采样：PixelCopy + JPEG 编码在老车机上不便宜。
                if (server.clientCount > 0) {
                    val source = frameSource()
                    val surface = source.surface
                    if (surface != null && surface.isValid && source.width > 0 && source.height > 0) {
                        if (bitmap == null || bitmapWidth != source.width || bitmapHeight != source.height) {
                            bitmap?.recycle()
                            bitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                            bitmapWidth = source.width
                            bitmapHeight = source.height
                        }
                        val target = bitmap!!
                        val outcome = pixelCopy(surface, target)
                        if (outcome == CopyOutcome.ABANDONED) {
                            // 回调迟到仍会写这块 bitmap：丢弃引用、所有权转给
                            // 回调回收（PixelCopyGate），下一帧另分配，绝不复用。
                            bitmap = null
                            bitmapWidth = 0
                            bitmapHeight = 0
                        } else if (outcome == CopyOutcome.SUCCESS) {
                            val toEncode = scaleDownIfNeeded(target)
                            val (jpeg, _) = encoder.encode(
                                ImageEncodingOptions(ImageFormat.JPEG, quality)
                            ) { format, q, output -> toEncode.compress(format.compression, q, output) }
                            if (toEncode !== target) toEncode.recycle()
                            server.publish(jpeg)
                        }
                    }
                }
            } catch (e: Exception) {
                if (capturing.get()) AppLog.w("WebDisplay: capture failed (${e.message})")
            }
            val elapsed = System.currentTimeMillis() - startedAt
            try {
                Thread.sleep((intervalMs - elapsed).coerceAtLeast(5L))
            } catch (_: InterruptedException) {
                return
            }
        }
        bitmap?.recycle()
    }

    private enum class CopyOutcome { SUCCESS, FAILED, ABANDONED }

    private fun pixelCopy(surface: Surface, target: Bitmap): CopyOutcome {
        val handler = copyHandler ?: return CopyOutcome.FAILED
        val latch = CountDownLatch(1)
        val gate = PixelCopyGate()
        // 可见性由 latch / gate 的同步保证（success 写在 complete() 之前）。
        var success = false
        return try {
            PixelCopy.request(surface, target, { result ->
                success = result == PixelCopy.SUCCESS
                if (gate.complete() == PixelCopyGate.Decision.RECYCLE_NOW) {
                    // 等待方已超时放弃：这块 bitmap 归回调回收。
                    runCatching { target.recycle() }
                }
                latch.countDown()
            }, handler)
            val finished = try {
                latch.await(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (finished) {
                if (success) CopyOutcome.SUCCESS else CopyOutcome.FAILED
            } else if (gate.abandon() == PixelCopyGate.Decision.TRANSFERRED) {
                CopyOutcome.ABANDONED
            } else {
                // 回调恰在超时瞬间完成：结果有效，bitmap 仍归调用方。
                if (success) CopyOutcome.SUCCESS else CopyOutcome.FAILED
            }
        } catch (e: Exception) {
            AppLog.w("WebDisplay: PixelCopy rejected (${e.message})")
            // request 本身抛错时回调不会来，bitmap 仍归调用方复用。
            CopyOutcome.FAILED
        }
    }

    /** 本机局域网 IPv4（车机热点/局域网），挑不到返回 null 显示占位。 */
    private fun lanHost(): String? = runCatching {
        val candidates = mutableListOf<String>()
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (address in iface.inetAddresses) {
                if (address is java.net.Inet4Address && !address.isLoopbackAddress) {
                    address.hostAddress?.let { candidates.add(it) }
                }
            }
        }
        WebDisplayServer.pickLanHost(candidates)
    }.getOrNull()

    private fun scaleDownIfNeeded(source: Bitmap): Bitmap {
        if (source.width <= MAX_CAPTURE_WIDTH) return source
        val height = (source.height.toLong() * MAX_CAPTURE_WIDTH / source.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, MAX_CAPTURE_WIDTH, height, true)
    }

    fun sanitizePort(value: Int): Int = WebDisplayServer.sanitizePort(value)

    fun sanitizeFps(value: Int): Int = WebDisplayServer.sanitizeFps(value)

    fun generateToken(): String = WebDisplayServer.generateToken()
}

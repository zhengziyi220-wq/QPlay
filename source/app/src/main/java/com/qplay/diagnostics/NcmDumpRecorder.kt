package com.qplay.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class NcmDumpDirection { TX, RX }

/** 抓帧开关判定（纯函数）：手动开关或 10 分钟诊断会话任一打开就抓。 */
object NcmDumpPolicy {
    fun shouldCapture(dumpEnabled: Boolean, diagnosticSessionActive: Boolean): Boolean =
        dumpEnabled || diagnosticSessionActive

    fun fileName(timestampMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
        return "ncm_dump_$stamp.pcapng"
    }
}

/**
 * pcapng 编码（纯函数，可单测）：两个接口（0=TX 车机→手机，1=RX 手机→车机），
 * linktype=Ethernet，时间戳微秒。Wireshark 直接打开，方向靠接口名区分。
 * 只写本地文件，不上传、不回发手机。
 */
object PcapNgEncoder {
    const val INTERFACE_TX = 0
    const val INTERFACE_RX = 1
    const val SNAPLEN = 4096

    fun sectionHeader(): ByteArray {
        // SHB: type, length, byte-order magic, major, minor, section length(-1), end-of-options, length
        val body = ByteBufferLE(28)
        body.u32(0x1A2B3C4D)
        body.u16(1)
        body.u16(0)
        body.u64(-1L)
        body.u16(0)
        body.u16(0)
        return block(0x0A0D0D0A, body.bytes())
    }

    fun interfaceDescription(name: String): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val body = ByteBufferLE(8 + optionSize(nameBytes.size) + optionSize(1) + 4)
        body.u16(1) // LINKTYPE_ETHERNET
        body.u16(0) // reserved
        body.u32(SNAPLEN.toLong())
        body.option(2, nameBytes) // if_name
        body.option(9, byteArrayOf(6)) // if_tsresol = 10^-6 s
        body.u16(0)
        body.u16(0)
        return block(1, body.bytes())
    }

    fun enhancedPacket(
        interfaceId: Int,
        timestampMicros: Long,
        frame: ByteArray,
        originalLength: Int = frame.size,
    ): ByteArray {
        val captured = minOf(frame.size, SNAPLEN)
        val padded = (captured + 3) and 3.inv()
        val body = ByteBufferLE(20 + padded + 4)
        body.u32(interfaceId.toLong())
        body.u32(timestampMicros ushr 32)
        body.u32(timestampMicros and 0xFFFF_FFFFL)
        body.u32(captured.toLong())
        body.u32(originalLength.toLong())
        body.raw(frame, captured)
        repeat(padded - captured) { body.u8(0) }
        body.u16(0)
        body.u16(0)
        return block(6, body.bytes())
    }

    /** 文件头（SHB + 两个 IDB），新抓帧文件先写这个。 */
    fun fileHeader(): ByteArray =
        sectionHeader() + interfaceDescription("ncm-tx") + interfaceDescription("ncm-rx")

    private fun optionSize(valueLength: Int): Int = 4 + ((valueLength + 3) and 3.inv())

    private fun block(type: Int, body: ByteArray): ByteArray {
        val total = 12 + body.size
        val out = ByteBufferLE(total)
        out.u32(type.toLong() and 0xFFFF_FFFFL)
        out.u32(total.toLong())
        out.raw(body, body.size)
        out.u32(total.toLong())
        return out.bytes()
    }

    private class ByteBufferLE(capacity: Int) {
        private val buffer = ByteArray(capacity)
        private var pos = 0

        fun u8(value: Int) {
            buffer[pos++] = value.toByte()
        }

        fun u16(value: Int) {
            buffer[pos++] = value.toByte()
            buffer[pos++] = (value ushr 8).toByte()
        }

        fun u32(value: Long) {
            for (shift in 0..24 step 8) buffer[pos++] = (value ushr shift).toByte()
        }

        fun u64(value: Long) {
            for (shift in 0..56 step 8) buffer[pos++] = (value ushr shift).toByte()
        }

        fun raw(source: ByteArray, length: Int) {
            source.copyInto(buffer, pos, 0, length)
            pos += length
        }

        fun option(code: Int, value: ByteArray) {
            u16(code)
            u16(value.size)
            raw(value, value.size)
            repeat(((value.size + 3) and 3.inv()) - value.size) { u8(0) }
        }

        fun bytes(): ByteArray = buffer.copyOf(pos)
    }
}

/**
 * 有线 NCM 帧抓取器（单例，挂在 NcmUsbBridge 的收/发点上，TUN 与 lwIP 两条路都覆盖）。
 *
 * - 默认关；[ModuleCPreferences.ncmDumpEnabled] 或 10 分钟诊断会话打开时才抓。
 * - 抓帧线程只做「拷贝 + 入有界队列」，写盘在独立低优先级线程，绝不阻塞 NCM 收发；
 *   队列满丢帧并计数（[LogDropCounters.ncmDumpDroppedFrames]）。
 * - 单文件上限 [ModuleCPreferences.ncmDumpMaxMb]，写满停写并标记 truncated，
 *   不覆盖轮转（保留连接开头握手段，那段最有诊断价值）；关掉再打开才开新文件。
 * - 导出路径：`getExternalFilesDir(null)/diagnostics/ncm_dump_*.pcapng`
 *   （免权限、USB/文件管理器可见），外部目录不可用时回落 `filesDir/diagnostics/`。
 * - 只落本地文件：不上传、不向手机发任何数据。
 */
object NcmDumpRecorder {

    private const val TAG = "NcmDump"
    private const val QUEUE_CAPACITY = 512
    private const val DIR_NAME = "diagnostics"

    private data class QueuedFrame(
        val direction: NcmDumpDirection,
        val timestampMicros: Long,
        val frame: ByteArray,
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: ModuleCPreferences? = null
    @Volatile private var dumpEnabledCache = false

    private val queue = ArrayBlockingQueue<QueuedFrame>(QUEUE_CAPACITY)
    private val writerStarted = AtomicBoolean(false)
    private val captureRunActive = AtomicBoolean(false)
    private val capReached = AtomicBoolean(false)

    @Volatile private var currentFile: File? = null
    @Volatile private var lastFile: File? = null
    @Volatile private var truncated = false
    private val framesWritten = AtomicLong(0)
    private val bytesWritten = AtomicLong(0)

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ModuleCPreferences.KEY_NCM_DUMP_ENABLED) refreshEnabledCache()
        }

    /** 幂等初始化；AppLog.init / ModuleCDiagnostics.init 调用。 */
    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        if (appContext === app && prefs != null) {
            refreshEnabledCache()
            return
        }
        appContext = app
        val modulePrefs = ModuleCPreferences(app)
        prefs = modulePrefs
        app.getSharedPreferences(ModuleCPreferences.FILE, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
        refreshEnabledCache()
    }

    private fun refreshEnabledCache() {
        dumpEnabledCache = prefs?.ncmDumpEnabled ?: false
    }

    fun isCapturing(nowMs: Long = System.currentTimeMillis()): Boolean =
        NcmDumpPolicy.shouldCapture(dumpEnabledCache, DiagnosticSessionManager.isActive(nowMs))

    /**
     * NCM 收/发点调用。关闭时只做一次 volatile 读就返回，不拷贝、不分配。
     * [frame] 是完整以太帧；调用方之后可复用其缓冲区，这里入队前拷贝。
     */
    fun capture(direction: NcmDumpDirection, frame: ByteArray) {
        if (!isCapturing()) {
            captureRunActive.set(false)
            capReached.set(false)
            return
        }
        if (!captureRunActive.getAndSet(true)) {
            // 新一轮抓取：清掉上一轮的写满标记，writer 会开新文件。
            capReached.set(false)
            truncated = false
            framesWritten.set(0)
            bytesWritten.set(0)
        }
        if (capReached.get()) {
            LogDropCounters.ncmDumpDroppedFrames.incrementAndGet()
            return
        }
        ensureWriter()
        val copy = if (frame.size > PcapNgEncoder.SNAPLEN) {
            frame.copyOf(PcapNgEncoder.SNAPLEN)
        } else {
            frame.copyOf()
        }
        val queued = QueuedFrame(direction, System.currentTimeMillis() * 1000L, copy)
        if (!queue.offer(queued)) {
            LogDropCounters.ncmDumpDroppedFrames.incrementAndGet()
        }
    }

    fun currentDumpFile(): File? = currentFile
    fun lastDumpFile(): File? = lastFile ?: currentFile
    fun isTruncated(): Boolean = truncated
    fun framesWritten(): Long = framesWritten.get()
    fun bytesWritten(): Long = bytesWritten.get()

    /** 抓帧导出目录（不存在则创建）；给设置 UI 显示路径/分享文件用。 */
    fun exportDirectory(context: Context): File {
        val base = context.applicationContext.getExternalFilesDir(null)
            ?: context.applicationContext.filesDir
        return File(base, DIR_NAME).apply { mkdirs() }
    }

    fun summary(): String =
        "ncmDump capturing=${isCapturing()} file=${lastDumpFile()?.absolutePath ?: "none"} " +
            "frames=${framesWritten.get()} bytes=${bytesWritten.get()} truncated=$truncated " +
            "dropped=${LogDropCounters.ncmDumpDroppedFrames.get()}"

    private fun ensureWriter() {
        if (!writerStarted.compareAndSet(false, true)) return
        Thread({ writerLoop() }, "ncm-dump-writer").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun writerLoop() {
        var out: BufferedOutputStream? = null
        var maxBytes = 0L
        try {
            while (true) {
                val item = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (item == null) {
                    // 队列空且抓取已关：收尾关文件，下轮开新文件。
                    if (out != null && !isCapturing()) {
                        closeQuietly(out)
                        out = null
                        currentFile = null
                        capReached.set(false)
                    }
                    continue
                }
                if (capReached.get()) {
                    LogDropCounters.ncmDumpDroppedFrames.incrementAndGet()
                    continue
                }
                if (out == null) {
                    val context = appContext ?: continue
                    val dir = exportDirectory(context)
                    var file = File(dir, NcmDumpPolicy.fileName(System.currentTimeMillis()))
                    var suffix = 1
                    while (file.exists()) {
                        file = File(
                            dir,
                            NcmDumpPolicy.fileName(System.currentTimeMillis())
                                .removeSuffix(".pcapng") + "_$suffix.pcapng",
                        )
                        suffix++
                    }
                    out = BufferedOutputStream(FileOutputStream(file))
                    currentFile = file
                    lastFile = file
                    maxBytes = (prefs?.ncmDumpMaxMb
                        ?: ModuleCPreferences.DEFAULT_NCM_DUMP_MAX_MB).toLong() * 1024 * 1024
                    val header = PcapNgEncoder.fileHeader()
                    out.write(header)
                    bytesWritten.set(header.size.toLong())
                    Log.i(TAG, "ncm dump started file=${file.absolutePath} maxBytes=$maxBytes")
                }
                val block = PcapNgEncoder.enhancedPacket(
                    interfaceId = if (item.direction == NcmDumpDirection.TX) {
                        PcapNgEncoder.INTERFACE_TX
                    } else {
                        PcapNgEncoder.INTERFACE_RX
                    },
                    timestampMicros = item.timestampMicros,
                    frame = item.frame,
                )
                if (bytesWritten.get() + block.size > maxBytes) {
                    // 写满停写：保留开头，不覆盖；后续帧计数丢弃，关掉再开才新开文件。
                    truncated = true
                    capReached.set(true)
                    LogDropCounters.ncmDumpDroppedFrames.incrementAndGet()
                    closeQuietly(out)
                    out = null
                    currentFile = null
                    Log.w(TAG, "ncm dump reached cap maxBytes=$maxBytes, stopped (truncated)")
                    continue
                }
                out.write(block)
                bytesWritten.addAndGet(block.size.toLong())
                framesWritten.incrementAndGet()
                if (queue.isEmpty()) out.flush()
            }
        } catch (error: Exception) {
            Log.w(TAG, "ncm dump writer stopped: $error")
            closeQuietly(out)
            writerStarted.set(false)
            currentFile = null
        }
    }

    private fun closeQuietly(out: BufferedOutputStream?) {
        try {
            out?.flush()
            out?.close()
        } catch (_: Exception) {
            // 文件已尽力落盘；关失败不影响业务。
        }
    }
}

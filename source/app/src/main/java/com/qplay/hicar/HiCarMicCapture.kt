package com.qplay.hicar

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import io.github.gcbond.openhc.platform.media.PcmResampler
import java.io.Closeable

/**
 * HiCar 车机麦克风采集：AudioRecord 单声道 16 位，每 20ms 经 [Sink] 交出一块 [Format] 格式的
 * PCM（16 位小端交错）。设备开不了要的采样率时依次试 [CAPTURE_RATES]，重采样到要的
 * （[PcmResampler]）；要双声道时把单声道复制成两个声道。系统有回声消除/降噪就打开。
 *
 * 与 platform 的 MicCapture 的区别（为什么自带一份：MicCapture 不暴露 AudioRecord，
 * 设不了设备偏好、也做不了静默轮换，而这两件正是车机上「开得出来但采到静音」的解法）：
 * - 首选内置麦：开录前 `setPreferredDevice(TYPE_BUILTIN_MIC)`（安卓 6.0 起，仿 CarPlay），
 *   避免系统把采集路由到蓝牙耳机/没接的外部麦；无内置麦或 ROM 拒绝时静默跳过、照常录。
 * - 静默轮换：还没听到过任何声音时连续静默满 2 秒，轮换到下一个音源
 *   （VOICE_COMMUNICATION → MIC → VOICE_RECOGNITION → DEFAULT，见 [MicSourcePolicy]）
 *   并显式 `setPreferredDevice(null)` 解除偏好，让系统可路由到其它设备；
 *   听到真实声音后永久停用轮换。判定见 [MicSilenceDetector]。
 *
 * 线程：[start] 在调用线程上开 AudioRecord（要几十毫秒，别在协议线程上调），之后在自己的
 * 线程上阻塞读；[Sink] 和 [Listener] 都在采集线程上回调，交出的数组会复用，要留就复制。
 * [close] 可以在任意线程调用，等采集线程退出。要有录音权限（调用方先检查）。
 */
internal class HiCarMicCapture(
    context: Context,
    val format: Format,
    private val sink: Sink,
    private val listener: Listener = Listener { },
) : Closeable {

    private val app: Context = context.applicationContext ?: context

    /** 交出的格式：采样率和声道（16 位）。 */
    class Format(val sampleRate: Int, val channels: Int) {
        init {
            require(sampleRate in 8_000..48_000) { "麦克风采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        /** 20ms 一块的帧数和字节数。 */
        val chunkFrames: Int get() = sampleRate / CHUNKS_PER_SECOND
        val chunkBytes: Int get() = chunkFrames * channels * BYTES_PER_SAMPLE

        override fun toString() = "${sampleRate}Hz/${channels}声道/16位"
    }

    /** 一块 20ms 的 PCM：`data[0, length)`，数组会复用。 */
    fun interface Sink {
        fun onPcm(data: ByteArray, length: Int)
    }

    sealed class Event {
        class Opened(
            val source: String,
            val captureRate: Int,
            val bufferBytes: Int,
            val echoCanceler: Boolean?,
            val noiseSuppressor: Boolean?,
            /** 内置麦偏好设上了没有：null 表示没设（老系统/无内置麦/轮换后已解除）。 */
            val builtinMicPreferred: Boolean?,
        ) : Event() {
            override fun toString() = "麦克风开好：音源 $source，采 ${captureRate}Hz 单声道，缓冲 $bufferBytes 字节，" +
                "回声消除 ${effect(echoCanceler)}，降噪 ${effect(noiseSuppressor)}，" +
                "内置麦偏好 ${builtinMicPreferred?.let { if (it) "已设" else "被拒" } ?: "未设"}"
        }

        class OpenFailed(val reason: String) : Event() {
            override fun toString() = "麦克风开不了：$reason"
        }

        class ReadFailed(val code: Int) : Event() {
            override fun toString() = "读麦克风出错（$code）"
        }

        /** 静默自检触发轮换：从哪个音源换到哪个（解除内置麦偏好）。 */
        class Rotated(val from: String, val to: String, val rotation: Int) : Event() {
            override fun toString() =
                "麦克风连续静默 ${MicSilenceDetector.REQUIRED_SILENT_MS}ms（还没听到过声音），" +
                    "轮换音源 $from → $to 并解除内置麦偏好（第 $rotation 次）"
        }

        /** 静默自检想轮换但候选音源都试完了：保留当前录音继续（静默也比断流强），停用后续轮换。 */
        class RotationExhausted(val source: String) : Event() {
            override fun toString() = "麦克风静默轮换无可用音源，保留 $source 继续采，不再轮换"
        }

        /**
         * 轮换的新源开不出来：已停旧后恢复旧源。未达失败上限时候选未消耗、
         * 下次静默阈值重试同一候选；达上限（[exhausted]）放弃该候选，
         * 下次改试下一候选，避免永久失败的候选无限重试打断上行。
         */
        class RotationFailed(val from: String, val to: String, val exhausted: Boolean = false) : Event() {
            override fun toString() = if (exhausted) {
                "麦克风轮换 $from → $to 多次开不出来，已恢复 $from 继续采；放弃该候选，下次试下一候选"
            } else {
                "麦克风轮换 $from → $to 开不出来，已恢复 $from 继续采；候选未消耗，下次再重试"
            }
        }

        /**
         * 一段时间里的电平：最大的采样绝对值（0～32767）和全零的块数。开头 1 秒报一次，之后每 10 秒一次。
         * 一直是全零多半是被系统静音（例如应用不在前台）或麦克风被别的应用占着。
         */
        class Level(val chunks: Long, val peak: Int, val silentChunks: Long) : Event() {
            override fun toString() = "麦克风电平：最近 ${chunks * 1000 / CHUNKS_PER_SECOND}ms 峰值 ${describePeak(peak)}，" +
                "全零的块 $silentChunks/$chunks"
        }

        class Stopped(
            val chunks: Long,
            val readErrors: Long,
            val sinkErrors: Long,
            val peak: Int,
            val silentChunks: Long,
        ) : Event() {
            override fun toString() = "麦克风停止：交出 $chunks 块（${chunks * 1000 / CHUNKS_PER_SECOND}ms），读错 $readErrors 次，" +
                "下游出错 $sinkErrors 次；全程峰值 ${describePeak(peak)}，全零的块 $silentChunks"
        }

        internal fun effect(state: Boolean?) = when (state) {
            null -> "系统没有"
            true -> "已开"
            false -> "没开成"
        }

        internal fun describePeak(peak: Int): String =
            if (peak == 0) "0（全是静音）" else "$peak（${"%.1f".format(java.util.Locale.ROOT, 20 * Math.log10(peak / 32768.0))} dBFS）"
    }

    fun interface Listener {
        fun onEvent(event: Event)
    }

    private class Opened(
        val record: AudioRecord,
        val source: HiCarMicSource,
        val rate: Int,
        val bufferBytes: Int,
        val builtinMicPreferred: Boolean?,
    ) {
        var echo: AcousticEchoCanceler? = null
        var noise: NoiseSuppressor? = null

        /** 是否已释放（[releaseAll] 幂等守卫，close 与采集线程退出可并发调用）。 */
        var released = false
    }

    private val lock = Any()

    @Volatile
    private var running = false

    /** close 已调用：轮换/启动途中开出的新 AudioRecord 必须就地释放，不许挂上去泄漏。 */
    @Volatile
    private var closed = false

    @Volatile
    private var currentOpened: Opened? = null
    private var thread: Thread? = null
    private var started = false

    /** 开 AudioRecord、开始采集。只能调用一次；开不了返回 false（原因经 [Listener] 报出）。 */
    fun start(): Boolean {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val tried = mutableSetOf<HiCarMicSource>()
        val opened = openNext(tried, preferBuiltinMic = true) ?: return false
        if (!beginRecording(opened)) return false
        synchronized(lock) {
            if (closed) {
                // 开录途中被 close：采集线程还没起、close 也无从释放这台，
                // 必须就地释放，否则 AudioRecord 泄漏且还在录音。
                releaseAll(opened)
                return false
            }
            currentOpened = opened
            running = true
        }
        reportOpened(opened)
        val worker = Thread({ loop(opened, tried) }, "HiCar-MicCapture")
        thread = worker
        worker.start()
        return true
    }

    /** 停止采集、释放 AudioRecord 和音效，等采集线程退出（最多 [JOIN_MILLIS]）。可以重复调用。 */
    override fun close() {
        // 先置 closed 再停：轮换途中（旧已释放、新还没挂上 currentOpened）
        // 的采集线程开出新源后会核对 closed 并就地释放，不泄漏；
        // join 超时先返回时同理，迟到的新源不会无人释放。
        synchronized(lock) {
            closed = true
            running = false
        }
        try {
            currentOpened?.record?.stop()
        } catch (e: IllegalStateException) {
            // 没在录音也没关系。
        }
        thread?.let { if (it !== Thread.currentThread()) it.join(JOIN_MILLIS) }
        synchronized(lock) {
            currentOpened?.let { releaseAll(it) }
            currentOpened = null
        }
    }

    /** 按候选顺序试还没试过的音源，开出第一个能用的；都开不了返回 null（原因已报出）。 */
    private fun openNext(tried: MutableSet<HiCarMicSource>, preferBuiltinMic: Boolean, reportFailure: Boolean = true): Opened? {
        val failures = ArrayList<String>()
        while (true) {
            val source = MicSourcePolicy.next(tried) ?: break
            // 首选只试前两个（与此前行为一致：VOICE_COMMUNICATION 开不了退 MIC）；
            // 后两个只在静默轮换时才试，免得一开始就落到没回声消除的音源上。
            if (preferBuiltinMic && source != HiCarMicSource.VOICE_COMMUNICATION && source != HiCarMicSource.MIC) break
            tried += source
            val opened = open(source, preferBuiltinMic, failures)
            if (opened != null) return opened
        }
        if (reportFailure) {
            listener.onEvent(Event.OpenFailed(failures.joinToString("；").ifEmpty { "没有可用音源" }))
        }
        return null
    }

    // 权限由调用方事先检查；没有权限时构造或开始录音会抛异常，下面按开不了处理。
    @SuppressLint("MissingPermission")
    private fun open(source: HiCarMicSource, preferBuiltinMic: Boolean, failures: MutableList<String>): Opened? {
        for (rate in (listOf(format.sampleRate) + CAPTURE_RATES).distinct()) {
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) {
                failures += "${rate}Hz 不支持"
                continue
            }
            val bufferBytes = maxOf(minimum, rate / CHUNKS_PER_SECOND * BYTES_PER_SAMPLE * BUFFER_CHUNKS)
            val rec = try {
                AudioRecord(source.toAndroid(), rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: IllegalArgumentException) {
                failures += "$source ${rate}Hz：${e.message}"
                continue
            } catch (e: SecurityException) {
                failures += "没有录音权限"
                return null
            }
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                val preferred = applyPreferredDevice(rec, preferBuiltinMic)
                return Opened(rec, source, rate, bufferBytes, preferred)
            }
            rec.release()
            failures += "$source ${rate}Hz 初始化失败"
        }
        return null
    }

    /**
     * 内置麦优先（仿 CarPlay）：安卓 6.0 起才有设备枚举与偏好 API；低版本、无内置麦或
     * ROM 拒绝时静默跳过，录音照常。轮换时传 false 显式清偏好。必须在 startRecording 前调用。
     * 返回偏好设上了没有；null 表示没设（老系统/无内置麦/已解除）。
     */
    private fun applyPreferredDevice(recorder: AudioRecord, preferBuiltinMic: Boolean): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            if (!preferBuiltinMic) {
                recorder.setPreferredDevice(null)
                return null
            }
            val manager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
            val index = MicDevicePolicy.preferredBuiltinMicIndex(
                inputs.map { it.type },
                AudioDeviceInfo.TYPE_BUILTIN_MIC,
            ) ?: return null
            recorder.setPreferredDevice(inputs[index])
        } catch (e: RuntimeException) {
            null
        }
    }

    /** 打开回声消除/降噪并开始录音；失败释放并返回 false。轮换尝试传 reportFailure=false，由轮换逻辑统一报。 */
    private fun beginRecording(opened: Opened, reportFailure: Boolean = true): Boolean {
        val rec = opened.record
        enableEffects(opened)
        try {
            rec.startRecording()
        } catch (e: RuntimeException) {
            releaseAll(opened)
            if (reportFailure) {
                listener.onEvent(Event.OpenFailed("开始录音失败：${e.javaClass.simpleName}：${e.message}"))
            }
            return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseAll(opened)
            if (reportFailure) {
                listener.onEvent(Event.OpenFailed("开始录音后状态不对（多半被别的应用占着）"))
            }
            return false
        }
        return true
    }

    private fun reportOpened(opened: Opened) {
        listener.onEvent(
            Event.Opened(
                opened.source.name, opened.rate, opened.bufferBytes,
                opened.echo?.enabled, opened.noise?.enabled, opened.builtinMicPreferred,
            ),
        )
    }

    private fun enableEffects(opened: Opened) {
        val session = opened.record.audioSessionId
        opened.echo = if (AcousticEchoCanceler.isAvailable()) {
            try {
                AcousticEchoCanceler.create(session)?.also { it.setEnabled(true) }
            } catch (e: RuntimeException) {
                null
            }
        } else {
            null
        }
        opened.noise = if (NoiseSuppressor.isAvailable()) {
            try {
                NoiseSuppressor.create(session)?.also { it.setEnabled(true) }
            } catch (e: RuntimeException) {
                null
            }
        } else {
            null
        }
    }

    /** 释放音效与 AudioRecord；幂等，close 与采集线程退出并发调用也只释放一次。 */
    private fun releaseAll(opened: Opened) {
        synchronized(lock) {
            if (opened.released) return
            opened.released = true
        }
        opened.echo?.release()
        opened.echo = null
        opened.noise?.release()
        opened.noise = null
        opened.record.release()
    }

    /**
     * 把轮换开出的新源挂为当前源。开录途中已被 close（或已停）时不挂：
     * 就地释放并返回 false，调用方退出采集——close 可能已 join 超时返回、
     * currentOpened 当时还是空，挂上去就再没人释放这台 AudioRecord。
     */
    private fun adopt(opened: Opened): Boolean {
        synchronized(lock) {
            if (!closed && running) {
                currentOpened = opened
                return true
            }
        }
        releaseAll(opened)
        return false
    }

    private fun loop(first: Opened, tried: MutableSet<HiCarMicSource>) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val detector = MicSilenceDetector()
        var rotationExhausted = false
        var chunks = 0L
        var readErrors = 0L
        var sinkErrors = 0L
        var peak = 0
        var silent = 0L
        var windowChunks = 0L
        var windowPeak = 0
        var windowSilent = 0L
        var current = first
        val rotationFailures = mutableMapOf<HiCarMicSource, Int>()
        try {
        while (running) {
            val rec = current.record
            val captureRate = current.rate
            val inputFrames = captureRate / CHUNKS_PER_SECOND
            val input = ShortArray(inputFrames)
            val resampler = if (captureRate != format.sampleRate) PcmResampler(captureRate, format.sampleRate) else null
            val converted = ShortArray(resampler?.maxOutputFrames(inputFrames) ?: inputFrames)
            val chunkFrames = format.chunkFrames
            // 重采样后每次产出的帧数不固定，攒够 20ms 再交出。
            val pending = ShortArray(chunkFrames + converted.size)
            var pendingFrames = 0
            val out = ByteArray(format.chunkBytes)
            var rotate = false
            while (running && !rotate) {
                val n = rec.read(input, 0, inputFrames)
                if (n < 0) {
                    readErrors++
                    if (readErrors <= MAX_READ_ERROR_EVENTS) listener.onEvent(Event.ReadFailed(n))
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == ERROR_DEAD_OBJECT) {
                        running = false
                        break
                    }
                    Thread.sleep(READ_ERROR_PAUSE_MILLIS)
                    continue
                }
                if (n == 0) continue
                val produced = resampler?.process(input, n, converted) ?: n
                System.arraycopy(if (resampler != null) converted else input, 0, pending, pendingFrames, produced)
                pendingFrames += produced
                while (pendingFrames >= chunkFrames) {
                    val chunkPeak = peakOf(pending, chunkFrames)
                    if (chunkPeak == 0) {
                        silent++
                        windowSilent++
                    }
                    if (chunkPeak > peak) peak = chunkPeak
                    if (chunkPeak > windowPeak) windowPeak = chunkPeak
                    windowChunks++
                    PcmResampler.toLittleEndian(pending, chunkFrames, format.channels, out, 0)
                    try {
                        sink.onPcm(out, format.chunkBytes)
                    } catch (e: RuntimeException) {
                        sinkErrors++
                    }
                    System.arraycopy(pending, chunkFrames, pending, 0, pendingFrames - chunkFrames)
                    pendingFrames -= chunkFrames
                    chunks++
                    // 开头 1 秒报一次电平，之后每 10 秒一次：分得清「采到的是静音」和「送出去了对方没收」。
                    if (chunks == LEVEL_FIRST_CHUNKS || windowChunks >= LEVEL_EVERY_CHUNKS) {
                        listener.onEvent(Event.Level(windowChunks, windowPeak, windowSilent))
                        windowChunks = 0
                        windowPeak = 0
                        windowSilent = 0
                    }
                    if (!rotationExhausted &&
                        detector.onChunk(chunkPeak, 1000L / CHUNKS_PER_SECOND)
                    ) {
                        rotate = true
                        break
                    }
                }
            }
            if (!rotate || !running) break
            // 静默轮换：先停旧再开新。单客户端 HAL 上旧录音还占着时新
            // AudioRecord 必失败，先开新后停旧等于轮换永远失败、且候选被
            // 白白消耗。新源开不出来时恢复旧源继续采：失败未达上限下个
            // 静默阈值重试同一候选，达上限放弃该候选改试下一候选。
            val candidate = MicSourcePolicy.next(tried)
            if (candidate == null) {
                rotationExhausted = true
                listener.onEvent(Event.RotationExhausted(current.source.name))
                continue
            }
            val old = current
            try {
                old.record.stop()
            } catch (e: IllegalStateException) {
                // 没在录音也没关系。
            }
            releaseAll(old)
            synchronized(lock) { if (currentOpened === old) currentOpened = null }
            if (!running) break
            val failures = ArrayList<String>()
            val opened = open(candidate, preferBuiltinMic = false, failures)
            val next = if (opened != null && beginRecording(opened, reportFailure = false)) {
                opened
            } else {
                null
            }
            val consumed = MicSourcePolicy.recordRotationAttempt(
                tried, rotationFailures, candidate, success = next != null,
            )
            if (next != null) {
                current = next
                if (!adopt(next)) break
                listener.onEvent(Event.Rotated(old.source.name, next.source.name, detector.rotations))
                reportOpened(next)
                continue
            }
            detector.onRotationFailed(exhausted = consumed)
            if (closed || !running) break
            val restoredOpened = open(old.source, preferBuiltinMic = false, failures)
            val restored = if (restoredOpened != null &&
                beginRecording(restoredOpened, reportFailure = false)
            ) {
                restoredOpened
            } else {
                null
            }
            if (restored == null) {
                if (closed || !running) break
                listener.onEvent(Event.OpenFailed("轮换失败且旧音源 ${old.source} 恢复不了，停止采集"))
                running = false
                break
            }
            current = restored
            if (!adopt(restored)) break
            listener.onEvent(Event.RotationFailed(old.source.name, candidate.name, exhausted = consumed))
            reportOpened(restored)
        }
        } finally {
            // 无论正常 close、轮换途中 close 还是读出错退出，当前这台
            // AudioRecord 都在这里释放（幂等）；close 的 join 超时先返回
            // 时也不会泄漏。currentOpened 只清自己挂的那台。
            releaseAll(current)
            synchronized(lock) { if (currentOpened === current) currentOpened = null }
        }
        listener.onEvent(Event.Stopped(chunks, readErrors, sinkErrors, peak, silent))
    }

    private fun peakOf(samples: ShortArray, frames: Int): Int {
        var max = 0
        for (i in 0 until frames) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > max) max = a
        }
        return minOf(max, Short.MAX_VALUE.toInt())
    }

    private fun HiCarMicSource.toAndroid(): Int = when (this) {
        HiCarMicSource.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        HiCarMicSource.MIC -> MediaRecorder.AudioSource.MIC
        HiCarMicSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        HiCarMicSource.DEFAULT -> MediaRecorder.AudioSource.DEFAULT
    }

    companion object {
        const val CHUNKS_PER_SECOND = 50
        private const val BYTES_PER_SAMPLE = 2

        /** 开不了要的采样率时依次试的采样率。 */
        val CAPTURE_RATES = listOf(48_000, 16_000, 44_100, 32_000, 8_000)

        /** AudioRecord 缓冲至少放得下这么多块（20ms 一块）。 */
        private const val BUFFER_CHUNKS = 4
        private const val MAX_READ_ERROR_EVENTS = 3
        private const val READ_ERROR_PAUSE_MILLIS = 10L
        private const val JOIN_MILLIS = 1_000L

        /** 电平统计：第一次在 1 秒（50 块）时报，之后每 10 秒（500 块）。 */
        private const val LEVEL_FIRST_CHUNKS = 50L
        private const val LEVEL_EVERY_CHUNKS = 500L

        /** `AudioRecord.ERROR_DEAD_OBJECT`（安卓 7.0 才有这个名字，值在老系统上一样）：录音服务没了，不用再读。 */
        private const val ERROR_DEAD_OBJECT = -6
    }
}

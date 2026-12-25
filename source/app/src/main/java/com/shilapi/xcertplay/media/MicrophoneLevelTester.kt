package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** [MicInputSource] 到 Android 常量的映射（上行与电平测试共用）。 */
internal fun MicInputSource.toAndroidAudioSource(): Int = when (this) {
    MicInputSource.MIC -> MediaRecorder.AudioSource.MIC
    MicInputSource.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
    MicInputSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
    MicInputSource.CAMCORDER -> MediaRecorder.AudioSource.CAMCORDER
    MicInputSource.DEFAULT -> MediaRecorder.AudioSource.DEFAULT
}

/**
 * 设置页「测试麦克风」的核心：开一条临时录音流，周期性回调电平，结束时给汇总。
 *
 * 调用方（设置 UI）负责 RECORD_AUDIO 权限与生命周期：页面销毁时必须 [close]。
 * 测试期间若 CarPlay 麦克风上行正在录音，两条 AudioRecord 可能互相影响，
 * UI 应提示用户在未通话/未唤醒 Siri 时测试。回调在录音线程上触发，UI 自行切主线程。
 */
class MicrophoneLevelTester(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    private val source: MicInputSource = MicInputSource.MIC,
    /** 测试时应用的增益百分比，让电平条反映增益设置后的实际效果。 */
    private val gainPercent: Int = CarPlayAudioSettings.DEFAULT_MIC_GAIN_PERCENT,
    private val maxDurationMillis: Long = DEFAULT_MAX_DURATION_MS,
) : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = running.get()

    /**
     * 开始测试。[onLevel] 约每 [CALLBACK_INTERVAL_MS] 回调一次；
     * [onFinished] 在超时、[stop] 或录音失败时回调一次汇总。
     * 返回 false 表示录音设备打不开（无权限/被占用/采样率不支持）。
     */
    fun start(
        onLevel: (MicLevel) -> Unit,
        onFinished: (MicLevelSummary) -> Unit,
    ): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val channelMask = AndroidAudioFormat.CHANNEL_IN_MONO
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "mic level test unavailable rate=$sampleRate")
            running.set(false)
            return false
        }
        val frameBytes = sampleRate * FRAME_MILLIS / 1000 * 2
        val next = try {
            AudioRecord.Builder()
                .setAudioSource(source.toAndroidAudioSource())
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, frameBytes * 4))
                .build()
        } catch (error: Exception) {
            Log.w(TAG, "mic level test recorder creation failed source=$source", error)
            running.set(false)
            return false
        }
        if (next.state != AudioRecord.STATE_INITIALIZED) {
            next.release()
            running.set(false)
            return false
        }
        recorder = next
        return try {
            next.startRecording()
            thread = Thread({ capture(next, frameBytes, onLevel, onFinished) }, "carplay-mic-test")
                .apply { isDaemon = true; start() }
            true
        } catch (error: Exception) {
            Log.w(TAG, "mic level test recording failed", error)
            running.set(false)
            releaseRecorder()
            false
        }
    }

    /** 提前结束测试；汇总仍通过 start 的 onFinished 回调。 */
    fun stop() {
        running.set(false)
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; capture thread releases.
        }
    }

    override fun close() {
        stop()
        thread?.let { worker ->
            if (worker !== Thread.currentThread()) {
                try {
                    worker.join(CLOSE_JOIN_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (worker.isAlive) worker.interrupt()
            }
        }
        releaseRecorder()
    }

    private fun capture(
        recorder: AudioRecord,
        frameBytes: Int,
        onLevel: (MicLevel) -> Unit,
        onFinished: (MicLevelSummary) -> Unit,
    ) {
        val accumulator = MicLevelAccumulator()
        val frame = ByteArray(frameBytes)
        val startedMs = System.currentTimeMillis()
        var lastCallbackMs = 0L
        try {
            while (running.get() &&
                System.currentTimeMillis() - startedMs < maxDurationMillis
            ) {
                val count = recorder.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) {
                    if (running.get()) Log.w(TAG, "mic level test read failed code=$count")
                    break
                }
                MicrophoneLevels.applyGainPercent(frame, gainPercent, 0, count)
                val level = MicrophoneLevels.analyze(frame, 0, count)
                accumulator.add(level)
                val now = System.currentTimeMillis()
                if (now - lastCallbackMs >= CALLBACK_INTERVAL_MS) {
                    lastCallbackMs = now
                    onLevel(level)
                }
            }
        } catch (error: Exception) {
            if (running.get()) Log.w(TAG, "mic level test capture failed", error)
        } finally {
            running.set(false)
            releaseRecorder()
            onFinished(accumulator.summary())
        }
    }

    @Synchronized
    private fun releaseRecorder() {
        val current = recorder
        recorder = null
        try {
            current?.release()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_MAX_DURATION_MS = 15_000L
        const val CALLBACK_INTERVAL_MS = 100L
        private const val FRAME_MILLIS = 20
        private const val CLOSE_JOIN_MILLIS = 500L
    }
}

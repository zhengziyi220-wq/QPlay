package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.airplay.toHexString
import com.shilapi.xcertplay.network.LwipCarPlayTransport
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active, so callers start this after
 * the first downlink audio packet (or the input-only startup delay) and close it on stream teardown.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val input: PcmInput? = null,
    private val counters: MicrophoneCounters = MicrophoneCounters(),
    private val createOpusEncoder: (Int) -> MicrophoneOpusEncoder? = { MicrophoneOpusEncoders.create(it) },
    private val createAacEldEncoder: (Int, Int, Int) -> MicrophoneFrameEncoder? =
        { sampleRate, channels, bitrate ->
            val encoder = MicrophoneAacEldEncoder(sampleRate, channels, bitrate)
            if (encoder.available) encoder else null.also { encoder.close() }
        },
    /** 每帧读一次设置快照：增益/静默自检开关改完即时生效，不必重连。 */
    private val settingsProvider: () -> CarPlayAudioSettings = { CarPlayAudioSettings() },
    /**
     * 枚举输入设备以优先内置麦（setPreferredDevice，API 23+）需要 Context。
     * 为 null 时跳过设备偏好，只按输入源候选走（旧行为）。
     */
    context: Context? = null,
) : Closeable {
    private val appContext = context?.applicationContext
    private val running = AtomicBoolean(false)
    private val firstPacketLogged = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var frameEncoder: MicrophoneFrameEncoder? = null
    private var thread: Thread? = null

    // 静默自检状态只在录音线程上访问（start 时的候选源尝试在调用线程，先于录音线程）。
    private val silenceDetector = SilenceDetector()
    private val triedSources = mutableSetOf<MicInputSource>()
    private val rotationFailures = mutableMapOf<MicInputSource, Int>()
    @Volatile private var currentSource: MicInputSource? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val channelMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = if (input != null) 0 else AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (input == null && minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=${config.sampleRate} channels=${config.channels}")
            running.set(false)
            return false
        }

        // 编码器必须与协商格式一致：协商后换编码只会让 iPhone 解出噪声。
        // AAC-LC 从不作为麦克风格式宣告，走到这里说明协商出了问题，直接拒绝启动。
        val nextEncoder = when (config.codec) {
            AudioCodecKind.OPUS -> createOpusEncoder(config.bitrate ?: 48_000)
            AudioCodecKind.AAC_ELD -> createAacEldEncoder(
                config.sampleRate,
                config.channels,
                config.bitrate ?: MicrophoneCodecPolicy.aacEldBitrate(config.channels),
            )
            AudioCodecKind.LPCM -> null
            AudioCodecKind.AAC_LC -> {
                Log.w(TAG, "microphone AAC-LC is not a negotiated uplink codec; refusing to start")
                running.set(false)
                return false
            }
        }
        if (config.codec != AudioCodecKind.LPCM && nextEncoder == null) {
            Log.w(TAG, "microphone ${config.codec} encoder is unavailable")
            running.set(false)
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        val nextRecorder = if (input != null) null else {
            // 按候选顺序尝试输入源：首选与历史行为一致，创建失败依次落到下一个，
            // 试过的源记下来，静默轮换时不再重复试已失败的源。
            var created: AudioRecord? = null
            for (candidate in MicInputSourcePolicy.candidates(config.audioType)) {
                triedSources.add(candidate)
                created = createRecorder(candidate, channelMask, bufferSize, preferBuiltinMic = true)
                if (created != null) {
                    currentSource = candidate
                    break
                }
            }
            created
        }
        if (input == null && nextRecorder == null) {
            nextEncoder?.close()
            running.set(false)
            return false
        }

        val nextSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed", error)
            nextRecorder?.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        recorder = nextRecorder
        socket = nextSocket
        frameEncoder = nextEncoder
        return try {
            nextRecorder?.startRecording()
            thread = Thread({ capture(nextRecorder, nextSocket) }, "carplay-mic").apply {
                isDaemon = true
                start()
            }
            Log.i(
                TAG,
                "microphone uplink started type=${config.audioType} codec=${config.codec} " +
                    "rate=${config.sampleRate} channels=${config.channels} " +
                    "frameMs=${config.frameMillis} port=${config.port} " +
                    "source=$currentSource gainPercent=${settingsProvider().micGainPercent} " +
                    "silenceCheck=${settingsProvider().micSilenceCheckEnabled}",
            )
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            release()
            false
        }
    }

    private fun createRecorder(
        source: MicInputSource,
        channelMask: Int,
        bufferSize: Int,
        preferBuiltinMic: Boolean,
    ): AudioRecord? {
        val next = try {
            AudioRecord.Builder().setAudioSource(source.toAndroidAudioSource()).setAudioFormat(
                AndroidAudioFormat.Builder().setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(config.sampleRate).setChannelMask(channelMask).build(),
            ).setBufferSizeInBytes(bufferSize).build()
        } catch (error: Exception) {
            Log.w(TAG, "microphone creation failed source=$source", error)
            return null
        }
        if (next.state != AudioRecord.STATE_INITIALIZED) {
            next.release()
            return null
        }
        applyPreferredDevice(next, preferBuiltinMic)
        return next
    }

    /**
     * H5 对齐：首选内置麦（TYPE_BUILTIN_MIC）setPreferredDevice，API 23+ 才有
     * 设备枚举与偏好 API；低版本、无 Context、无内置麦或 ROM 拒绝时静默跳过，
     * 录音照常。轮换时传 false 显式清偏好（见 rotateInputSource）。
     * 必须在 startRecording 前调用，createRecorder 正是这个时机。
     */
    private fun applyPreferredDevice(recorder: AudioRecord, preferBuiltinMic: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            if (!preferBuiltinMic) {
                recorder.setPreferredDevice(null)
                return
            }
            val manager = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return
            val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
            val index = MicrophoneDevicePolicy.preferredBuiltinMicIndex(
                inputs.map { it.type },
                AudioDeviceInfo.TYPE_BUILTIN_MIC,
            ) ?: return
            val applied = recorder.setPreferredDevice(inputs[index])
            Log.i(TAG, "microphone preferred builtin mic applied=$applied")
        }.onFailure { error ->
            Log.w(TAG, "microphone setPreferredDevice failed; keeping system routing", error)
        }
    }

    private fun restartRecording(current: AudioRecord): Boolean = try {
        runCatching { current.stop() }
        if (!running.get()) false else {
            current.startRecording()
            current.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }
    } catch (_: Exception) { false }

    private fun capture(initialRecorder: AudioRecord?, socket: DatagramSocket) {
        val frame = ByteArray(config.frameBytes)
        val readBuffer = ByteArray(maxOf(frame.size, MIN_READ_BYTES))
        var filled = 0
        var readRestarts = 0
        var currentRecorder = initialRecorder
        val frameMillis = maxOf(1L, config.samplesPerPacket * 1000L / config.sampleRate)
        try {
            while (running.get()) {
                val count = input?.read(readBuffer)
                    ?: currentRecorder!!.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                if (count < 0) {
                    if (running.get() && input == null && currentRecorder != null &&
                        count != AudioRecord.ERROR_DEAD_OBJECT && readRestarts < 3 &&
                        restartRecording(currentRecorder)
                    ) {
                        readRestarts++
                        filled = 0 // Never combine samples from opposite sides of a capture gap.
                        Log.i(TAG, "microphone capture restarted attempt=$readRestarts code=$count")
                        continue
                    }
                    if (running.get() && input == null) Log.e(TAG, "microphone read failed code=$count")
                    return
                }
                if (count == 0) {
                    continue
                }
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(frame.size - filled, count - offset)
                    readBuffer.copyInto(frame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == frame.size) {
                        val rotate = processFrame(socket, frame, frameMillis)
                        filled = 0
                        if (rotate && input == null && currentRecorder != null) {
                            currentRecorder = rotateInputSource(currentRecorder)
                            readRestarts = 0
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (running.get()) Log.e(TAG, "microphone capture failed", error)
        } finally {
            running.set(false)
            release()
        }
    }

    /**
     * 一帧的静默自检、增益与发送。返回 true 表示连续静默达阈值、应轮换输入源。
     * 静默判定看增益前的原始电平（增益把噪声放大不能掩盖真静默）；
     * 远程 PcmInput 没有可轮换的本地输入源，只做增益与发送。
     */
    private fun processFrame(socket: DatagramSocket, frame: ByteArray, frameMillis: Long): Boolean {
        val settings = settingsProvider().normalized()
        var rotate = false
        if (settings.micSilenceCheckEnabled && input == null) {
            val level = MicrophoneLevels.analyze(frame)
            rotate = silenceDetector.onFrame(level, frameMillis)
            if (rotate) {
                Log.w(
                    TAG,
                    "microphone silent for ${SilenceDetector.DEFAULT_REQUIRED_SILENT_MS}ms " +
                        "source=$currentSource peak=${level.peak}; rotating input source " +
                        "attempt=${silenceDetector.rotations}",
                )
            }
        }
        MicrophoneLevels.applyGainPercent(frame, settings.micGainPercent)
        sendFrame(socket, counters, frame)
        return rotate
    }

    /**
     * 轮换到下一个未试过的输入源。先停旧再开新：单客户端 HAL 上旧录音还
     * 占着时新 AudioRecord 必失败（先开新后停旧等于轮换永远失败）。
     * 新源开不出来时按旧源重新开录恢复上行：失败未达上限不消耗候选
     * （不记入 tried、回滚轮换计数），积累满下一个静默阈值后重试同一
     * 候选；达上限放弃该候选（记入 tried、不回滚计数），下次改试下一
     * 候选，避免永久失败的候选每 2 秒打断一次上行、无限重试；候选已
     * 试完（无下一个）则不动旧录音。旧源也恢复不了才返回
     * 已释放的旧录音，采集线程读失败后退出（与真断流一致，不假装在采）。
     */
    private fun rotateInputSource(current: AudioRecord): AudioRecord {
        val channelMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        val previousSource = currentSource
        val candidate = MicInputSourcePolicy.next(config.audioType, triedSources)
        if (candidate == null || !running.get()) {
            // 无候选可换就不动旧录音，避免无谓停/重开同一源。
            Log.w(TAG, "microphone input source rotation exhausted; keeping source=$previousSource")
            return current
        }

        // 先停旧、释放 HAL 客户端，再开新源。
        try {
            current.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        current.release()
        if (recorder === current) recorder = null

        run {
            // 轮换意味着当前链路静默：不再钉内置麦，清偏好让系统可路由到其它设备，
            // 避免设备偏好把静默自检的轮换锁死在同一支麦上。
            val next = startRecorder(candidate, channelMask, bufferSize, preferBuiltinMic = false)
            val consumed = MicInputSourcePolicy.recordRotationAttempt(
                triedSources, rotationFailures, candidate, success = next != null,
            )
            if (next != null) {
                Log.i(TAG, "microphone input source rotated $previousSource -> $candidate")
                currentSource = candidate
                recorder = next
                return next
            }
            // 未达上限：不消耗候选与轮换次数，下个静默阈值重试同一候选；
            // 达上限：候选已消耗、计数不回滚，下次改试下一候选。
            silenceDetector.onRotationFailed(exhausted = consumed)
            Log.w(
                TAG,
                "microphone rotation to $candidate failed; " +
                    (if (consumed) "candidate exhausted, next rotation tries the next candidate, "
                    else "candidate kept for retry, ") +
                    "restoring source=$previousSource",
            )
        }

        // 恢复旧源继续上行（静默也比断流强）。旧源不在候选记账内重复消耗。
        val restored = previousSource?.let {
            startRecorder(it, channelMask, bufferSize, preferBuiltinMic = false)
        }
        if (restored != null) {
            recorder = restored
            return restored
        }
        Log.e(TAG, "microphone rotation could not restore source=$previousSource")
        return current
    }

    /** 建录音并开始录；任一步失败释放并返回 null。 */
    private fun startRecorder(
        source: MicInputSource,
        channelMask: Int,
        bufferSize: Int,
        preferBuiltinMic: Boolean,
    ): AudioRecord? {
        val next = createRecorder(source, channelMask, bufferSize, preferBuiltinMic) ?: return null
        return try {
            next.startRecording()
            if (next.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                next
            } else {
                next.release()
                null
            }
        } catch (error: Exception) {
            Log.w(TAG, "microphone start failed source=$source", error)
            next.release()
            null
        }
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.LPCM) {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        } else {
            frameEncoder?.encode(frame).orEmpty()
        }
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.rtpSamplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = synchronized(counters) { MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        ) }
        try {
            // lwIP 免 VPN 模式下 config.host 是转发后的 loopback，改经用户态栈发出。
            if (!LwipCarPlayTransport.trySendUdp(
                    socket.localPort,
                    InetSocketAddress(config.host, config.port),
                    packet,
                )
            ) {
                socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            }
            if (firstPacketLogged.compareAndSet(false, true)) {
                Log.i(
                    TAG,
                    "microphone first packet bytes=${packet.size} body=${body.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()} " +
                        "port=${config.port}",
                )
            }
        } catch (error: Exception) {
            if (running.get()) throw error
        }
    }

    override fun close() {
        input?.close()
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    internal val isStopped get() = !running.get() && thread?.isAlive != true

    internal fun awaitStopped() {
        thread?.let { worker ->
            check(Thread.currentThread() !== worker) { "Cannot await own microphone worker" }
            worker.join(5_000)
            check(!worker.isAlive) { "Microphone worker did not stop" }
        }
    }

    @Synchronized
    private fun release() {
        running.set(false)
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = frameEncoder
        frameEncoder = null
        currentEncoder?.close()
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        const val CLOSE_JOIN_MILLIS = 500L
    }
}

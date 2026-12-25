package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioFormat
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay 音频的 Android 音频焦点与导航 ducking 状态。
 *
 * 焦点按声道类别（媒体/导航/通话/Siri）分别申请：音乐长期持有，导航与 Siri
 * 短暂持有，流结束即放弃。导航播报期间手动压低娱乐声道增益（档位见
 * [NavDuckingPolicy]），娱乐声道的渲染线程每轮询一次 [entertainmentGain]
 * 并应用到 AudioTrack——安全超时恢复也靠这个轮询，不需要额外定时器。
 *
 * 没有 Context 时（协调者尚未接线）焦点申请静默跳过，ducking 仍按默认设置工作。
 */
internal class CarPlayAudioFocusController(
    context: Context?,
    private val channelMode: AudioChannelMappingMode,
    private val settingsProvider: () -> CarPlayAudioSettings,
    private val report: (String) -> Unit = {},
) : Closeable {
    private val audioManager: AudioManager? = context?.applicationContext
        ?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** 每个流 type 当前的分类；流替换时以最新 format 为准。 */
    private val streamChannels = ConcurrentHashMap<Int, AudioChannelSelection>()
    private val navigationTypes = ConcurrentHashMap.newKeySet<Int>()

    /** 每个声道类别持有的焦点请求（API 26+ 是 AudioFocusRequest，旧版是 listener）。 */
    private val focusHolders = ConcurrentHashMap<AudioChannel, Any>()
    private val focusLock = Any()

    @Volatile private var focusDucked = false

    /** duck 截止按播放进度算（包到达+PCM 时长+尾音余量），见 NavDuckingTimeline。 */
    private val navTimeline = NavDuckingTimeline()
    private val navTimelineLock = Any()
    private val duckStartedMs = AtomicLong(0)

    /** 上次观察到的音频焦点开关状态；只在开关翻转时释放/重申请，避免轮询反复抢焦点。 */
    @Volatile private var lastAudioFocusEnabled: Boolean? = null

    fun onStreamStarted(type: Int, format: AudioFormat) {
        val selection = AudioChannelMapper.map(format.audioType, format.payloadType, channelMode)
        val previous = streamChannels.put(type, selection)
        if (previous != null && previous.channel != selection.channel) {
            releaseFocusIfUnused(previous.channel)
        }
        if (NavDuckingPolicy.isNavigationPrompt(format.audioType, format.payloadType)) {
            navigationTypes.add(type)
        } else {
            navigationTypes.remove(type)
        }
        refreshFocusSettings()
        requestFocus(selection.channel, selection.contentType)
    }

    fun onStreamStopped(type: Int) {
        val selection = streamChannels.remove(type)
        navigationTypes.remove(type)
        if (navigationTypes.isEmpty()) {
            duckStartedMs.set(0)
            synchronized(navTimelineLock) { navTimeline.reset() }
        }
        if (selection != null) releaseFocusIfUnused(selection.channel)
    }

    /** 导航包到达：开始 duck，并刷新无 PCM 时的安全超时计时。 */
    fun onNavigationPacket() {
        val now = System.currentTimeMillis()
        synchronized(navTimelineLock) { navTimeline.onPacket(now) }
        duckStartedMs.compareAndSet(0, now)
        refreshFocusSettings()
    }

    /** 一段导航 PCM 已写入播放队列：按其时长推后 duck 截止（播放进度计时）。 */
    fun onNavigationPcmQueued(durationMs: Long) {
        val now = System.currentTimeMillis()
        synchronized(navTimelineLock) { navTimeline.onPcmQueued(now, durationMs) }
        duckStartedMs.compareAndSet(0, now)
    }

    /**
     * 导航轨真正起播：短提示在预缓冲里尾等后才播，尾段须继续压低，
     * 按起播时刻 + 已排队时长校正 duck 截止（见 NavDuckingTimeline）。
     */
    fun onNavigationPlaybackStarted(queuedDurationMs: Long) {
        val now = System.currentTimeMillis()
        synchronized(navTimelineLock) { navTimeline.onPlaybackStarted(now, queuedDurationMs) }
        duckStartedMs.compareAndSet(0, now)
    }

    /**
     * 已排队的导航 PCM 被 flush 丢弃（本地不允许播放）：这段没播，
     * 不该继续推着 duck 截止，整段时间线清掉、增益随轮询恢复。
     */
    fun onNavigationPcmDiscarded() {
        synchronized(navTimelineLock) { navTimeline.reset() }
        duckStartedMs.set(0)
    }

    /** 娱乐声道当前应有的增益；渲染线程轮询并应用。 */
    fun entertainmentGain(): Float {
        // 轮询顺带观察音频焦点开关：会话中关开关即释放已持有焦点（见下）。
        refreshFocusSettings()
        val now = System.currentTimeMillis()
        val deadline = synchronized(navTimelineLock) { navTimeline.deadlineMs() }
        val duckStarted = duckStartedMs.get()
        val gain = NavDuckingPolicy.entertainmentGain(
            settings = settingsProvider(),
            navStreamActive = navigationTypes.isNotEmpty(),
            millisSinceNavDeadline = if (deadline == 0L) Long.MAX_VALUE else now - deadline,
            duckDurationMillis = if (duckStarted == 0L) 0 else now - duckStarted,
            focusDucked = focusDucked,
        )
        // 恢复窗口/截止已过后清掉 duck 起点，下一个导航包重新计时，避免相位错乱。
        if (gain >= 1.0f && duckStarted != 0L && (deadline == 0L || now > deadline)) {
            duckStartedMs.compareAndSet(duckStarted, 0)
        }
        return gain
    }

    /**
     * 音频焦点开关翻转时即时生效：关 → abandon 全部已持有请求（否则关了开关
     * 焦点还攥在手里，别的 App 出声仍被压）；开 → 为当前活跃流重新申请。
     * 只在翻转时动作：申请被拒/被永久抢走后不在轮询里反复抢占。
     * 由增益轮询、导航包到达与流开始三处观察，覆盖会话中改开关的情形。
     */
    private fun refreshFocusSettings() {
        val enabled = settingsProvider().audioFocusEnabled
        if (enabled == lastAudioFocusEnabled) return
        lastAudioFocusEnabled = enabled
        if (!enabled) {
            synchronized(focusLock) {
                focusHolders.keys.toList().forEach(::abandonFocusLocked)
            }
            Log.i(TAG, "audio focus disabled in settings; released held focus")
        } else {
            streamChannels.values.distinctBy { it.channel }.forEach { selection ->
                requestFocus(selection.channel, selection.contentType)
            }
        }
    }

    override fun close() {
        synchronized(focusLock) {
            focusHolders.keys.toList().forEach(::abandonFocusLocked)
        }
        streamChannels.clear()
        navigationTypes.clear()
        focusDucked = false
        duckStartedMs.set(0)
        synchronized(navTimelineLock) { navTimeline.reset() }
    }

    private fun requestFocus(channel: AudioChannel, contentType: AudioContentType) {
        val manager = audioManager ?: return
        if (!settingsProvider().audioFocusEnabled) return
        synchronized(focusLock) {
            if (focusHolders.containsKey(channel)) return
            val listener = AudioManager.OnAudioFocusChangeListener { change ->
                onFocusChange(channel, change)
            }
            val gainKind = NavDuckingPolicy.focusGainFor(channel)
            val result = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val request = AudioFocusRequest.Builder(gainConstant(gainKind))
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(usageFor(channel))
                                .setContentType(contentTypeFor(contentType))
                                .build(),
                        )
                        // 导航 ducking 由我们手动压增益，不让系统再自动 duck 一次。
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(listener)
                        .build()
                    focusHolders[channel] = request
                    manager.requestAudioFocus(request)
                } else {
                    focusHolders[channel] = listener
                    @Suppress("DEPRECATION")
                    manager.requestAudioFocus(listener, streamTypeFor(channel), gainConstant(gainKind))
                }
            } catch (error: Exception) {
                Log.w(TAG, "audio focus request failed channel=$channel", error)
                focusHolders.remove(channel)
                return
            }
            Log.i(TAG, "audio focus request channel=$channel gain=$gainKind result=$result")
            report("Audio: focus channel=$channel result=$result")
            if (result == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                // 申请被拒不重试抢占；流照常播放，下一条流开始时再试。
                focusHolders.remove(channel)
            }
        }
    }

    private fun releaseFocusIfUnused(channel: AudioChannel) {
        if (streamChannels.values.any { it.channel == channel }) return
        synchronized(focusLock) { abandonFocusLocked(channel) }
    }

    /** 调用方须持有 focusLock。 */
    private fun abandonFocusLocked(channel: AudioChannel) {
        val holder = focusHolders.remove(channel) ?: return
        val manager = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && holder is AudioFocusRequest) {
                manager.abandonAudioFocusRequest(holder)
            } else if (holder is AudioManager.OnAudioFocusChangeListener) {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(holder)
            }
        } catch (error: Exception) {
            Log.w(TAG, "audio focus abandon failed channel=$channel", error)
        }
        if (channel == AudioChannel.MEDIA) focusDucked = false
    }

    private fun onFocusChange(channel: AudioChannel, change: Int) {
        Log.i(TAG, "audio focus change channel=$channel change=$change")
        when (NavDuckingPolicy.focusChangeAction(change)) {
            NavDuckingPolicy.FocusChangeAction.DUCK -> {
                if (channel == AudioChannel.MEDIA) focusDucked = true
            }
            NavDuckingPolicy.FocusChangeAction.CLEAR_DUCK -> {
                if (channel == AudioChannel.MEDIA) focusDucked = false
            }
            NavDuckingPolicy.FocusChangeAction.KEEP_REQUEST -> {
                // 暂时丢失：不暂停 CarPlay 流（暂停后 iPhone 侧并不知道，只会
                // 变成「在放但没声」）；清 duck 状态，保留请求等系统发 GAIN。
                if (channel == AudioChannel.MEDIA) focusDucked = false
            }
            NavDuckingPolicy.FocusChangeAction.ABANDON_REQUEST -> {
                // 永久丢失：abandon 旧请求而非只删本地记录，否则系统侧请求/
                // 监听泄漏。下一条流开始（或开关重开）时再重新申请。
                if (channel == AudioChannel.MEDIA) focusDucked = false
                synchronized(focusLock) { abandonFocusLocked(channel) }
            }
        }
    }

    private fun gainConstant(kind: FocusGainKind): Int = when (kind) {
        FocusGainKind.GAIN -> AudioManager.AUDIOFOCUS_GAIN
        FocusGainKind.GAIN_TRANSIENT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        FocusGainKind.GAIN_TRANSIENT_EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
    }

    private fun usageFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> AudioAttributes.USAGE_MEDIA
        AudioChannel.PHONE -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        AudioChannel.ASSISTANT -> AudioAttributes.USAGE_ASSISTANT
        AudioChannel.NAVIGATION -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    }

    private fun contentTypeFor(contentType: AudioContentType): Int = when (contentType) {
        AudioContentType.MUSIC -> AudioAttributes.CONTENT_TYPE_MUSIC
        AudioContentType.SPEECH -> AudioAttributes.CONTENT_TYPE_SPEECH
    }

    @Suppress("DEPRECATION")
    private fun streamTypeFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> AudioManager.STREAM_MUSIC
        AudioChannel.PHONE -> AudioManager.STREAM_VOICE_CALL
        AudioChannel.ASSISTANT, AudioChannel.NAVIGATION -> AudioManager.STREAM_NOTIFICATION
    }

    private companion object {
        const val TAG = "xcertplay-usb"
    }
}

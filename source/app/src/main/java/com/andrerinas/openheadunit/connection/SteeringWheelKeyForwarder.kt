package com.andrerinas.openheadunit.connection

import android.content.Context
import android.content.Intent
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import com.andrerinas.openheadunit.carplay.CarPlayRuntime
import com.andrerinas.openheadunit.utils.AppLog
import com.qplay.diagnostics.ModuleCPreferences
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * iCAR03 方控适配：投屏期间用一个前台 MediaSession 接管方向盘媒体键，转发到手机。
 *
 * ## 为什么需要它
 *
 * WeCar ROM（Android 12 派生）把方向盘上的媒体键优先派给系统里"最近活跃的
 * MediaSession"，而不是投屏 Activity 的 [KeyEvent] 通道，也不再兜底发
 * `ACTION_MEDIA_BUTTON` 广播。QPlay 的 AA 遗产 `AapService` 曾经持有的 MediaSession
 * 在 ICCOA-only 清理中被整体移除（见 AapService 头注释），于是方向盘按键落进了
 * 空档：谁都不接，手机端播放器一动不动——"切歌控制不了歌词"就是这个空档。
 *
 * Carlink（com.syncore.carlink）正是靠它应用层 MediaMgr 维护的 MediaSession 拿到
 * 方控事件的；本类给 QPlay 补上同一条通道。
 *
 * ## 工作方式
 *
 * - 观察 [IcocaBridge.state]：会话进入 Connected 且设置开关打开时，创建并激活一个
 *   声明 `STATE_PLAYING` 的 MediaSession——这让它成为"最近活跃会话"，系统自然把
 *   方向盘媒体键发给它；会话断开或开关关闭时立即释放，把按键还给车机收音机等
 *   正常应用。
 * - CarPlay 在线且 CarLink 不在线时（模块 C，默认开）：媒体键转 CarPlay HID media
 *   （[CarPlayRuntime.sendMediaKey]，现有 sendMedia 通道）。CarLink 在线时永远走
 *   原通道不回归，路由判定见 [CarPlaySteeringKeyPolicy]。
 * - 收到按键后走 [CommManager.sendKey]（src="media-session"），与投屏页
 *   `dispatchKeyEvent`、CarKeyReceiver 广播共用同一条转发管道：重映射、蓝牙侧
 *   路由策略、[KeyDebouncePolicy] 去重全部照常生效——同一按键从多条路径到达时只
 *   会发给手机一次。
 * - 长按连发（repeatCount > 0 的 ACTION_DOWN）不转发也不透传：方控长按通常是
 *   音量连调或拨号，转发连发会让手机播放器连跳多曲；单独吞掉，只转发首按与抬起。
 *
 * ## 已知取舍
 *
 * 声明 STATE_PLAYING 只为"接管媒体键"这一件事；不发布任何元数据，车机仪表上
 * 不会多出一个假冒的媒体卡片。若某车机的 BT/AVRCP 侧也在对同一按键动作（表现为
 * 一次按键跳两首），把设置里的「媒体键路由」从"总是"调到"自动"即可让位。
 */
class SteeringWheelKeyForwarder(
    context: Context,
    private val bridge: IcocaBridge,
    private val commManager: CommManager,
    private val settings: Settings,
) {

    private val appContext: Context = context.applicationContext

    /** 状态收集在主线程：MediaSession 的创建与回调都必须在主线程。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 当前持有的会话；null = 未接管。只在主线程访问。 */
    private var session: android.media.session.MediaSession? = null

    /** 上一次已转发给 CarPlay 的按下键码；其抬起事件要一并吞掉，避免系统再处理一次。 */
    private var carPlayDownForwardedKeyCode: Int? = null

    init {
        // 断连/重连自动跟随：state 每次变化都重算一次接管条件。
        scope.launch {
            bridge.state.collect { refresh() }
        }
        // CarPlay 会话起停同样影响接管条件（模块 C）。
        scope.launch {
            CarPlayRuntime.state.collect { refresh() }
        }
    }

    private fun carPlaySteeringEnabled(): Boolean =
        ModuleCPreferences(appContext).steeringCarPlayMediaEnabled

    /**
     * 按当前条件（ICCOA 会话在线 && 设置开关）创建或释放会话。幂等：
     * 条件没变时不动现有会话。设置页保存后也调用本方法，让开关即时生效，
     * 不必等下一次连接状态变化。
     */
    fun refresh() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return  // framework MediaSession 需要 API 21
        val wantSession = CarPlaySteeringKeyPolicy.shouldTakeOver(
            icocaSessionUp = bridge.isSessionUp,
            carPlaySessionUp = CarPlayRuntime.isMediaSessionActive(),
            steeringWheelMediaKeysEnabled = settings.steeringWheelMediaKeys,
            carPlaySteeringEnabled = carPlaySteeringEnabled(),
        )
        val current = session
        if (wantSession && current == null) {
            createSession()
        } else if (!wantSession && current != null) {
            releaseSession()
        }
    }

    private fun createSession() {
        try {
            val s = android.media.session.MediaSession(appContext, "QPlaySteeringWheel")
            @Suppress("DEPRECATION") // API 26+ 忽略，但 21..25 需要它才会收到媒体键
            s.setFlags(
                android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            s.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = extractKeyEvent(mediaButtonIntent)
                        ?: return super.onMediaButtonEvent(mediaButtonIntent)
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
                        // 长按连发：吞掉，不转发（见类注释「已知取舍」）。
                        return true
                    }
                    val isDown = event.action == KeyEvent.ACTION_DOWN
                    AppLog.i(
                        "SteeringWheel: MediaSession key code=${event.keyCode} " +
                                "action=${if (isDown) "DOWN" else "UP"} src=media-session"
                    )
                    // 模块 C：CarLink 不在线、CarPlay 在线时转 HID media；
                    // CarLink 在线永远走下面原通道，行为不回归。
                    val route = CarPlaySteeringKeyPolicy.route(
                        icocaSessionUp = bridge.isSessionUp,
                        carPlaySessionUp = CarPlayRuntime.isMediaSessionActive(),
                        carPlaySteeringEnabled = carPlaySteeringEnabled(),
                    )
                    if (route == CarPlaySteeringKeyPolicy.Route.CARPLAY) {
                        val command = CarPlaySteeringKeyPolicy.mediaCommandFor(event.keyCode)
                            ?: return super.onMediaButtonEvent(mediaButtonIntent)
                        if (!isDown) {
                            // sendMedia 已含按下+抬起；配对的抬起吞掉，未配对的交回系统。
                            val paired = carPlayDownForwardedKeyCode == event.keyCode
                            if (paired) carPlayDownForwardedKeyCode = null
                            return paired || super.onMediaButtonEvent(mediaButtonIntent)
                        }
                        val sent = CarPlayRuntime.sendMediaKey(command)
                        AppLog.i(
                            "SteeringWheel: CarPlay HID media command=$command sent=$sent"
                        )
                        if (sent) carPlayDownForwardedKeyCode = event.keyCode
                        return sent || super.onMediaButtonEvent(mediaButtonIntent)
                    }
                    val forwarded = commManager.sendKey(event.keyCode, isDown, event.downTime, "media-session")
                    // 已交给手机就吃掉事件；转发失败（未连接等）时交回系统默认处理。
                    return forwarded || super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            // 声明 STATE_PLAYING 让本会话成为"最近活跃媒体会话"，系统据此把方向盘媒体键派给它。
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                                PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
                    )
                    .build()
            )
            s.isActive = true
            session = s
            AppLog.i("SteeringWheel: MediaSession 接管媒体键（投屏中）")
        } catch (t: Throwable) {
            AppLog.w("SteeringWheel: MediaSession 创建失败: $t")
            session = null
        }
    }

    private fun releaseSession() {
        try {
            session?.let {
                it.isActive = false
                it.release()
            }
        } catch (t: Throwable) {
            AppLog.v("SteeringWheel: MediaSession 释放异常: $t")
        }
        session = null
        AppLog.i("SteeringWheel: MediaSession 已释放，媒体键还给系统")
    }

    private fun extractKeyEvent(intent: Intent): KeyEvent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    /** App 进程退出时兜底释放，避免"设置里还开着开关、进程重建后旧会话悬空"。 */
    fun destroy() {
        scope.launch { releaseSession() }
        scope.cancel()
    }
}

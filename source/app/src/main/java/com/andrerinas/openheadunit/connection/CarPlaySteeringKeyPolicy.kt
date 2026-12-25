package com.andrerinas.openheadunit.connection

import android.view.KeyEvent
import com.shilapi.xcertplay.media.MediaCommand

/**
 * 方向盘媒体键路由（纯函数，可单测）：CarLink 与 CarPlay 谁接。
 *
 * 不回归原则：ICCOA/CarLink 会话在线时永远走原 CommManager 通道（重映射、去重、
 * 蓝牙路由全部照旧），哪怕 CarPlay 同时在线；只有 CarLink 不在线、CarPlay 在线
 * 且模块 C 开关打开时，才转 CarPlay HID media。
 */
object CarPlaySteeringKeyPolicy {

    enum class Route { CARLINK, CARPLAY, NONE }

    /**
     * MediaSession 是否该接管媒体键：任一投屏会话在线且总开关打开；
     * 只有 CarPlay 在线时还要求模块 C 的 CarPlay 方控开关打开，
     * 否则不接管、按键留给车机系统。
     */
    fun shouldTakeOver(
        icocaSessionUp: Boolean,
        carPlaySessionUp: Boolean,
        steeringWheelMediaKeysEnabled: Boolean,
        carPlaySteeringEnabled: Boolean,
    ): Boolean {
        if (!steeringWheelMediaKeysEnabled) return false
        if (icocaSessionUp) return true
        return carPlaySessionUp && carPlaySteeringEnabled
    }

    fun route(
        icocaSessionUp: Boolean,
        carPlaySessionUp: Boolean,
        carPlaySteeringEnabled: Boolean,
    ): Route = when {
        icocaSessionUp -> Route.CARLINK
        carPlaySessionUp && carPlaySteeringEnabled -> Route.CARPLAY
        else -> Route.NONE
    }

    /**
     * Android 媒体键 → CarPlay HID media 命令。无对应命令返回 null
     * （音量、快进/快退等不转发，交回系统/车机处理）。
     * STOP 映射 PAUSE：HID media 描述符里没有独立 stop 用法，暂停是最接近的语义。
     */
    fun mediaCommandFor(keyCode: Int): MediaCommand? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT -> MediaCommand.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MediaCommand.PREVIOUS
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK -> MediaCommand.TOGGLE
        KeyEvent.KEYCODE_MEDIA_PLAY -> MediaCommand.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP -> MediaCommand.PAUSE
        else -> null
    }
}

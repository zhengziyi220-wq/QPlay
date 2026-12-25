package com.andrerinas.openheadunit.connection

import android.view.KeyEvent
import com.shilapi.xcertplay.media.MediaCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlaySteeringKeyPolicyTest {

    @Test
    fun `carlink online always wins - no regression`() {
        assertEquals(
            CarPlaySteeringKeyPolicy.Route.CARLINK,
            CarPlaySteeringKeyPolicy.route(
                icocaSessionUp = true,
                carPlaySessionUp = true,
                carPlaySteeringEnabled = true,
            ),
        )
        assertEquals(
            CarPlaySteeringKeyPolicy.Route.CARLINK,
            CarPlaySteeringKeyPolicy.route(
                icocaSessionUp = true,
                carPlaySessionUp = false,
                carPlaySteeringEnabled = false,
            ),
        )
    }

    @Test
    fun `carplay only when carlink down and enabled`() {
        assertEquals(
            CarPlaySteeringKeyPolicy.Route.CARPLAY,
            CarPlaySteeringKeyPolicy.route(
                icocaSessionUp = false,
                carPlaySessionUp = true,
                carPlaySteeringEnabled = true,
            ),
        )
        assertEquals(
            CarPlaySteeringKeyPolicy.Route.NONE,
            CarPlaySteeringKeyPolicy.route(
                icocaSessionUp = false,
                carPlaySessionUp = true,
                carPlaySteeringEnabled = false,
            ),
        )
        assertEquals(
            CarPlaySteeringKeyPolicy.Route.NONE,
            CarPlaySteeringKeyPolicy.route(
                icocaSessionUp = false,
                carPlaySessionUp = false,
                carPlaySteeringEnabled = true,
            ),
        )
    }

    @Test
    fun `takeover follows route and master switch`() {
        // CarLink 在线：与改造前一致，只看总开关。
        assertTrue(
            CarPlaySteeringKeyPolicy.shouldTakeOver(
                icocaSessionUp = true,
                carPlaySessionUp = false,
                steeringWheelMediaKeysEnabled = true,
                carPlaySteeringEnabled = false,
            ),
        )
        assertFalse(
            CarPlaySteeringKeyPolicy.shouldTakeOver(
                icocaSessionUp = true,
                carPlaySessionUp = true,
                steeringWheelMediaKeysEnabled = false,
                carPlaySteeringEnabled = true,
            ),
        )
        // 只有 CarPlay：模块开关关时不接管，按键留给系统。
        assertTrue(
            CarPlaySteeringKeyPolicy.shouldTakeOver(
                icocaSessionUp = false,
                carPlaySessionUp = true,
                steeringWheelMediaKeysEnabled = true,
                carPlaySteeringEnabled = true,
            ),
        )
        assertFalse(
            CarPlaySteeringKeyPolicy.shouldTakeOver(
                icocaSessionUp = false,
                carPlaySessionUp = true,
                steeringWheelMediaKeysEnabled = true,
                carPlaySteeringEnabled = false,
            ),
        )
        assertFalse(
            CarPlaySteeringKeyPolicy.shouldTakeOver(
                icocaSessionUp = false,
                carPlaySessionUp = false,
                steeringWheelMediaKeysEnabled = true,
                carPlaySteeringEnabled = true,
            ),
        )
    }

    @Test
    fun `media key mapping`() {
        assertEquals(
            MediaCommand.NEXT,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_NEXT),
        )
        assertEquals(
            MediaCommand.PREVIOUS,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_PREVIOUS),
        )
        assertEquals(
            MediaCommand.TOGGLE,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        assertEquals(
            MediaCommand.TOGGLE,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_HEADSETHOOK),
        )
        assertEquals(
            MediaCommand.PLAY,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_PLAY),
        )
        assertEquals(
            MediaCommand.PAUSE,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_PAUSE),
        )
        assertEquals(
            MediaCommand.PAUSE,
            CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_STOP),
        )
        // 音量/快进不转发。
        assertNull(CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(CarPlaySteeringKeyPolicy.mediaCommandFor(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
    }
}

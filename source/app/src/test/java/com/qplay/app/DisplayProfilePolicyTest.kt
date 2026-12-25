package com.qplay.app

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayProfilePolicyTest {
    @Test fun legacyBeatsModel() {
        assertEquals(DisplayProfilePolicy.Profile.LEGACY, DisplayProfilePolicy.detect(19, "TS7", null, null))
    }
    @Test fun lowEndModelMatching() {
        for (model in listOf("TS7", "ts7-01", "SC7731E", "SP7731E")) {
            assertEquals(DisplayProfilePolicy.Profile.TS7, DisplayProfilePolicy.detect(27, model, null, null))
        }
    }
    @Test fun genericAndFalsePositive() {
        for (model in listOf(null, "HONG QI", "products7", "ts70")) {
            assertEquals(DisplayProfilePolicy.Profile.GENERIC, DisplayProfilePolicy.detect(28, model, null, null))
        }
    }
    @Test fun displayOnlyValues() {
        assertEquals(60, DisplayProfilePolicy.Profile.GENERIC.fps)
        assertEquals(true, DisplayProfilePolicy.Profile.GENERIC.hevc)
        assertEquals(30, DisplayProfilePolicy.Profile.TS7.fps)
        assertEquals(false, DisplayProfilePolicy.Profile.TS7.hevc)
        assertEquals(30, DisplayProfilePolicy.Profile.LEGACY.fps)
        assertEquals(false, DisplayProfilePolicy.Profile.LEGACY.hevc)
    }
}

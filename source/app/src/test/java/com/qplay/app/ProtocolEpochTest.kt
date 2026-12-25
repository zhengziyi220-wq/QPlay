package com.qplay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolEpochTest {

    @Test
    fun `queued start token invalidated by bump`() {
        val token = ProtocolEpoch.capture()
        assertTrue(ProtocolEpoch.isCurrent(token))
        ProtocolEpoch.bump()
        assertFalse(ProtocolEpoch.isCurrent(token))
        // 切回原协议后的新 start 捕获新世代，不受影响。
        val fresh = ProtocolEpoch.capture()
        assertTrue(ProtocolEpoch.isCurrent(fresh))
    }
}

package com.qplay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InitGenerationGateTest {

    @Test
    fun `old init callback is stale after reinit`() {
        val gate = InitGenerationGate()
        val first = gate.next()
        assertTrue(gate.isCurrent(first))
        // 拆 SDK 重 init：旧回调作废，新回调才是当前世代。
        gate.invalidate()
        assertFalse(gate.isCurrent(first))
        val second = gate.next()
        assertTrue(gate.isCurrent(second))
        assertFalse(gate.isCurrent(first))
    }

    @Test
    fun `invalidate without new init makes pending callback stale`() {
        val gate = InitGenerationGate()
        val pending = gate.next()
        gate.invalidate()
        assertFalse(gate.isCurrent(pending))
    }
}

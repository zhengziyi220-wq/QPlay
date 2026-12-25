package com.andrerinas.openheadunit.carlife

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeSessionGateTest {

    @Test
    fun `disconnect then standby reads inactive immediately`() {
        val gate = CarLifeSessionGate()
        gate.requestStart()
        assertTrue(gate.sessionActive)
        // disconnect 请求当下就清 active：紧接着的 ensureStandby 不早退。
        gate.requestDisconnect()
        assertFalse(gate.sessionActive)
    }

    @Test
    fun `disconnect queued then new start keeps active after teardown`() {
        val gate = CarLifeSessionGate()
        gate.requestStart()
        val disconnectSeq = gate.requestDisconnect()
        // 排队期间切模式同步 acquire + 新 start 请求：旧 disconnect 执行时
        // 照样拆旧会话，但不能把新会话的 active 清掉。
        gate.requestStart()
        assertTrue(gate.sessionActive)
        gate.onTeardownExecuted(disconnectSeq)
        assertTrue(gate.sessionActive)
    }

    @Test
    fun `start then disconnect teardown clears active`() {
        val gate = CarLifeSessionGate()
        val startSeq = gate.requestStart()
        val disconnectSeq = gate.requestDisconnect()
        assertFalse(gate.isLatest(startSeq))
        gate.onTeardownExecuted(disconnectSeq)
        assertFalse(gate.sessionActive)
    }

    @Test
    fun `aborted start only clears its own active`() {
        val gate = CarLifeSessionGate()
        val first = gate.requestStart()
        gate.onStartAborted(first)
        assertFalse(gate.sessionActive)

        val second = gate.requestStart()
        // 旧 start 的失败回调不能清掉新 start 的 active。
        gate.onStartAborted(first)
        assertTrue(gate.sessionActive)
        assertTrue(gate.isLatest(second))
    }
}

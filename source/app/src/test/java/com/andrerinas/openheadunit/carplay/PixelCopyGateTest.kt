package com.andrerinas.openheadunit.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

/** PixelCopy 超时后 bitmap 所有权仲裁：等待方与迟到回调只能有一个赢。 */
class PixelCopyGateTest {

    @Test
    fun `callback first keeps bitmap with waiter`() {
        val gate = PixelCopyGate()
        assertEquals(PixelCopyGate.Decision.KEEP, gate.complete())
        // 超时检查随后到达：结果已完成，仍归等待方。
        assertEquals(PixelCopyGate.Decision.KEEP, gate.abandon())
    }

    @Test
    fun `timeout first transfers bitmap to late callback for recycle`() {
        val gate = PixelCopyGate()
        assertEquals(PixelCopyGate.Decision.TRANSFERRED, gate.abandon())
        // 迟到回调负责回收，等待方不得再碰这块 bitmap。
        assertEquals(PixelCopyGate.Decision.RECYCLE_NOW, gate.complete())
    }
}

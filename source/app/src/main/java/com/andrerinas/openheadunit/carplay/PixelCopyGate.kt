package com.andrerinas.openheadunit.carplay

/**
 * PixelCopy 超时后 bitmap 所有权仲裁（纯状态机，可单测）。
 *
 * 问题：PixelCopy 回调是异步的。等待超时后若直接复用/回收同一 bitmap，
 * 迟到的回调仍会往里写像素，与下一帧的拷贝/编码/回收竞态。
 *
 * 规则：等待方超时调 [abandon]，回调到达调 [complete]，两者只有一个赢：
 *  - 回调先赢（[Decision.KEEP] 给 complete）：等待方仍拥有 bitmap，可正常用。
 *  - 等待方先放弃（[Decision.TRANSFERRED] 给 abandon）：bitmap 所有权转给
 *    回调，等待方必须丢弃引用、不得复用/回收；回调随后拿到
 *    [Decision.RECYCLE_NOW] 并负责回收。
 *  - abandon 时回调其实已完成：返回 [Decision.KEEP]，等待方照常使用结果。
 */
internal class PixelCopyGate {

    enum class Decision { KEEP, TRANSFERRED, RECYCLE_NOW }

    private var state = STATE_PENDING

    /** PixelCopy 回调到达时调用。 */
    @Synchronized
    fun complete(): Decision = when (state) {
        STATE_PENDING -> {
            state = STATE_COMPLETED
            Decision.KEEP
        }
        STATE_ABANDONED -> {
            state = STATE_COMPLETED
            Decision.RECYCLE_NOW
        }
        else -> Decision.KEEP
    }

    /** 等待超时/被中断时调用。 */
    @Synchronized
    fun abandon(): Decision = when (state) {
        STATE_PENDING -> {
            state = STATE_ABANDONED
            Decision.TRANSFERRED
        }
        else -> Decision.KEEP
    }

    private companion object {
        const val STATE_PENDING = 0
        const val STATE_COMPLETED = 1
        const val STATE_ABANDONED = 2
    }
}

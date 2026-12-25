package com.qplay.app

import java.util.concurrent.atomic.AtomicLong

/**
 * 协议/档位世代令牌：切协议、切档位时 [bump]，排队中的 start 在执行时核对。
 *
 * 竞态背景：各 controller 的 start() 都是 post 到自己的调度线程异步执行，
 * 而 stopProtocol 旧实现只停「state.active 为真」的会话——start 还在队列里、
 * 状态还没变 active 时切走协议，stop 被守卫跳过，随后排队的 start 在新协议
 * 下把旧链路拉起来（双跑/抢蓝牙热点）。
 *
 * 用法：start 入口在调用线程 [capture] 当前世代，post 执行时 [isCurrent]
 * 核对；世代已变说明期间切过协议/档位，这次 start 作废。切回原协议后
 * 新的 start 捕获的是新世代，不受影响。
 */
object ProtocolEpoch {
    private val epoch = AtomicLong(0L)

    /** 当前世代（start 入口捕获）。 */
    fun capture(): Long = epoch.get()

    /** 切协议/切档位时调用：让此前排队的所有 start 作废。返回新世代。 */
    fun bump(): Long = epoch.incrementAndGet()

    /** [token] 还是不是当前世代。 */
    fun isCurrent(token: Long): Boolean = epoch.get() == token
}

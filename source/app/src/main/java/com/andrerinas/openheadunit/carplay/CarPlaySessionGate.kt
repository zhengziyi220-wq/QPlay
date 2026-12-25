package com.andrerinas.openheadunit.carplay

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * CarPlay 运行时启停同步门（纯 JVM，可单测）：公平锁串行化 start/stop 主体，
 * 世代号让「意图产生时」与「真正执行时」之间被 stop/新 start 超越的排队任务失效。
 *
 * 背景：start 入口有四条线程（投屏页主线程、手动重连线程、自动重试线程、
 * restartIfRunning 线程），stop 在首页主线程。此前无锁无世代校验（重试线程除外，
 * 且其世代号是在主线程 post 执行时才捕获的）：双 start 互相覆盖 controller 引用
 * 泄漏先起的那台；stop 之后排队的 start/重试又把会话拉起来；旧 controller 的
 * Failed 回调 post 到主线程后才捕获世代号，stop+新 start 之后执行会误杀新会话。
 *
 * 语义：
 * - 同步 start（[beginStart] 传 null）：在锁内递增世代号并返回本轮令牌，
 *   并发调用被锁串行化，后到者负责拆掉先到者的 controller，不泄漏。
 * - 排队 start（重试/重启/异步手动重连）：意图产生时先 [capture] 当前世代号，
 *   执行时把捕获值传给 [beginStart]；期间发生过 stop 或新 start（世代号已变）
 *   就返回 null，调用方直接放弃，不复活已停会话、不拆新会话。
 * - [beginStop] 在拿锁之前就递增世代号：stop 意图一产生，所有排队任务与
 *   旧 controller 的回调立刻失效，不必等锁。真正拆链路时再核对令牌仍为当前
 *   世代——若期间已有更新的 start 接管，这次 stop 已被超越，不许清新会话。
 */
class CarPlaySessionGate {

    /** 公平锁：排队顺序即到达顺序，stop 的拆链路线程不会被后到的 start 插队饿死。 */
    val lock = ReentrantLock(true)

    private val generation = AtomicLong(0L)

    /** 当前世代号（意图产生时捕获，供排队任务执行时核对）。 */
    fun capture(): Long = generation.get()

    /** [token] 是否仍是当前世代（未被 stop/新 start 超越）。 */
    fun isCurrent(token: Long): Boolean = generation.get() == token

    /**
     * 开始一轮会话，必须在持有 [lock] 时调用。
     *
     * @param expectedGeneration 排队意图产生时捕获的世代号；null 表示同步直接启动。
     * @return 本轮会话令牌；排队意图已被超越时返回 null（调用方放弃启动）。
     */
    fun beginStart(expectedGeneration: Long?): Long? {
        check(lock.isHeldByCurrentThread) { "beginStart must hold the gate lock" }
        if (expectedGeneration != null && !isCurrent(expectedGeneration)) return null
        return generation.incrementAndGet()
    }

    /**
     * 产生 stop 意图：立刻递增世代号使排队任务失效，返回 stop 令牌。
     * 不需要持锁——stop 在主线程调用时不能等后台 start 把锁放掉。
     */
    fun beginStop(): Long = generation.incrementAndGet()

    /** 在锁内执行 [block]（start/stop 主体串行化）。 */
    inline fun <T> withLock(block: () -> T): T = lock.withLock(block)

    /**
     * 尝试不等锁地在锁内执行 [block]，且仅当 [token] 仍是当前世代
     * （attachSurface 主线程快路径：锁被后台 start/stop 占着时主线程
     * 不能等——start 可能正等主线程跑开窗任务，互等只能靠超时解）。
     *
     * @return true 已执行；false 世代已过期未执行；null 锁忙未执行，
     *   调用方应转后台排队用 [runIfCurrent]，不要在主线程等锁。
     */
    inline fun tryRunIfCurrent(token: Long, block: () -> Unit): Boolean? {
        if (!lock.tryLock()) return null
        try {
            if (!isCurrent(token)) return false
            block()
            return true
        } finally {
            lock.unlock()
        }
    }

    /**
     * 等锁后在锁内执行 [block]，仅当 [token] 仍是当前世代。
     * 后台线程用（attachSurface 锁忙时排队）：排队期间被 stop/新 start
     * 超越就整条丢弃，不把旧 Surface 挂到新会话/已停会话上。
     *
     * @return 是否已执行。
     */
    inline fun runIfCurrent(token: Long, block: () -> Unit): Boolean {
        lock.lock()
        try {
            if (!isCurrent(token)) return false
            block()
            return true
        } finally {
            lock.unlock()
        }
    }
}

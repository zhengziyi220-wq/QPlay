package com.andrerinas.openheadunit.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CarPlaySessionGateTest {

    @Test fun directStartGetsFreshTokenAndInvalidatesQueuedIntent() {
        val gate = CarPlaySessionGate()
        val queued = gate.capture()
        val token = gate.withLock { gate.beginStart(null) }
        assertNotNull(token)
        assertTrue(gate.isCurrent(token!!))
        // 排队意图在新 start 之后执行：核对不上，放弃。
        assertNull(gate.withLock { gate.beginStart(queued) })
    }

    @Test fun queuedStartRunsWhenNothingIntervened() {
        val gate = CarPlaySessionGate()
        val queued = gate.capture()
        val token = gate.withLock { gate.beginStart(queued) }
        assertNotNull(token)
        assertTrue(gate.isCurrent(token!!))
    }

    @Test fun stopInvalidatesQueuedStartAndRetry() {
        val gate = CarPlaySessionGate()
        val startToken = gate.withLock { gate.beginStart(null) }!!
        val retryQueued = gate.capture()
        val stopToken = gate.beginStop()
        assertFalse(gate.isCurrent(startToken))
        assertTrue(gate.isCurrent(stopToken))
        // stop 后排队的重试/重启执行时被丢弃，不复活会话。
        assertNull(gate.withLock { gate.beginStart(retryQueued) })
    }

    @Test fun stopTokenStaleAfterNewerStart() {
        val gate = CarPlaySessionGate()
        gate.withLock { gate.beginStart(null) }
        val stopToken = gate.beginStop()
        val newToken = gate.withLock { gate.beginStart(null) }!!
        // 迟到的 stop 拆链路核对令牌已过期，不清新会话。
        assertFalse(gate.isCurrent(stopToken))
        assertTrue(gate.isCurrent(newToken))
    }

    @Test fun concurrentStartsSerializeWithoutOverlap() {
        val gate = CarPlaySessionGate()
        val inside = AtomicInteger(0)
        val maxInside = AtomicInteger(0)
        val started = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        repeat(4) {
            pool.execute {
                gate.withLock {
                    val now = inside.incrementAndGet()
                    maxInside.updateAndGet { maxOf(it, now) }
                    assertNotNull(gate.beginStart(null))
                    Thread.sleep(10)
                    started.incrementAndGet()
                    inside.decrementAndGet()
                }
                latch.countDown()
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(4, started.get())
        assertEquals(1, maxInside.get())
    }

    @Test fun tryRunIfCurrentRunsWhenFreeAndDropsStale() {
        val gate = CarPlaySessionGate()
        val token = gate.withLock { gate.beginStart(null) }!!
        var ran = 0
        assertEquals(true, gate.tryRunIfCurrent(token) { ran++ })
        assertEquals(1, ran)
        // 世代过期（stop 后）：不执行，返回 false 而非 null（不是锁忙）。
        gate.beginStop()
        assertEquals(false, gate.tryRunIfCurrent(token) { ran++ })
        assertEquals(1, ran)
    }

    @Test fun tryRunIfCurrentReturnsNullWhenLockBusyWithoutWaiting() {
        val gate = CarPlaySessionGate()
        val token = gate.withLock { gate.beginStart(null) }!!
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            gate.withLock {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        holder.start()
        assertTrue(held.await(10, TimeUnit.SECONDS))
        // 锁被后台占着：try 路径立刻返回 null（主线程不等锁），不执行。
        var ran = false
        val startedNs = System.nanoTime()
        assertNull(gate.tryRunIfCurrent(token) { ran = true })
        assertFalse(ran)
        assertTrue(System.nanoTime() - startedNs < TimeUnit.SECONDS.toNanos(5))
        release.countDown()
        holder.join(10_000)
        assertFalse(holder.isAlive)
    }

    @Test fun runIfCurrentQueuesBehindLockAndDropsWhenSuperseded() {
        val gate = CarPlaySessionGate()
        val token = gate.withLock { gate.beginStart(null) }!!
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            gate.withLock {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        holder.start()
        assertTrue(held.await(10, TimeUnit.SECONDS))
        // 排队期间 stop 超越：拿到锁后核对世代过期，整条丢弃。
        var ran = false
        var result: Boolean? = null
        val queued = Thread { result = gate.runIfCurrent(token) { ran = true } }
        queued.start()
        gate.beginStop()
        release.countDown()
        holder.join(10_000)
        queued.join(10_000)
        assertFalse(ran)
        assertEquals(false, result)

        // 无人超越时排队任务正常执行。
        val token2 = gate.withLock { gate.beginStart(null) }!!
        assertTrue(gate.runIfCurrent(token2) { ran = true })
        assertTrue(ran)
    }
}

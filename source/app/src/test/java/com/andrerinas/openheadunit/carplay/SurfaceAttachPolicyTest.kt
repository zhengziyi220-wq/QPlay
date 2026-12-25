package com.andrerinas.openheadunit.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SurfaceAttachPolicyTest {

    @Test fun discardedLatestIntentReappliesOnRunningSession() {
        // 投屏页 surfaceCreated 的 attach 排队期间新 start 递增世代被丢弃：
        // 它仍是最新意图、新会话在跑、已挂的不是它 → 补挂最新 Surface，不黑屏。
        val intents = LatestAttachIntent<String>()
        intents.record("page-surface", 1920, 720, sequence = 5)
        val reapply = intents.shouldReapply(
            discardedSequence = 5, appliedSequence = 3,
            sessionRunning = true, attachedSurface = null,
        )
        assertEquals("page-surface", reapply?.surface)
        assertEquals(1920, reapply?.width)
    }

    @Test fun noReapplyWhenSessionStopped() {
        // stop 后无新会话：不补挂，不复活已停会话。
        val intents = LatestAttachIntent<String>()
        intents.record("page-surface", 1920, 720, sequence = 5)
        assertNull(
            intents.shouldReapply(
                discardedSequence = 5, appliedSequence = 3,
                sessionRunning = false, attachedSurface = null,
            ),
        )
    }

    @Test fun noReapplyWhenNewerIntentExists() {
        // 已有更新意图（surfaceChanged/新 created）：它自己会执行/补挂，旧的不抢。
        val intents = LatestAttachIntent<String>()
        intents.record("old", 1280, 720, sequence = 5)
        intents.record("new", 1920, 720, sequence = 6)
        assertNull(
            intents.shouldReapply(
                discardedSequence = 5, appliedSequence = 3,
                sessionRunning = true, attachedSurface = null,
            ),
        )
    }

    @Test fun noReapplyWhenAlreadyAppliedOrAttached() {
        val intents = LatestAttachIntent<String>()
        val surface = "page-surface"
        intents.record(surface, 1920, 720, sequence = 5)
        // 已执行过。
        assertNull(
            intents.shouldReapply(
                discardedSequence = 5, appliedSequence = 5,
                sessionRunning = true, attachedSurface = null,
            ),
        )
        // 新 start 快照挂的正是它。
        assertNull(
            intents.shouldReapply(
                discardedSequence = 5, appliedSequence = 3,
                sessionRunning = true, attachedSurface = surface,
            ),
        )
    }

    @Test fun detachIntentReappliesToClearOldSurface() {
        // surfaceDestroyed 的解绑意图被丢弃、新会话还挂着旧 Surface：补摘。
        val intents = LatestAttachIntent<String>()
        intents.record(null, 0, 0, sequence = 7)
        val reapply = intents.shouldReapply(
            discardedSequence = 7, appliedSequence = 5,
            sessionRunning = true, attachedSurface = "destroyed-surface",
        )
        assertEquals(7L, reapply?.sequence)
        assertNull(reapply?.surface)
    }

    @Test fun olderRecordDoesNotOverwriteNewerIntent() {
        // 快照型 start 以旧序号记账，不覆盖快照之后产生的新 attach 意图；
        // 同序号 start 意图覆盖排队的旧 attach（start 的 Surface 更新）。
        val intents = LatestAttachIntent<String>()
        intents.record("new-page", 1920, 720, sequence = 6)
        intents.record("snapshot-old", 1280, 720, sequence = 5)
        assertEquals("new-page", intents.latest()?.surface)
        intents.record("start-surface", 1920, 720, sequence = 6)
        assertEquals("start-surface", intents.latest()?.surface)
    }
}

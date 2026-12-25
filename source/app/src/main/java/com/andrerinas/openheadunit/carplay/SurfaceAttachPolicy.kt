package com.andrerinas.openheadunit.carplay

import java.util.concurrent.atomic.AtomicReference

/**
 * attachSurface 意图追踪与世代丢弃补挂判定（纯 JVM，可单测；接线见 CarPlayRuntime）。
 *
 * 背景：attachSurface 锁忙时排队，排队期间新 start 递增会话世代，排队 attach
 * 被世代门整条丢弃——但它往往正是投屏页当前 Surface（surfaceCreated 时会话
 * 还在启动、锁被 start 占着），新会话 sink 上挂的是 start 快照的旧/空 Surface，
 * 页面黑屏，要退出重进才有画面。修法：每次 attach 意图先记进 [LatestAttachIntent]
 * （序号最大者为最新），排队 attach 被新世代丢弃后，若它仍是最新意图且新会话
 * 已在跑，就把最新 Surface 补挂到新会话 sink 上；stop 后无新会话则不补挂
 * （不复活已停会话），已有更新意图则不补挂（更新的那条自己会执行/补挂）。
 */
class LatestAttachIntent<T> {

    /** 一次 attach 意图：[surface] 为 null 表示解绑（surfaceDestroyed）。 */
    data class Intent<T>(val surface: T?, val width: Int, val height: Int, val sequence: Long)

    private val latest = AtomicReference<Intent<T>?>(null)

    /**
     * 记一笔意图；序号比已记的旧就忽略（快路径越过排队任务时防旧意图覆盖新意图）。
     * 同序号允许覆盖：start 意图以调用时刻的 attach 序号记账，与它之前排队的
     * attach 同号时 start 的 Surface 更新（快照型 start 传的是快照时刻的旧序号，
     * 不会覆盖快照之后产生的新 attach 意图）。
     */
    fun record(surface: T?, width: Int, height: Int, sequence: Long) {
        val intent = Intent(surface, width, height, sequence)
        latest.updateAndGet { current ->
            if (current == null || sequence >= current.sequence) intent else current
        }
    }

    fun latest(): Intent<T>? = latest.get()

    /**
     * 排队 attach（序号 [discardedSequence]）被新世代丢弃后要不要补挂最新意图。
     *
     * - 最新意图不是被丢弃的这条：更新的意图已经产生，它自己会执行或补挂，不抢。
     * - 最新意图已执行过（序号 ≤ [appliedSequence]）：画面已挂上，不重复补。
     * - 会话没在跑（stop 后无新 start）：不补挂，不复活已停会话。
     * - 已挂的正是最新 Surface（新 start 快照就是它）：不用补。
     * 解绑意图（surface=null）同样补：已挂旧 Surface 时要摘掉，免得解码器
     * 继续往已销毁的 Surface 上画。
     */
    fun shouldReapply(
        discardedSequence: Long,
        appliedSequence: Long,
        sessionRunning: Boolean,
        attachedSurface: T?,
    ): Intent<T>? {
        val intent = latest.get() ?: return null
        if (intent.sequence != discardedSequence) return null
        if (intent.sequence <= appliedSequence) return null
        if (!sessionRunning) return null
        if (intent.surface === attachedSurface) return null
        return intent
    }
}

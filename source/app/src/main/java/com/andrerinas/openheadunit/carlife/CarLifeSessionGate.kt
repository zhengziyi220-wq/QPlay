package com.andrerinas.openheadunit.carlife

/**
 * CarLife 会话请求的顺序门（纯逻辑，JVM 单测覆盖；接线见 [CarLifeManager]）。
 *
 * 背景：startConnect/disconnect 都 post 到主线程 handler 串行执行，执行顺序
 * 本来就是请求顺序。但旧实现给 disconnect 加了租约世代守卫：disconnect 排队
 * 期间只要有人同步 acquire 过（切模式时 HomeFragment 同步 acquire 目标模式），
 * 世代就变了，排队的 disconnect 被当成「旧 teardown」整段跳过——sessionActive
 * 永不清、旧链路不拆，切回无线时 ensureStandby 看到 sessionActive 还早退，
 * 待机监听永远挂不上。
 *
 * 这里只记请求顺序，不拿租约世代当 teardown 的生杀判据：
 * - 请求当下就同步翻 [sessionActive]（start→true，disconnect→false），
 *   紧接着的 ensureStandby 读到的是最新意图，不会被排队中的旧状态骗早退。
 * - teardown 执行时永远拆（它排在它之前的 start 后面、它之后的 start 前面，
 *   拆的正是该拆的那场）；拆完 sessionActive 只在「之后没有新的 start 请求」
 *   时才清，新的 start 已经把 active 置 true 就保持，等它执行时接手。
 * - start 执行失败（世代作废/租约被占）只清自己那次的 active，不清更新的请求。
 */
class CarLifeSessionGate {

    private var seq = 0L
    private var latestIsStart = false

    @Volatile
    var sessionActive: Boolean = false
        private set

    /** 记一次 start 请求，返回它的序号。同步置 active。 */
    @Synchronized
    fun requestStart(): Long {
        seq++
        latestIsStart = true
        sessionActive = true
        return seq
    }

    /** 记一次 disconnect 请求，返回它的序号。同步清 active。 */
    @Synchronized
    fun requestDisconnect(): Long {
        seq++
        latestIsStart = false
        sessionActive = false
        return seq
    }

    /** [requestSeq] 还是不是最近一次请求（之后没人改过主意）。 */
    @Synchronized
    fun isLatest(requestSeq: Long): Boolean = requestSeq == seq

    /**
     * disconnect 的 teardown 真正执行完了：之后有新的 start 请求排着就保持
     * active（新会话马上接手），否则清掉。
     */
    @Synchronized
    fun onTeardownExecuted(disconnectSeq: Long) {
        sessionActive = disconnectSeq != seq && latestIsStart
    }

    /** start 执行时发现起不了（作废/被占）：只清自己那次，更新的请求不动。 */
    @Synchronized
    fun onStartAborted(startSeq: Long) {
        if (startSeq == seq) {
            latestIsStart = false
            sessionActive = false
        }
    }
}

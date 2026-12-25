package com.andrerinas.openheadunit.app

/**
 * 「开机自动进入 CarPlay」（偏好 autoEnterCarPlay，默认关）的判定。纯逻辑、无 Android 依赖，
 * 由 JVM 单元测试覆盖；读偏好 / 拉起投屏页的接线见 [AutoEnterCarPlay] 与 [BootCompleteReceiver]。
 *
 * 为什么默认关：开机直接抢前台会和原车系统桌面 / 原厂投屏抢画面，没在用 CarPlay 的车主
 * （上次模式不是 CarPlay 时本来就不进）以及只想偶尔用的人都会被打扰；与 HiCar
 * 「开机自动打开」（BootStart，同样默认关）保持一致，用户在设置里主动开才生效。
 *
 * 触发源只沿用 [BootCompleteReceiver] 已经在监听的开机 / ACC 广播（清单里同一组 action），
 * 不新增任何车厂私有广播猜测。红旗 H5 原包只听 BOOT_COMPLETED 拉主界面、无 ACC 广播，
 * 所以这里的 ACC 覆盖面就是现有各厂 ACC action 的覆盖面，H5 上实际靠 BOOT_COMPLETED。
 */
object AutoEnterCarPlayPolicy {

    /** 上次模式的持久化值（ProjectionMode.CARPLAY.name，存 Settings 的 "projection_mode"）。 */
    const val CARPLAY_MODE_NAME = "CARPLAY"

    /**
     * 同一次开机 / 点火里广播往往连发几条（LOCKED_BOOT_COMPLETED → BOOT_COMPLETED →
     * USER_UNLOCKED，或 ACC 与 BOOT 先后到），这段时间内只进一次。与 AutoStartUiPolicy
     * 的 UI 拉起冷却同为 60 秒。
     */
    const val DUPLICATE_WINDOW_MS = 60_000L

    /**
     * 系统刚启动不久就收到开机广播，才算真冷启动、才记 boot-loop strike（见
     * [com.andrerinas.openheadunit.aap.BootLoopPolicy]）。熄火不关机的车机点火时重发
     * BOOT_COMPLETED 时系统已运行很久，那不是系统崩溃重启，不能记 strike——否则每次点火
     * 记一笔、又没有新进程来清，几次点火后就被误判成 boot loop 暂停。阈值与 HiCar
     * BootStartPolicy.FRESH_BOOT_LIMIT_MS 一致。
     */
    const val FRESH_BOOT_LIMIT_MS = 5 * 60_000L

    /** 与 BootLoopPolicy.STRIKES_BEFORE_PAUSE 一致：连着几次短命开机后暂停自动进入。 */
    const val STRIKES_BEFORE_PAUSE = 3

    enum class Trigger {
        /** 冷启动 / 快速开机 / 解锁后补发。 */
        BOOT,

        /** ACC 点火唤醒（各厂私有 action，均为现有已监听的）。 */
        ACC_WAKE,

        /** 不是开机 / ACC 广播。 */
        OTHER,
    }

    enum class Reason {
        ENTER,
        DISABLED,
        LAST_MODE_NOT_CARPLAY,
        NOT_BOOT_OR_ACC,
        LOCKED,
        BOOT_LOOP_PAUSED,
        DUPLICATE,
    }

    data class Decision(
        val enter: Boolean,
        val reason: Reason,
        val trigger: Trigger,
        /**
         * 本次进入要不要记一笔 boot-loop strike：只有真冷启动才记。清理由 AapService
         * 活满 BootLoopPolicy.HEALTHY_RUN_MS 后做（接线方进入时确保它以普通保活方式起来）。
         */
        val takeBootLoopStrike: Boolean = false,
    )

    // 与 AndroidManifest 里 BootCompleteReceiver 的 intent-filter 一一对应，改一处要改两处。
    private val BOOT_ACTIONS = setOf(
        "android.intent.action.BOOT_COMPLETED",
        "android.intent.action.LOCKED_BOOT_COMPLETED",
        "android.intent.action.USER_UNLOCKED",
        "android.intent.action.QUICKBOOT_POWERON",
        "com.htc.intent.action.QUICKBOOT_POWERON",
        "com.mediatek.intent.action.QUICKBOOT_POWERON",
        "com.mediatek.intent.action.BOOT_IPO",
    )

    private val ACC_ACTIONS = setOf(
        // FYT / GLSX 车机 ACC 点火唤醒
        "com.fyt.boot.ACCON",
        "com.glsx.boot.ACCON",
        "android.intent.action.ACTION_MT_COMMAND_SLEEP_OUT",
        // Microntek / MTCD / PX3 车机 ACC 唤醒
        "com.cayboy.action.ACC_ON",
        "com.carboy.action.ACC_ON",
    )

    /** BootCompleteReceiver 监听的全部 action（单一出处，避免接收器与判定各存一份漂移）。 */
    val ALL_ACTIONS: Set<String> = BOOT_ACTIONS + ACC_ACTIONS

    fun triggerOf(action: String?): Trigger = when (action) {
        in BOOT_ACTIONS -> Trigger.BOOT
        in ACC_ACTIONS -> Trigger.ACC_WAKE
        else -> Trigger.OTHER
    }

    /**
     * @param enabled 偏好 autoEnterCarPlay（默认关）。
     * @param lastModeName 上次模式持久化值（ProjectionMode.current().name）；读不到传 null。
     * @param action 本次广播 action。
     * @param userUnlocked 用户已解锁（未解锁时凭据加密存储里的上次模式读不到，
     *        等 USER_UNLOCKED 补发再判，与现有 BootCompleteReceiver 的处理一致）。
     * @param bootLoopStrikes 现有 boot-loop strike 数（Settings.getBootLoopStrikes）。
     * @param nowElapsedMs SystemClock.elapsedRealtime()。
     * @param bootCount Settings.Global.BOOT_COUNT，读不到传 -1。
     * @param lastLaunchElapsedMs 上次自动进入时的 elapsedRealtime，从未进过传 null。
     * @param lastLaunchBootCount 上次自动进入时的 BOOT_COUNT，读不到传 -1。
     */
    fun decide(
        enabled: Boolean,
        lastModeName: String?,
        action: String?,
        userUnlocked: Boolean,
        bootLoopStrikes: Int,
        nowElapsedMs: Long,
        bootCount: Int,
        lastLaunchElapsedMs: Long?,
        lastLaunchBootCount: Int,
    ): Decision {
        val trigger = triggerOf(action)
        fun no(reason: Reason) = Decision(enter = false, reason = reason, trigger = trigger)

        if (!enabled) return no(Reason.DISABLED)
        if (trigger == Trigger.OTHER) return no(Reason.NOT_BOOT_OR_ACC)
        if (!userUnlocked) return no(Reason.LOCKED)
        if (lastModeName != CARPLAY_MODE_NAME) return no(Reason.LAST_MODE_NOT_CARPLAY)
        // 自动进入若把系统带崩，冷启动会一轮轮重演；与无线自启同一套 strike 计数，
        // 攒满就暂停自动进入、回落到原有自启行为，用户手动打开应用即清零。
        if (bootLoopStrikes >= STRIKES_BEFORE_PAUSE) return no(Reason.BOOT_LOOP_PAUSED)
        if (isDuplicate(nowElapsedMs, bootCount, lastLaunchElapsedMs, lastLaunchBootCount)) {
            return no(Reason.DUPLICATE)
        }
        return Decision(
            enter = true,
            reason = Reason.ENTER,
            trigger = trigger,
            takeBootLoopStrike = trigger == Trigger.BOOT && nowElapsedMs < FRESH_BOOT_LIMIT_MS,
        )
    }

    /**
     * 上次自动进入是不是同一次开机 / 点火里的重复广播。
     *
     * BOOT_COUNT 两边都读得到时以它为准：不同开机次数必然不是重复（哪怕 elapsedRealtime
     * 撞在冷却窗内，那是快速重启）；同一次开机内再看冷却窗，ACC 熄火再点火通常已过窗。
     * BOOT_COUNT 读不到时退回只看 elapsedRealtime 差；差为负说明中间重启过（elapsed 归零），
     * 不是重复。
     */
    fun isDuplicate(
        nowElapsedMs: Long,
        bootCount: Int,
        lastLaunchElapsedMs: Long?,
        lastLaunchBootCount: Int,
    ): Boolean {
        val last = lastLaunchElapsedMs ?: return false
        if (bootCount >= 0 && lastLaunchBootCount >= 0 && bootCount != lastLaunchBootCount) {
            return false
        }
        val since = nowElapsedMs - last
        return since in 0 until DUPLICATE_WINDOW_MS
    }
}

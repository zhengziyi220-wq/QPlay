package com.qplay.diagnostics

import android.content.Context

/**
 * 10 分钟只读诊断会话。
 *
 * 用途：用户复现问题前点一次「开始诊断」，接下来 10 分钟内本地加强采集
 * （NCM 抓帧强制打开、受同一大小上限约束），到点自动结束，不需要记得关。
 *
 * 「只读」口径（硬约束）：
 * - 会话本身不向手机发任何数据：不发 iAP2 消息、不发 AirPlay 命令、不上传日志。
 * - 会话期间抑制车辆信号上报（VehicleStatusUpdate 不发出，见
 *   SuppressingVehicleStatusProvider 的接线），保证诊断窗口内没有「诊断功能
 *   自己产生」的手机向流量，抓帧里看到的都是正常业务流量。
 * - 方向盘键、触摸等用户操作不受影响（那是用户行为，不是诊断流量）。
 *
 * 状态存 [ModuleCPreferences.diagnosticSessionStartedAtMs]，进程被杀重启后
 * 仍按原开始时刻算剩余/过期，不会无限延长。
 */
object DiagnosticSessionManager {

    const val SESSION_DURATION_MS: Long = 10 * 60 * 1000L

    @Volatile
    private var prefs: ModuleCPreferences? = null

    /** 幂等初始化；AppLog.init / ModuleCDiagnostics.init 调用。 */
    fun init(context: Context) {
        if (prefs == null) {
            prefs = ModuleCPreferences(context.applicationContext)
        }
    }

    /** 开始（或重新开始）10 分钟会话。返回到期时刻 epoch ms。 */
    fun start(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        init(context)
        prefs?.diagnosticSessionStartedAtMs = nowMs
        return nowMs + SESSION_DURATION_MS
    }

    fun stop(context: Context) {
        init(context)
        prefs?.diagnosticSessionStartedAtMs = 0L
    }

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        DiagnosticSessionPolicy.isActive(startedAtMs(), nowMs)

    /** 剩余毫秒；无会话/已过期返回 0。 */
    fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long =
        DiagnosticSessionPolicy.remainingMs(startedAtMs(), nowMs)

    fun startedAtMs(): Long = prefs?.diagnosticSessionStartedAtMs ?: 0L

    /** 给设置 UI / 诊断报表的一行状态。 */
    fun summary(nowMs: Long = System.currentTimeMillis()): String {
        val remaining = remainingMs(nowMs)
        return if (remaining > 0) {
            "diagnosticSession=active remainingMs=$remaining"
        } else {
            "diagnosticSession=inactive"
        }
    }
}

/** 会话过期判定（纯函数，可单测）。时钟回拨（now < start）按未开始处理，不误判活跃。 */
object DiagnosticSessionPolicy {

    fun isActive(startedAtMs: Long, nowMs: Long): Boolean =
        remainingMs(startedAtMs, nowMs) > 0

    fun remainingMs(startedAtMs: Long, nowMs: Long): Long {
        if (startedAtMs <= 0L || nowMs < startedAtMs) return 0L
        val elapsed = nowMs - startedAtMs
        val remaining = DiagnosticSessionManager.SESSION_DURATION_MS - elapsed
        return if (remaining > 0) remaining else 0L
    }
}

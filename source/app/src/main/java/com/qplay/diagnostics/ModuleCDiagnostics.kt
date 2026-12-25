package com.qplay.diagnostics

import android.content.Context
import java.io.File

/**
 * 模块 C 诊断门面：给协调者整合设置 UI / 诊断页的统一入口。
 *
 * - [init] 在 AppLog.init 里已调用，UI 不必重复调（幂等）。
 * - 设置开关读写走 [ModuleCPreferences]；文案见 [ModuleCSettingText]。
 * - 诊断会话按钮调 [startDiagnosticSession] / [stopDiagnosticSession]，
 *   状态文案用 [diagnosticSessionSummary]；会话只本地采集，不向手机发数据、不上传。
 * - 抓帧文件路径用 [ncmDumpExportDirectory] / [lastNcmDumpFile] 显示或分享。
 */
object ModuleCDiagnostics {

    fun init(context: Context) {
        val app = context.applicationContext
        DiagnosticSessionManager.init(app)
        NcmDumpRecorder.init(app)
        val prefs = ModuleCPreferences(app)
        LogRotationPolicy.update(prefs.logMaxTotalMb, prefs.logMaxFiles)
    }

    fun startDiagnosticSession(context: Context): Long {
        init(context)
        return DiagnosticSessionManager.start(context)
    }

    fun stopDiagnosticSession(context: Context) {
        DiagnosticSessionManager.stop(context)
    }

    fun isDiagnosticSessionActive(): Boolean = DiagnosticSessionManager.isActive()

    fun diagnosticSessionSummary(): String = DiagnosticSessionManager.summary()

    fun ncmDumpExportDirectory(context: Context): File =
        NcmDumpRecorder.exportDirectory(context)

    fun lastNcmDumpFile(): File? = NcmDumpRecorder.lastDumpFile()

    /** 诊断报表/设置页可直接拼的一段状态（不含任何凭据与帧内容）。 */
    fun summary(): String = buildString {
        appendLine(DiagnosticSessionManager.summary())
        appendLine(NcmDumpRecorder.summary())
        appendLine(LogDropCounters.snapshot().summary())
        val limits = LogRotationPolicy.current
        append(
            "logRotation maxTotalBytes=${limits.maxTotalBytes} maxFiles=${limits.maxFiles} " +
                "maxSingleFileBytes=${limits.maxSingleFileBytes}",
        )
    }
}

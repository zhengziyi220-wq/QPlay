package com.qplay.diagnostics

import java.util.concurrent.atomic.AtomicLong

/**
 * 日志丢失计数（进程内累计，不落盘、不上传）。
 *
 * 以前三条丢弃路径全是静默的：AppLog 文件队列满时丢最旧行（只在文件里插一行标记，
 * 导出报表看不到总数）、DiagnosticJournal 队列满丢行、内存环形缓冲满淘汰旧行。
 * 排查「日志里为什么没有断连那一刻」时，先看这几个计数就知道是没记还是被丢了。
 */
object LogDropCounters {
    /** AppLog 文件写队列满、丢掉的最旧行数。 */
    val appLogFileDropped = AtomicLong(0)

    /** DiagnosticJournal 待写队列满、丢掉的行数。 */
    val journalQueueDropped = AtomicLong(0)

    /** DiagnosticJournal 内存环形缓冲满、淘汰的最旧行数。 */
    val journalRingEvicted = AtomicLong(0)

    /** NCM 抓帧队列满或文件写满后丢掉的帧数（见 NcmDumpRecorder）。 */
    val ncmDumpDroppedFrames = AtomicLong(0)

    data class Snapshot(
        val appLogFileDropped: Long,
        val journalQueueDropped: Long,
        val journalRingEvicted: Long,
        val ncmDumpDroppedFrames: Long,
    ) {
        val totalLogLinesDropped: Long
            get() = appLogFileDropped + journalQueueDropped + journalRingEvicted

        fun summary(): String =
            "logDropped appLogFile=$appLogFileDropped journalQueue=$journalQueueDropped " +
                "journalRingEvicted=$journalRingEvicted ncmDumpDroppedFrames=$ncmDumpDroppedFrames"
    }

    fun snapshot(): Snapshot = Snapshot(
        appLogFileDropped = appLogFileDropped.get(),
        journalQueueDropped = journalQueueDropped.get(),
        journalRingEvicted = journalRingEvicted.get(),
        ncmDumpDroppedFrames = ncmDumpDroppedFrames.get(),
    )

    /** 仅供单测/诊断会话开始时清零基准；生产代码不要随手调（会抹掉累计证据）。 */
    fun resetForTest() {
        appLogFileDropped.set(0)
        journalQueueDropped.set(0)
        journalRingEvicted.set(0)
        ncmDumpDroppedFrames.set(0)
    }
}

/**
 * 日志轮转上限的当前生效值（纯策略 + 进程内持有者）。
 *
 * 默认值与改造前一致（总量 20MB / 5 个文件 / 单文件 10MB），用户在设置里改了
 * [ModuleCPreferences.logMaxTotalMb] / [ModuleCPreferences.logMaxFiles] 后，
 * 下一次 AppLog.init 把新值装进来，LogFilesHelper.rotateLogs 与 AppLog 文件
 * logger 都读这里，不再各自写死。
 */
object LogRotationPolicy {

    data class Limits(
        val maxTotalBytes: Long,
        val maxFiles: Int,
        val maxSingleFileBytes: Long,
    )

    val DEFAULT_LIMITS: Limits = limitsFor(
        maxTotalMb = ModuleCPreferences.DEFAULT_LOG_MAX_TOTAL_MB,
        maxFiles = ModuleCPreferences.DEFAULT_LOG_MAX_FILES,
    )

    @Volatile
    var current: Limits = DEFAULT_LIMITS
        private set

    fun update(maxTotalMb: Int, maxFiles: Int): Limits =
        limitsFor(maxTotalMb, maxFiles).also { current = it }

    /**
     * 单文件上限 = min(10MB, 总量/2)：总量调小到 5MB 时单文件不能还是 10MB，
     * 否则一个文件就超总量、轮转永远删不干净；总量调大时单文件仍封顶 10MB，
     * 保证至少能留两个文件（当前 + 上一个）。
     */
    fun limitsFor(maxTotalMb: Int, maxFiles: Int): Limits {
        val totalMb = ModuleCPolicy.clampLogMaxTotalMb(maxTotalMb)
        val files = ModuleCPolicy.clampLogMaxFiles(maxFiles)
        val totalBytes = totalMb.toLong() * 1024 * 1024
        return Limits(
            maxTotalBytes = totalBytes,
            maxFiles = files,
            maxSingleFileBytes = minOf(MAX_SINGLE_FILE_BYTES, totalBytes / 2),
        )
    }

    const val MAX_SINGLE_FILE_BYTES: Long = 10L * 1024 * 1024
}

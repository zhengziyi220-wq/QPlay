package com.qplay.app

import android.content.Context
import android.os.Build
import android.util.Log
import com.andrerinas.openheadunit.utils.DiagnosticJournal
import com.andrerinas.openheadunit.utils.DiagnosticReportRedactor

/**
 * QR export is deliberately narrower than the existing full diagnostics export.
 * It never serializes free-form journal lines, crash reports, identifiers or network/protocol data.
 */
object QrDiagnosticSnapshot {
    private val journalPrefix = Regex("^\\d+ \\[([2-7])] ")

    internal fun severityCounts(lines: List<String>): Map<Int, Int> {
        val counts = mutableMapOf<Int, Int>()
        for (line in lines) {
            val priority = journalPrefix.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            counts[priority] = (counts[priority] ?: 0) + 1
        }
        return counts.toMap()
    }

    private fun field(value: String?): String {
        val clean = value.orEmpty().take(120).map { if (it.isISOControl()) ' ' else it }.joinToString("")
        return DiagnosticReportRedactor.redact(clean, "", "").orEmpty().ifBlank { "-" }
    }

    @Suppress("DEPRECATION")
    fun build(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val abis = if (Build.VERSION.SDK_INT >= 21) Build.SUPPORTED_ABIS.joinToString(",") else
            listOf(Build.CPU_ABI, Build.CPU_ABI2).joinToString(",")
        val counts = severityCounts(DiagnosticJournal.recentSnapshot())
        return buildString {
            appendLine("QPlay · offline diagnostic summary")
            appendLine("Version: ${field(info.versionName)} ($code)")
            appendLine("Android: ${field(Build.VERSION.RELEASE)} (API ${Build.VERSION.SDK_INT})")
            appendLine("Manufacturer: ${field(Build.MANUFACTURER)}")
            appendLine("Model: ${field(Build.MODEL)}")
            appendLine("ABI: ${field(abis)}")
            appendLine("Recent in-memory journal severity counts:")
            appendLine("Verbose=${counts[Log.VERBOSE] ?: 0} Debug=${counts[Log.DEBUG] ?: 0}")
            appendLine("Info=${counts[Log.INFO] ?: 0} Warn=${counts[Log.WARN] ?: 0}")
            appendLine("Error=${counts[Log.ERROR] ?: 0} Assert=${counts[Log.ASSERT] ?: 0}")
            appendLine("Raw log text, crash stacks, credentials and protocol data are not exported.")
        }
    }
}

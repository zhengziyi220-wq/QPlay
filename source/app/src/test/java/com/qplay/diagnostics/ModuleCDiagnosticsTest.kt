package com.qplay.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleCDiagnosticsTest {

    @Test
    fun `preference clamps`() {
        assertEquals(4, ModuleCPolicy.clampNcmDumpMaxMb(0))
        assertEquals(32, ModuleCPolicy.clampNcmDumpMaxMb(32))
        assertEquals(256, ModuleCPolicy.clampNcmDumpMaxMb(10_000))
        assertEquals(5, ModuleCPolicy.clampLogMaxTotalMb(1))
        assertEquals(100, ModuleCPolicy.clampLogMaxTotalMb(500))
        assertEquals(2, ModuleCPolicy.clampLogMaxFiles(0))
        assertEquals(20, ModuleCPolicy.clampLogMaxFiles(99))
    }

    @Test
    fun `defaults match documented values`() {
        assertFalse(ModuleCPreferences.DEFAULT_VEHICLE_STATUS_ENABLED)
        // GPS 填充是车辆信号子开关：出厂默认与车辆信号一致为关。
        assertFalse(ModuleCPreferences.DEFAULT_VEHICLE_GPS_SPEED_FALLBACK_ENABLED)
        assertTrue(ModuleCPreferences.DEFAULT_STEERING_CARPLAY_MEDIA_ENABLED)
        assertFalse(ModuleCPreferences.DEFAULT_NCM_DUMP_ENABLED)
        assertEquals(32, ModuleCPreferences.DEFAULT_NCM_DUMP_MAX_MB)
        assertEquals(20, ModuleCPreferences.DEFAULT_LOG_MAX_TOTAL_MB)
        assertEquals(5, ModuleCPreferences.DEFAULT_LOG_MAX_FILES)
        // 文案表与键一一对应，协调者整合 UI 时不漏项。
        assertEquals(7, ModuleCSettingText.entries.size)
        assertEquals(
            ModuleCSettingText.entries.map { it.key }.toSet().size,
            ModuleCSettingText.entries.size,
        )
    }

    @Test
    fun `log rotation limits derive single file cap`() {
        val defaults = LogRotationPolicy.limitsFor(20, 5)
        assertEquals(20L * 1024 * 1024, defaults.maxTotalBytes)
        assertEquals(5, defaults.maxFiles)
        assertEquals(10L * 1024 * 1024, defaults.maxSingleFileBytes)
        assertEquals(LogRotationPolicy.DEFAULT_LIMITS, defaults)

        // 总量调小：单文件 = 总量/2，保证至少留两个文件、轮转删得干净。
        val small = LogRotationPolicy.limitsFor(5, 5)
        assertEquals(5L * 1024 * 1024 / 2, small.maxSingleFileBytes)

        // 总量调大：单文件仍封顶 10MB。
        val large = LogRotationPolicy.limitsFor(100, 20)
        assertEquals(10L * 1024 * 1024, large.maxSingleFileBytes)
        assertEquals(20, large.maxFiles)
    }

    @Test
    fun `diagnostic session expires after ten minutes`() {
        val start = 1_000_000L
        assertTrue(DiagnosticSessionPolicy.isActive(start, start))
        assertTrue(
            DiagnosticSessionPolicy.isActive(
                start,
                start + DiagnosticSessionManager.SESSION_DURATION_MS - 1,
            ),
        )
        assertFalse(
            DiagnosticSessionPolicy.isActive(
                start,
                start + DiagnosticSessionManager.SESSION_DURATION_MS,
            ),
        )
        assertEquals(
            DiagnosticSessionManager.SESSION_DURATION_MS,
            DiagnosticSessionPolicy.remainingMs(start, start),
        )
        assertEquals(0L, DiagnosticSessionPolicy.remainingMs(0L, start))
        // 时钟回拨不误判活跃。
        assertFalse(DiagnosticSessionPolicy.isActive(start, start - 1))
    }

    @Test
    fun `ncm dump capture gate`() {
        assertFalse(NcmDumpPolicy.shouldCapture(dumpEnabled = false, diagnosticSessionActive = false))
        assertTrue(NcmDumpPolicy.shouldCapture(dumpEnabled = true, diagnosticSessionActive = false))
        assertTrue(NcmDumpPolicy.shouldCapture(dumpEnabled = false, diagnosticSessionActive = true))
        assertTrue(NcmDumpPolicy.fileName(0L).startsWith("ncm_dump_"))
        assertTrue(NcmDumpPolicy.fileName(0L).endsWith(".pcapng"))
    }

    @Test
    fun `pcapng blocks are well formed`() {
        val header = PcapNgEncoder.fileHeader()
        // SHB type 0x0A0D0D0A 小端存储，块长自洽（头尾长度一致）。
        assertEquals(0x0A, header[0].toInt() and 0xFF)
        assertEquals(0x0D, header[1].toInt() and 0xFF)
        val shbLength = readU32Le(header, 4)
        assertEquals(shbLength, readU32Le(header, shbLength - 4))
        assertEquals(32, shbLength) // 12 框架 + 20 body（magic4+版本4+section长度8+end-of-options4）
        // 两个 IDB 紧随其后。
        assertEquals(1, readU32Le(header, shbLength))

        val frame = ByteArray(60) { it.toByte() }
        val packet = PcapNgEncoder.enhancedPacket(
            PcapNgEncoder.INTERFACE_RX,
            timestampMicros = 1_700_000_000_000_000L,
            frame = frame,
        )
        assertEquals(6, readU32Le(packet, 0)) // EPB
        val total = readU32Le(packet, 4)
        assertEquals(packet.size, total)
        assertEquals(total, readU32Le(packet, total - 4))
        assertEquals(PcapNgEncoder.INTERFACE_RX, readU32Le(packet, 8))
        assertEquals(60, readU32Le(packet, 20)) // captured length
        assertEquals(60, readU32Le(packet, 24)) // packet length
        // 帧数据原样跟在 28 字节头之后。
        assertTrue(frame.contentEquals(packet.copyOfRange(28, 28 + 60)))
    }

    @Test
    fun `pcapng truncates oversized frame to snaplen`() {
        val frame = ByteArray(PcapNgEncoder.SNAPLEN + 100)
        val packet = PcapNgEncoder.enhancedPacket(0, 0L, frame)
        assertEquals(PcapNgEncoder.SNAPLEN, readU32Le(packet, 20))
        assertEquals(frame.size, readU32Le(packet, 24))
    }

    @Test
    fun `drop counters snapshot`() {
        LogDropCounters.resetForTest()
        LogDropCounters.appLogFileDropped.addAndGet(3)
        LogDropCounters.journalQueueDropped.addAndGet(2)
        LogDropCounters.journalRingEvicted.addAndGet(5)
        LogDropCounters.ncmDumpDroppedFrames.addAndGet(7)
        val snapshot = LogDropCounters.snapshot()
        assertEquals(10L, snapshot.totalLogLinesDropped)
        assertEquals(7L, snapshot.ncmDumpDroppedFrames)
        LogDropCounters.resetForTest()
    }

    private fun readU32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    @Test
    fun `gps speed fallback follows vehicle status default`() {
        // 未显式设置时默认值随车辆信号走；有效值两者都开才算。
        assertFalse(ModuleCPolicy.gpsSpeedFallbackDefault(vehicleStatusEnabled = false))
        assertTrue(ModuleCPolicy.gpsSpeedFallbackDefault(vehicleStatusEnabled = true))
        assertFalse(ModuleCPolicy.gpsSpeedEffective(false, true))
        assertFalse(ModuleCPolicy.gpsSpeedEffective(true, false))
        assertTrue(ModuleCPolicy.gpsSpeedEffective(true, true))
    }
}

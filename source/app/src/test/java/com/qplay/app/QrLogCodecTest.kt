package com.qplay.app

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Random
import java.util.zip.Inflater

class QrLogCodecTest {
    private fun decode(codes: List<String>): String {
        val records = codes.map { it.split(':') }.sortedBy { it[3].toInt() }
        assertTrue(records.all { it.size == 5 && it[0] == "QP2" && it[1] == records.first()[1] })
        assertTrue(records.all { it[2].toInt() == records.size && it[4].length <= QrLogCodec.MAX_CHUNK_CHARS })
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var bits = 0
        var buffer = 0
        val raw = ArrayList<Byte>()
        for (c in records.joinToString("") { it[4] }) {
            buffer = (buffer shl 5) or alphabet.indexOf(c)
            bits += 5
            if (bits >= 8) {
                bits -= 8
                raw.add((buffer ushr bits).toByte())
            }
        }
        val compressed = raw.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(compressed).joinToString("") { "%02X".format(it.toInt() and 255) }
        assertEquals(records.first()[1], hash)
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            val out = ByteArray(QrLogCodec.MAX_REPORT_BYTES + 1)
            val n = inflater.inflate(out)
            assertTrue(inflater.finished())
            String(out, 0, n, Charsets.UTF_8)
        } finally {
            inflater.end()
        }
    }

    @Test fun roundTripUnicodeAndMultipart() {
        val text = "版本 🛠 你好\n" + buildString {
            val rng = Random(7)
            repeat(4500) { append((' '.code + rng.nextInt(95)).toChar()) }
        }
        val chunks = QrLogCodec.encode(text)
        assertTrue(chunks.size > 1)
        assertEquals(text, decode(chunks.reversed()))
        assertTrue(chunks.all { !it.contains("://") })
    }

    @Test fun limitsAndStableIdentifiers() {
        assertTrue(QrLogCodec.encode("").isEmpty())
        assertTrue(QrLogCodec.encode("汉".repeat(QrLogCodec.MAX_REPORT_BYTES / 3 + 1)).isEmpty())
        val text = "A".repeat(QrLogCodec.MAX_REPORT_BYTES)
        assertEquals(text, decode(QrLogCodec.encode(text)))
        assertEquals(QrLogCodec.encode(text), QrLogCodec.encode(text))
        assertNotEquals(QrLogCodec.encode("A")[0].split(':')[1], QrLogCodec.encode("B")[0].split(':')[1])
    }

    @Test fun journalSummaryCountsOnlySeverity() {
        assertEquals(mapOf(4 to 2, 6 to 1), QrDiagnosticSnapshot.severityCounts(listOf(
            "123 [4] token=synthetic-secret", "124 [6] synthetic failure",
            "125 [4] synthetic info", "not a log entry", "126 [8] invalid"
        )))
    }
}

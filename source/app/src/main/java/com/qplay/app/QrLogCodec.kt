package com.qplay.app

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Offline diagnostic report transport, adapted from upstream QPlay 0.9.7.
 * QP2 is intentionally plain text: a scanner cannot navigate to an external site.
 * The SHA-256 identifier prevents accidentally mixing reports; it is not authentication.
 */
object QrLogCodec {
    const val MAX_REPORT_BYTES = 48 * 1024
    const val MAX_CHUNK_CHARS = 1800
    const val MAX_CHUNKS = 8
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    @JvmStatic
    fun encode(report: String): List<String> {
        if (report.isEmpty() || report.length > MAX_REPORT_BYTES) return emptyList()
        val bytes = report.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_REPORT_BYTES) return emptyList()
        val compressed = deflate(bytes)
        val payload = base32(compressed)
        val count = (payload.length + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS
        if (count !in 1..MAX_CHUNKS) return emptyList()
        val id = MessageDigest.getInstance("SHA-256").digest(compressed).joinToString("") {
            val v = it.toInt() and 255
            "0123456789ABCDEF"[v ushr 4].toString() + "0123456789ABCDEF"[v and 15]
        }
        return (0 until count).map { i ->
            val start = i * MAX_CHUNK_CHARS
            "QP2:$id:$count:$i:" + payload.substring(start, minOf(start + MAX_CHUNK_CHARS, payload.length))
        }
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            val bos = ByteArrayOutputStream()
            DeflaterOutputStream(bos, deflater, 8192).use { it.write(bytes) }
            bos.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun base32(data: ByteArray): String = buildString((data.size * 8 + 4) / 5) {
        var buffer = 0
        var bits = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                append(ALPHABET[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 0x1F])
    }
}

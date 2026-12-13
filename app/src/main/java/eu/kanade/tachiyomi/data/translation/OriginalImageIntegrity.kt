package eu.kanade.tachiyomi.data.translation

import okio.BufferedSource
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import java.io.EOFException
import java.io.InputStream

/** Check encoded originals before publishing their bytes or trusting a partial bitmap decode. */
internal object OriginalImageIntegrity {
    private val jpeg = "ffd8".decodeHex()
    private val riff = "RIFF".encodeUtf8()
    private val webp = "WEBP".encodeUtf8()

    fun isIntact(mime: String?, maxBytes: Int, open: () -> InputStream?): Boolean = when (mime) {
        "image/png" -> open()?.use { PngIntegrity.hasCompleteChunks(it, maxBytes) } == true
        "image/jpeg", "image/webp" -> open()?.source()?.buffer()?.use { source ->
            try {
                if (mime == "image/jpeg") hasJpegEnd(source, maxBytes) else hasWebpPayload(source, maxBytes)
            } catch (_: EOFException) {
                false
            }
        } == true
        else -> true
    }

    private fun hasWebpPayload(source: BufferedSource, maxBytes: Int): Boolean {
        if (maxBytes < 20 || source.readByteString(4) != riff) return false
        val size = source.readIntLe().toLong() and 0xffffffffL
        if (size !in 12L..(maxBytes - 8).toLong() || source.readByteString(4) != webp) return false
        var remaining = size - 4 // Exclude the WEBP FourCC.
        while (remaining >= 8) {
            source.skip(4) // Chunk FourCC; unknown chunks and metadata are allowed.
            val length = source.readIntLe().toLong() and 0xffffffffL
            val padded = length + (length and 1L)
            if (padded > remaining - 8) return false
            source.skip(padded)
            remaining -= 8 + padded
        }
        return remaining == 0L
    }

    private fun hasJpegEnd(source: BufferedSource, maxBytes: Int): Boolean {
        if (maxBytes < 2 || source.readByteString(2) != jpeg) return false
        var remaining = maxBytes - 2
        fun nextByte(): Int {
            if (remaining == 0) throw EOFException()
            remaining--
            return source.readByte().toInt() and 0xff
        }

        var inScan = false
        var sawScan = false
        while (remaining > 0) {
            if (inScan) {
                // Bound each search so a large entropy-coded scan is never buffered in full.
                val window = minOf(remaining, DEFAULT_BUFFER_SIZE).toLong()
                val marker = source.indexOf(0xff.toByte(), 0, window)
                val count = if (marker < 0) window else marker
                source.skip(count)
                remaining -= count.toInt()
                if (marker < 0) continue
            }
            if (nextByte() != 0xff) return false
            var marker = nextByte()
            while (marker == 0xff) marker = nextByte()
            when (marker) {
                0x00, in 0xd0..0xd7 -> if (!inScan) return false // Stuffed byte or restart marker.
                0x01 -> continue // Standalone TEM marker.
                0xd8 -> return false
                0xd9 -> return sawScan
                else -> {
                    // Skip length-delimited segments, including EXIF thumbnails with their own EOI.
                    val payload = ((nextByte() shl 8) or nextByte()) - 2
                    if (payload !in 0..remaining) return false
                    source.skip(payload.toLong())
                    remaining -= payload
                    inScan = marker == 0xda
                    if (inScan) sawScan = true
                }
            }
        }
        return false
    }
}

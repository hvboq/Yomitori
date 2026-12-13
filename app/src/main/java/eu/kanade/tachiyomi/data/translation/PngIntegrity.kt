package eu.kanade.tachiyomi.data.translation

import okio.ByteString.Companion.decodeHex
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.zip.CRC32

/** Check encoded PNG chunks without allocating pixels or trusting an advertised chunk length. */
internal object PngIntegrity {
    private val signature = "89504e470d0a1a0a".decodeHex()
    private const val IHDR = 0x49484452
    private const val IDAT = 0x49444154
    private const val IEND = 0x49454e44

    fun hasCompleteChunks(input: InputStream, maxBytes: Int): Boolean {
        val data = DataInputStream(input.buffered())
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val crc = CRC32()
        var remaining = maxBytes.toLong() - signature.size
        var first = true
        var hasImageData = false
        try {
            data.readFully(buffer, 0, signature.size)
            if (!signature.rangeEquals(0, buffer, 0, signature.size)) return false
            while (remaining >= 12) {
                val length = data.readInt()
                if (length < 0 || length > remaining - 12) return false
                val type = data.readInt()
                if (first) {
                    if (type != IHDR || length != 13) return false
                    first = false
                } else if (type == IHDR) {
                    return false
                }
                remaining -= 12L + length
                crc.reset()
                crc.update(type ushr 24)
                crc.update(type ushr 16)
                crc.update(type ushr 8)
                crc.update(type)
                var left = length
                while (left > 0) {
                    val count = minOf(left, buffer.size)
                    data.readFully(buffer, 0, count)
                    crc.update(buffer, 0, count)
                    left -= count
                }
                if (data.readInt() != crc.value.toInt()) return false
                if (type == IDAT && length > 0) hasImageData = true
                if (type == IEND) return length == 0 && hasImageData
            }
        } catch (_: EOFException) {
            return false
        }
        return false
    }
}

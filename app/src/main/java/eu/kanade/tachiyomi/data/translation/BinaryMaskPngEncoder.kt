package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Direct 1-bit grayscale PNG encoder (`bitDepth = 1, colorType = 0`) for binary segmentation masks.
 *
 * Replaces allocating a full-frame `IntArray(w * h)` + full-frame `ARGB_8888` `Bitmap` (15.4 MB on
 * 1200x1600) and compressing 32bpp RGBA via Skia `libpng` level-6 zlib. Streams 64-row chunks into
 * 1-bit MSB-first scanlines (`1` when `(pixel and 0xFF) > 127`, `0` otherwise) with `Deflater.BEST_SPEED`,
 * cutting uncompressed payload by 32x while decoding via `BitmapFactory` to identical `0xFF000000` /
 * `0xFFFFFFFF` pixels and satisfying `PngIntegrity` and `PartialPageStore.validateMask`.
 */
internal object BinaryMaskPngEncoder {
    private const val CHUNK_ROWS = 64
    private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private val TYPE_IHDR = byteArrayOf('I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte())
    private val TYPE_IDAT = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte())
    private val TYPE_IEND = byteArrayOf('I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())

    fun encode(mask: Bitmap): ByteArray {
        val w = mask.width
        val h = mask.height
        return encodePixels(w, h) { y, rows, dst ->
            mask.getPixels(dst, 0, w, 0, y, w, rows)
        }
    }

    fun encodePixels(
        width: Int,
        height: Int,
        readRows: (y: Int, rows: Int, dst: IntArray) -> Unit,
    ): ByteArray {
        require(width > 0 && height > 0) { "Invalid mask dimensions: ${width}x$height" }
        val rowBytes = (width + 7) ushr 3
        val stripRows = minOf(CHUNK_ROWS, height)
        val argbStrip = IntArray(width * stripRows)
        val packedStrip = ByteArray((1 + rowBytes) * stripRows)

        val out = ByteArrayOutputStream(maxOf(256, minOf(65_536, height * (rowBytes + 1) / 4)))
        out.write(PNG_SIGNATURE)

        // IHDR: 13 bytes (width, height, bitDepth=1, colorType=0 grayscale, compression=0, filter=0, interlace=0)
        val ihdr = ByteArray(13)
        putIntBigEndian(ihdr, 0, width)
        putIntBigEndian(ihdr, 4, height)
        ihdr[8] = 1 // bit depth = 1
        ihdr[9] = 0 // color type = 0 (grayscale: 0 -> black, 1 -> white)
        ihdr[10] = 0
        ihdr[11] = 0
        ihdr[12] = 0
        writeChunk(out, TYPE_IHDR, ihdr, 0, ihdr.size)

        // Compress scanlines into IDAT payload
        val idatPayload = ByteArrayOutputStream(maxOf(128, minOf(65_536, height * (rowBytes + 1) / 4)))
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            val deflateOut = ByteArray(16_384)
            val fullBytesPerRow = width ushr 3
            val tailBits = width and 7
            var y = 0
            while (y < height) {
                val rows = minOf(stripRows, height - y)
                readRows(y, rows, argbStrip)
                var dstPos = 0
                for (r in 0 until rows) {
                    packedStrip[dstPos++] = 0 // Filter type 0 (None)
                    var srcIdx = r * width
                    for (b in 0 until fullBytesPerRow) {
                        var v = 0
                        if ((argbStrip[srcIdx] and 0xFF) > 127) v = v or 0x80
                        if ((argbStrip[srcIdx + 1] and 0xFF) > 127) v = v or 0x40
                        if ((argbStrip[srcIdx + 2] and 0xFF) > 127) v = v or 0x20
                        if ((argbStrip[srcIdx + 3] and 0xFF) > 127) v = v or 0x10
                        if ((argbStrip[srcIdx + 4] and 0xFF) > 127) v = v or 0x08
                        if ((argbStrip[srcIdx + 5] and 0xFF) > 127) v = v or 0x04
                        if ((argbStrip[srcIdx + 6] and 0xFF) > 127) v = v or 0x02
                        if ((argbStrip[srcIdx + 7] and 0xFF) > 127) v = v or 0x01
                        packedStrip[dstPos++] = v.toByte()
                        srcIdx += 8
                    }
                    if (tailBits > 0) {
                        var v = 0
                        for (bit in 0 until tailBits) {
                            if ((argbStrip[srcIdx + bit] and 0xFF) > 127) {
                                v = v or (0x80 ushr bit)
                            }
                        }
                        packedStrip[dstPos++] = v.toByte()
                    }
                }
                deflater.setInput(packedStrip, 0, dstPos)
                while (!deflater.needsInput()) {
                    val count = deflater.deflate(deflateOut)
                    if (count > 0) idatPayload.write(deflateOut, 0, count)
                }
                y += rows
            }
            deflater.finish()
            while (!deflater.finished()) {
                val count = deflater.deflate(deflateOut)
                if (count > 0) idatPayload.write(deflateOut, 0, count)
            }
        } finally {
            deflater.end()
        }

        val compressed = idatPayload.toByteArray()
        writeChunk(out, TYPE_IDAT, compressed, 0, compressed.size)
        writeChunk(out, TYPE_IEND, ByteArray(0), 0, 0)
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: ByteArray, data: ByteArray, offset: Int, length: Int) {
        val header = ByteArray(4)
        putIntBigEndian(header, 0, length)
        out.write(header)
        out.write(type)
        if (length > 0) out.write(data, offset, length)
        val crc = CRC32()
        crc.update(type)
        if (length > 0) crc.update(data, offset, length)
        val trailer = ByteArray(4)
        putIntBigEndian(trailer, 0, crc.value.toInt())
        out.write(trailer)
    }

    private fun putIntBigEndian(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }
}

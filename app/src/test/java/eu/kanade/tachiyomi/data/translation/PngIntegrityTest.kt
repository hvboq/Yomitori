package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

class PngIntegrityTest {
    private val signature = "89504e470d0a1a0a".decodeHex().toByteArray()
    private val header =
        chunk("IHDR", Buffer().writeInt(12000).writeInt(1).write(byteArrayOf(8, 0, 0, 0, 0)).readByteArray())
    private val compressed = ByteArrayOutputStream().also { bytes ->
        DeflaterOutputStream(bytes).use { output ->
            output.write(0) // Grayscale row, no filter.
            output.write(ByteArray(12000).apply { Random(42L).nextBytes(this) })
        }
    }.toByteArray()
    private val pixels = chunk("IDAT", compressed)
    private val end = chunk("IEND", byteArrayOf())

    private fun intact(bytes: ByteArray) = PngIntegrity.hasCompleteChunks(bytes.inputStream(), bytes.size)

    private fun chunk(type: String, payload: ByteArray): ByteArray {
        val body = type.toByteArray(Charsets.US_ASCII) + payload
        val crc = CRC32().apply { update(body) }
        return Buffer().writeInt(payload.size).write(body).writeInt(crc.value.toInt()).readByteArray()
    }

    @Test
    fun acceptsSplitPixelDataAndTrailingBytes() {
        val parts = chunk("IDAT", compressed.copyOfRange(0, 17)) +
            chunk("IDAT", byteArrayOf()) + chunk("IDAT", compressed.copyOfRange(17, compressed.size))
        val png = signature + header + chunk("tEXt", "label\u0000value".toByteArray()) + parts + end
        intact(png + byteArrayOf(0, 1, 2)) shouldBe true
        PngIntegrity.hasCompleteChunks(png.inputStream(), png.size) shouldBe true
        PngIntegrity.hasCompleteChunks(png.inputStream(), png.size - 1) shouldBe false
        intact(byteArrayOf(-1, -40, -1, -39)) shouldBe false
    }

    @Test
    fun rejectsTruncatedChunksAndChangesToChecksummedBytes() {
        val png = signature + header + pixels + end
        for (length in listOf(8, 16, 32, 33, 40, png.size / 2, png.size - 12, png.size - 1)) {
            intact(png.copyOf(length)) shouldBe false
        }
        for (offset in listOf(19, 32, 45, png.lastIndex)) {
            val damaged = png.copyOf()
            damaged[offset] = (damaged[offset].toInt() xor 1).toByte()
            intact(damaged) shouldBe false
        }
    }

    @Test
    fun rejectsMissingOrDuplicateHeaderEmptyImageAndOversizedChunkLength() {
        for (body in listOf(
            pixels + end,
            header + header + pixels + end,
            header + end,
            header + chunk("IDAT", byteArrayOf()) + end,
            header + pixels + chunk("IEND", byteArrayOf(0)),
        )) {
            intact(signature + body) shouldBe false
        }
        for (length in listOf(-1, Int.MAX_VALUE)) {
            val oversized = Buffer().writeInt(length).writeUtf8("IDAT").readByteArray()
            intact(signature + header + oversized) shouldBe false
        }
    }
}

package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

class OriginalImageIntegrityTest {
    private fun intact(mime: String, bytes: ByteArray, maxBytes: Int = bytes.size): Boolean =
        OriginalImageIntegrity.isIntact(mime, maxBytes) { bytes.inputStream() }

    private fun jpeg(progressive: Boolean): ByteArray {
        val image = BufferedImage(320, 230, BufferedImage.TYPE_INT_RGB)
        val random = Random(123)
        for (y in 0 until image.height) {
            for (x in 0 until image.width) image.setRGB(x, y, random.nextInt())
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val bytes = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(bytes).use {
                writer.output = it
                val options = writer.defaultWriteParam
                options.progressiveMode =
                    if (progressive) ImageWriteParam.MODE_DEFAULT else ImageWriteParam.MODE_DISABLED
                writer.write(null, IIOImage(image, null, null), options)
            }
        } finally {
            writer.dispose()
        }
        return bytes.toByteArray()
    }

    @Test
    fun requiresTheOuterEndMarkerForBaselineAndProgressiveImages() {
        for (progressive in listOf(false, true)) {
            val image = jpeg(progressive)
            val app = "ffe20008ffd8abcdffd9".decodeHex().toByteArray()
            val complete = image.copyOf(2) + app + image.copyOfRange(2, image.size)
            intact("image/jpeg", complete + byteArrayOf(1, 2)) shouldBe true
            for (size in listOf(12, complete.size / 2, complete.size - 2, complete.size - 1)) {
                intact("image/jpeg", complete.copyOf(size)) shouldBe false
                intact("image/jpeg", complete, size) shouldBe false
            }
        }
    }

    @Test
    fun followsScanBoundariesAcrossRestartMarkersStuffingAndFillBytes() {
        val markers = "ffd8ffda000811223344556611ff0022ffd033ffffd144ffd9".decodeHex().toByteArray()
        intact("image/jpeg", markers) shouldBe true
        intact("image/jpeg", markers.copyOf(markers.size - 2)) shouldBe false
    }

    @Test
    fun requiresTheDeclaredWebpPayloadAndAllowsTrailingData() {
        val image = Buffer().writeUtf8("RIFF").writeIntLe(16).writeUtf8("WEBPVP8L")
            .writeIntLe(3).write(byteArrayOf(1, 2, 3, 0)).readByteArray()
        intact("image/webp", image + byteArrayOf(8, 9)) shouldBe true
        intact("image/webp", image.copyOf(image.size - 1)) shouldBe false
        intact("image/webp", image, image.size - 1) shouldBe false
        val truncatedChunk = image.copyOf(image.size - 2).apply { this[4] = 14 }
        intact("image/webp", truncatedChunk) shouldBe false
        val oversized = image.copyOf().apply { fill(0xff.toByte(), 4, 8) }
        intact("image/webp", oversized) shouldBe false
    }
}

package eu.kanade.tachiyomi.ui.capture

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Locale

class CapturePageOrderLocaleAndDotfileTest {

    @Test
    fun `isCapturedImage rejects hidden dotfiles and non-images`() {
        listOf(
            null,
            "",
            ".png",
            ".hidden.png",
            ".yakuyomi.webp",
            ".001.jpg",
            "..png",
            ".yakuyomi_meta.json",
            "001.txt",
            "png",
        ).forEach { name ->
            isCapturedImage(name) shouldBe false
        }
    }

    @Test
    fun `isCapturedImage accepts supported image extensions regardless of case or Turkish locale`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            listOf(
                "001.png",
                "001.PNG",
                "002.jpg",
                "002.JPG",
                "003.jpeg",
                "003.JPEG",
                "004.webp",
                "004.WEBP",
                "page.1.png",
            ).forEach { name ->
                isCapturedImage(name) shouldBe true
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `formatCaptureChapterName uses ASCII digits under Arabic-Indic and Persian locales`() {
        val original = Locale.getDefault()
        try {
            for (tag in listOf("ar-EG", "fa-IR")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                formatCaptureChapterName(1.0) shouldBe "01"
                formatCaptureChapterName(2.5) shouldBe "02.5"
                formatCaptureChapterName(12.0) shouldBe "12"
                formatCaptureChapterName(100.0) shouldBe "100"
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}

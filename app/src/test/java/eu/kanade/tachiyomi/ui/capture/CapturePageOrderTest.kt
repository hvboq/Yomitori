package eu.kanade.tachiyomi.ui.capture

import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.random.Random

class CapturePageOrderTest {
    @Test
    fun `existing names keep their positions across repeated inserts and reserved names`() {
        val names = mutableListOf("000.jpg", "001.png", "005.jpg", "005.png", "999.png", "1000.png", "cover.png")
        val original = names.toList()
        val random = Random(42)
        fun insert(index: Int) {
            val left = names.getOrNull(index - 1)
            val right = names.getOrNull(index)
            val unavailable = insertedCaptureName(left, right) { false }
            val available = insertedCaptureName(left, right) { it == unavailable }
            (available != unavailable) shouldBe true
            names.add(index, available)
        }
        insert(3) // Same stem, different extensions.
        insert(names.size) // A non-numeric last page.
        repeat(160) { insert(0) }
        repeat(160) { insert(names.size) }
        repeat(500) { insert(random.nextInt(names.size + 1)) }
        names.sortedWith(String::compareToCaseInsensitiveNaturalOrder) shouldBe names
        names.distinct() shouldBe names
        names.filter { it in original } shouldBe original
    }
}

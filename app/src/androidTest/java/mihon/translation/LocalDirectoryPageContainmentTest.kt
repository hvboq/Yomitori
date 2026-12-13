package mihon.translation

import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.core.common.storage.deleteWithoutFollowingLinks
import java.io.IOException
import java.nio.file.Files

class LocalDirectoryPageContainmentTest {

    @Test
    fun readerListsContainedPagesAndChecksAgainWhenOpeningThem() = runBlocking<Unit> {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.canonicalFile.toPath()
        val root = Files.createTempDirectory(cache, "local-page-")
        try {
            val chapter = Files.createDirectory(root.resolve("chapter"))
            val sibling = Files.write(root.resolve("sibling.png"), byteArrayOf(1))
            val expected = byteArrayOf(2, 3)
            val page = Files.write(chapter.resolve("001.png"), expected)
            Files.createSymbolicLink(chapter.resolve("002.png"), sibling)

            val listed = DirectoryPageLoader(checkNotNull(UniFile.fromFile(chapter.toFile()))).getPages().single()
            assertArrayEquals(expected, listed.stream!!().use { it.readBytes() })
            Files.delete(page)
            Files.createSymbolicLink(page, sibling)
            assertTrue(runCatching { listed.stream!!().use { it.readBytes() } }.exceptionOrNull() is IOException)
        } finally {
            assertTrue(checkNotNull(UniFile.fromFile(root.toFile())).deleteWithoutFollowingLinks())
        }
    }
}

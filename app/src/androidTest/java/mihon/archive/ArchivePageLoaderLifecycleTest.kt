package mihon.archive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.SafeArchiveRewrite
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import kotlinx.coroutines.runBlocking
import mihon.core.archive.archiveReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Normal reader ownership on an isolated CBZ, with mapping guards before any native use after close. */
@RunWith(AndroidJUnit4::class)
class ArchivePageLoaderLifecycleTest {
    @Test
    fun recycledLoaderLetsRetainedStreamsFinishAndRejectsNewOpens(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archivePageLoaderLifecycle") == "true") {
            "ARCHIVE_PAGE_LOADER_LIFECYCLE_EXPLICIT_OPT_IN_REQUIRED"
        }
        val root = context.cacheDir.canonicalFile
        val file = File.createTempFile("archive-page-lifecycle-", ".cbz", root)
        try {
            val images = listOf(encode(Color.RED), encode(Color.BLUE))
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                for ((index, bytes) in images.withIndex()) {
                    zip.putNextEntry(ZipEntry("00${index + 1}.png"))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            val map = ArchiveFixtureMapping(file)
            verifyLoader(context, file, map, images)
            verifyScopedEnumeration(context, file, map)
        } finally {
            check(file.parentFile == root && file.canonicalFile == file.absoluteFile && file.delete())
        }
    }

    @Test
    fun originalForPreviewReturnsNullWhenArchiveExceedsRewriteEntryCap(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archivePageLoaderLifecycle") == "true") {
            "ARCHIVE_PAGE_LOADER_LIFECYCLE_EXPLICIT_OPT_IN_REQUIRED"
        }
        val root = context.cacheDir.canonicalFile
        val file = File.createTempFile("archive-entry-cap-", ".cbz", root)
        try {
            val imageBytes = encode(Color.GREEN)
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("001.png"))
                zip.write(imageBytes)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(".yakuyomi/${OriginalMaterial.exactName("001.png")}"))
                zip.write(imageBytes)
                zip.closeEntry()
                for (i in 1..SafeArchiveRewrite.MAX_ENTRIES) {
                    zip.putNextEntry(ZipEntry(".yakuyomi/filler_$i.bin"))
                    zip.closeEntry()
                }
            }
            val loader = ArchivePageLoader(checkNotNull(UniFile.fromFile(file)).archiveReader(context))
            try {
                val pages = loader.getPages()
                assertEquals(1, pages.size)
                val page = pages.single() as ArchivePageLoader.PageWithOriginal
                assertNull(page.originalForPreview())
            } finally {
                loader.recycle()
            }
        } finally {
            check(file.parentFile == root && file.canonicalFile == file.absoluteFile && file.delete())
        }
    }

    private suspend fun verifyLoader(
        context: Context,
        file: File,
        map: ArchiveFixtureMapping,
        images: List<ByteArray>,
    ) {
        val loader = ArchivePageLoader(checkNotNull(UniFile.fromFile(file)).archiveReader(context))
        map.requireMapped("ARCHIVE_FIXTURE_MAPPED_EXACTLY_ONCE")
        var first: InputStream? = null
        var second: InputStream? = null
        var unexpected: InputStream? = null
        var recyclingStarted = false
        try {
            val pages = loader.getPages()
            assertEquals(2, pages.size)
            val firstFactory = checkNotNull(pages[0].stream)
            val secondFactory = checkNotNull(pages[1].stream)
            val firstStream = firstFactory().also { first = it }
            val secondStream = secondFactory().also { second = it }
            assertTrue("ARCHIVE_STREAMS_OPENED_INDEPENDENTLY", firstStream !== secondStream)
            assertEquals(images[0][0].toUByte().toInt(), firstStream.read())

            recyclingStarted = true
            loader.recycle()
            // The old owner unmaps here. Fail normally without accessing either stale stream.
            map.requireMapped("ARCHIVE_MAPPING_RETAINED_AFTER_FIRST_RECYCLE")
            loader.recycle()
            map.requireMapped("ARCHIVE_MAPPING_RETAINED_AFTER_SECOND_RECYCLE")

            // If admission regresses, the still-retained mapping makes the rejected-open check safe.
            assertThrows(IOException::class.java) { unexpected = firstFactory() }
            map.requireMapped("ARCHIVE_MAPPING_RETAINED_FOR_FIRST_STREAM")
            assertArrayEquals(images[0].copyOfRange(1, images[0].size), firstStream.readBytes())
            firstStream.close()
            first = null

            map.requireMapped("ARCHIVE_MAPPING_RETAINED_FOR_LAST_STREAM")
            assertArrayEquals(images[1], secondStream.readBytes())
            secondStream.close()
            second = null
            assertEquals("ARCHIVE_MAPPING_RELEASED_AFTER_LAST_STREAM", 0, map.count())
        } finally {
            // A failing unfixed build leaves a bounded pair of stale handles to process teardown.
            for (stream in listOfNotNull(unexpected, first, second)) {
                if (map.isMapped()) stream.close()
            }
            if (!recyclingStarted && map.isMapped()) loader.recycle()
        }
    }

    private fun verifyScopedEnumeration(context: Context, file: File, map: ArchiveFixtureMapping) {
        // Run after the loader control has proved stream-backed retention. Holding an independent
        // stream lets useEntries perform its own finally-close safely even if its lease regresses.
        val reader = checkNotNull(UniFile.fromFile(file)).archiveReader(context)
        map.requireMapped("ARCHIVE_ENUMERATION_FIXTURE_MAPPED_EXACTLY_ONCE")
        val anchor = checkNotNull(reader.getInputStream("002.png"))
        var closingStarted = false
        var anchorClosed = false
        try {
            reader.useEntries { entries ->
                val iterator = entries.iterator()
                assertEquals("001.png", iterator.next().name)
                closingStarted = true
                reader.close()
                map.requireMapped("ARCHIVE_MAPPING_RETAINED_FOR_SCOPED_ENUMERATION")
                assertEquals("002.png", iterator.next().name)
                assertFalse(iterator.hasNext())
            }
            map.requireMapped("ARCHIVE_MAPPING_RETAINED_BY_ENUMERATION_ANCHOR")
            anchor.close()
            anchorClosed = true
        } finally {
            if (!anchorClosed && map.isMapped()) anchor.close()
            if (!closingStarted && map.isMapped()) reader.close()
        }
        assertEquals("ARCHIVE_MAPPING_RELEASED_AFTER_SCOPED_ENUMERATION", 0, map.count())
    }

    private companion object {
        fun encode(color: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.eraseColor(color)
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}

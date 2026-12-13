package mihon.archive

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Tests the actual native archive stream with a neutral, privately owned CBZ. */
@RunWith(AndroidJUnit4::class)
class ArchiveEntryStreamTest {
    @Test
    fun offsetBulkReadsPreserveSentinelsAndPosition() = withArchive { archive ->
        checkNotNull(archive.getInputStream("page.bin")).use { input ->
            val target = ByteArray(8) { SENTINEL }
            assertEquals("ARCHIVE_SLICE_REQUESTED_LENGTH", 3, input.read(target, 2, 3))
            assertArrayEquals(
                byteArrayOf(SENTINEL, SENTINEL, -128, 0, 127, SENTINEL, SENTINEL, SENTINEL),
                target,
            )
            assertEquals("ARCHIVE_UNSIGNED_SINGLE_BYTE_AFTER_BULK", 255, input.read())

            target.fill(SENTINEL)
            assertEquals("ARCHIVE_SHORT_FINAL_READ", 2, input.read(target, 1, 4))
            val expected = byteArrayOf(SENTINEL, 11, 22, SENTINEL, SENTINEL, SENTINEL, SENTINEL, SENTINEL)
            assertArrayEquals(expected, target)
            assertEquals("ARCHIVE_BULK_EOF", -1, input.read(target, 1, 4))
            assertArrayEquals(expected, target)
            assertEquals("ARCHIVE_SINGLE_BYTE_EOF", -1, input.read())
        }
        checkNotNull(archive.getInputStream("neighbor.bin")).use { input ->
            assertArrayEquals(NEIGHBOR, input.readBytes())
        }
    }

    @Test
    fun zeroLengthReadsDoNotConsumeBytesAndSucceedAtEof() = withArchive { archive ->
        val target = ByteArray(8) { SENTINEL }
        checkNotNull(archive.getInputStream("page.bin")).use { input ->
            assertEquals("ARCHIVE_ZERO_LENGTH_WITH_DATA", 0, input.read(target, 2, 0))
            assertEquals("ARCHIVE_ZERO_LENGTH_AT_ARRAY_END", 0, input.read(target, target.size, 0))
            assertArrayEquals(ByteArray(8) { SENTINEL }, target)
            assertThrows(IndexOutOfBoundsException::class.java) { input.read(target, -1, 0) }
            assertThrows(IndexOutOfBoundsException::class.java) { input.read(target, target.size + 1, 0) }
            assertArrayEquals(PAGE, input.readBytes())
            assertEquals("ARCHIVE_ZERO_LENGTH_AT_EOF", 0, input.read(target, 2, 0))
            assertEquals("ARCHIVE_EMPTY_ARRAY_AT_EOF", 0, input.read(ByteArray(0)))
            assertEquals(-1, input.read(target, 2, 1))
        }
        checkNotNull(archive.getInputStream("empty.bin")).use { input ->
            assertEquals("ARCHIVE_EMPTY_ENTRY_ZERO_LENGTH", 0, input.read(target, 2, 0))
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun singlePassForEachEntryReadsActiveStreamAndEnforcesEntryLimit() = withArchive { archive ->
        val seen = linkedMapOf<String, ByteArray>()
        var previousStream: InputStream? = null
        archive.forEachEntry(maxEntries = 3) { entry, openCurrentStream ->
            previousStream?.let { stale ->
                assertThrows(IOException::class.java) { stale.read() }
            }
            val current = openCurrentStream()
            previousStream = current
            seen[entry.name] = current.use { input ->
                val head = ByteArray(2)
                val count = input.read(head)
                if (count <= 0) ByteArray(0) else head.copyOf(count)
            }
            assertThrows(IOException::class.java) { current.read() }
            assertThrows(IOException::class.java) { openCurrentStream() }
        }
        assertThrows(IOException::class.java) { checkNotNull(previousStream).read() }
        assertEquals(setOf("neighbor.bin", "page.bin", "empty.bin"), seen.keys)
        assertArrayEquals(NEIGHBOR.copyOf(2), seen["neighbor.bin"])
        assertArrayEquals(PAGE.copyOf(2), seen["page.bin"])
        assertArrayEquals(ByteArray(0), seen["empty.bin"])

        assertThrows(IOException::class.java) {
            archive.forEachEntry(maxEntries = 2) { _, _ -> }
        }
        assertThrows(IOException::class.java) {
            archive.getInputStream("empty.bin", maxEntries = 2)?.close()
        }
    }

    private fun withArchive(test: (ArchiveReader) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archiveEntryStream") == "true") {
            "ARCHIVE_ENTRY_STREAM_EXPLICIT_OPT_IN_REQUIRED"
        }
        val root = context.cacheDir.canonicalFile
        val file = File.createTempFile("archive-entry-stream-", ".cbz", root)
        try {
            val entries = mapOf("neighbor.bin" to NEIGHBOR, "page.bin" to PAGE, "empty.bin" to ByteArray(0))
            ZipOutputStream(file.outputStream().buffered()).use { output ->
                for ((name, bytes) in entries) {
                    output.putNextEntry(ZipEntry(name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
            checkNotNull(UniFile.fromFile(file)).archiveReader(context).use(test)
        } finally {
            check(file.parentFile == root && file.canonicalFile == file.absoluteFile && file.delete())
        }
    }

    private companion object {
        const val SENTINEL: Byte = 0x55
        val NEIGHBOR = byteArrayOf(99, 42, 8)
        val PAGE = byteArrayOf(-128, 0, 127, -1, 11, 22)
    }
}

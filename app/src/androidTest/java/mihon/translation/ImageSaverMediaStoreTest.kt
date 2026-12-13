package mihon.translation

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.storage.getUriCompat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.i18n.MR
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real Q+ MediaStore writes, limited to fresh audit-owned UUID paths and individual owned row IDs. */
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
@RunWith(AndroidJUnit4::class)
class ImageSaverMediaStoreTest {
    @Test(timeout = 30_000)
    fun existingSameNameRowRemainsUnchangedAndNewSavePublishesExactBytes() = withFixture { fixture, first, second ->
        val sentinel = fixture.insertSentinel("same.png", first)
        val before = fixture.row(sentinel)
        assertEquals("The prepared sentinel must have the normalized PNG extension", "same.png", before.displayName)

        val saved = fixture.save("same", second)
        val after = fixture.rows()
        assertEquals("Saving a duplicate name must add one row", 2, after.size)
        assertNotEquals("A fresh save must not reuse the sentinel row ID", sentinel, ContentUris.parseId(saved))
        assertNotEquals("The new save must have a different URI", fixture.uri(sentinel), saved)
        assertEquals("The existing row URI must still resolve to the same row", before, fixture.row(sentinel))
        assertArrayEquals(
            "The previous same-name image must remain byte exact",
            first,
            fixture.read(fixture.uri(sentinel)),
        )
        fixture.assertPublished(saved, second)
        assertEquals(setOf(sentinel, ContentUris.parseId(saved)), after.map { it.id }.toSet())
    }

    @Test(timeout = 30_000)
    fun consecutiveSameNameSavesPublishDifferentUrisAndPreserveBothImages() = withFixture { fixture, first, second ->
        val firstUri = fixture.save("same", first)
        fixture.assertPublished(firstUri, first)
        val firstRow = fixture.row(ContentUris.parseId(firstUri))

        val secondUri = fixture.save("same", second)
        val rows = fixture.rows()
        assertEquals("Two same-name saves must retain two rows", 2, rows.size)
        assertNotEquals(
            "The two saves must return different row IDs",
            ContentUris.parseId(firstUri),
            ContentUris.parseId(secondUri),
        )
        assertNotEquals("The two saves must return different URIs", firstUri, secondUri)
        assertEquals("Publishing the second image must preserve the first row", firstRow, fixture.row(firstRow.id))
        fixture.assertPublished(firstUri, first)
        fixture.assertPublished(secondUri, second)
        assertEquals(setOf(ContentUris.parseId(firstUri), ContentUris.parseId(secondUri)), rows.map { it.id }.toSet())
    }

    @Test(timeout = 30_000)
    fun formatAndSavedBytesComeFromTheSameOpenedPage() = withFixture { fixture, first, _ ->
        val replacement = encoded(Color.RED, Bitmap.CompressFormat.JPEG)
        var opens = 0
        val saved = fixture.save("same") { if (++opens == 1) first.inputStream() else replacement.inputStream() }
        fixture.assertPublished(saved, first)
        assertEquals("A page must not be reopened after probing its format", 1, opens)
    }

    @Test(timeout = 30_000)
    fun oneShotPageSavesWithoutRequestingASecondStream() = withFixture { fixture, first, _ ->
        var opens = 0
        var closes = 0
        val saved = fixture.save("same") {
            if (++opens != 1) throw IOException("Page is no longer available")
            object : FilterInputStream(first.inputStream()) {
                override fun close() {
                    closes++
                    super.close()
                }
            }
        }
        fixture.assertPublished(saved, first)
        assertEquals(1, opens)
        assertEquals(1, closes)
    }

    @Test(timeout = 30_000)
    fun singleByteReadsPreserveTheHeaderAndExportTheEntireImage() = withFixture { fixture, first, _ ->
        fun chunked() = object : ByteArrayInputStream(first) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, minOf(length, 1))
        }
        chunked().use { input ->
            assertEquals(ImageUtil.ImageType.PNG, ImageUtil.findImageType(input))
            assertEquals("A markable stream must be rewound", first.size, input.available())
        }
        fixture.assertPublished(fixture.save("same", ::chunked), first)
    }

    @Test(timeout = 30_000)
    fun oneShotPageAlsoExportsToTheSharingCache() = withShareCache { context ->
        val bytes = encoded(Color.GREEN)
        var opens = 0
        val uri = ImageSaver(context).save(
            Image.Page({
                if (++opens != 1) throw IOException("Shared page was reopened")
                bytes.inputStream()
            }, "export", Location.Cache),
        )
        assertEquals("export.png", uri.lastPathSegment)
        assertArrayEquals(bytes, readShare(context, uri))
        assertEquals(1, opens)
    }

    @Test(timeout = 30_000)
    fun failedSharePreservesLegacyUriUntilSuccessfulRetry() = withShareCache { context ->
        val original = encoded(Color.BLUE)
        val next = encoded(Color.GREEN)
        check(context.cacheImageDir.mkdir())
        val legacy = File(context.cacheImageDir, "same.png").apply { writeBytes(original) }
        val previous = legacy.getUriCompat(context)
        val saver = ImageSaver(context)
        val broken = FailingCopySupplier(next) { emptySet() }
        assertThrows(IOException::class.java) { saver.save(Image.Page(broken::open, "same", Location.Cache)) }
        assertTrue(broken.copyFailureReached && broken.copyStreamClosed)
        assertArrayEquals(original, readShare(context, previous))
        assertEquals(listOf(legacy), context.cacheDir.walk().filter(File::isFile).toList())

        val saved = saver.save(Image.Page(next::inputStream, "same", Location.Cache))
        assertNotEquals(previous, saved)
        assertEquals("same.png", saved.lastPathSegment)
        assertArrayEquals(next, readShare(context, saved))
        assertFalse(legacy.exists())
    }

    @Test(timeout = 30_000)
    fun failedCloseLeavesLastSharedPageReadable() = withShareCache { context ->
        val original = encoded(Color.BLUE)
        val next = encoded(Color.GREEN)
        val saver = ImageSaver(context)
        val previous = saver.save(Image.Page(original::inputStream, "same", Location.Cache))
        val injected = IOException("Share input could not close")
        val bad = Image.Page({
            object : FilterInputStream(next.inputStream()) {
                override fun close() {
                    super.close()
                    throw injected
                }
            }
        }, "same", Location.Cache)
        assertEquals(injected, assertThrows(IOException::class.java) { saver.save(bad) })
        assertArrayEquals(original, readShare(context, previous))
        assertEquals(1, context.cacheDir.walk().count(File::isFile))
    }

    @Test(timeout = 30_000)
    fun overlappingSharesKeepBothCompletedUrisUntilNextPage() = withShareCache { context ->
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slowBytes = encoded(Color.RED)
        val fastBytes = encoded(Color.BLUE)
        val saver = ImageSaver(context)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val slow = pool.submit<Uri> {
                saver.save(
                    Image.Page({
                        object : FilterInputStream(slowBytes.inputStream()) {
                            override fun close() {
                                super.close()
                                closing.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                        }
                    }, "same", Location.Cache),
                )
            }
            check(closing.await(10, TimeUnit.SECONDS))
            val fast = saver.save(Image.Page(fastBytes::inputStream, "same", Location.Cache))
            release.countDown()
            val first = slow.get(10, TimeUnit.SECONDS)
            assertNotEquals(first, fast)
            assertArrayEquals(slowBytes, readShare(context, first))
            assertArrayEquals(fastBytes, readShare(context, fast))
            val last = saver.save(Image.Page(fastBytes::inputStream, "third", Location.Cache))
            assertArrayEquals(fastBytes, readShare(context, last))
            assertEquals(1, context.cacheDir.walk().count(File::isFile))
        } finally {
            release.countDown()
            pool.shutdown()
            check(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 30_000)
    fun distinctCoverSharesRemainReadableWhenOneIsReplaced() = withShareCache { context ->
        val bitmap = Bitmap.createBitmap(18, 15, Bitmap.Config.ARGB_8888)
        try {
            val saver = ImageSaver(context)
            fun share(name: String, color: Int): Uri {
                bitmap.eraseColor(color)
                return saver.save(Image.Cover(bitmap, name, Location.Cache))
            }
            val first = share("first", Color.RED)
            val second = share("second", Color.GREEN)
            val secondBytes = readShare(context, second)
            val replacement = share("first", Color.BLUE)
            assertNotEquals(first, replacement)
            assertEquals("first.jpg", replacement.lastPathSegment)
            assertFalse(readShare(context, replacement).contentEquals(secondBytes))
            assertArrayEquals(secondBytes, readShare(context, second))
            assertEquals(2, context.cacheDir.walk().count(File::isFile))
        } finally {
            bitmap.recycle()
        }
    }

    private fun readShare(context: Context, uri: Uri) =
        checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun withShareCache(block: (Context) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit")
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "share-test-").toFile()
        try {
            root.getUriCompat(target)
            block(object : ContextWrapper(target) {
                override fun getCacheDir(): File = root
            })
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test(timeout = 30_000)
    fun bitmapCoverPublishesAJpegWithTheExpectedBytes() = withFixture { fixture, _, _ ->
        val bitmap = Bitmap.createBitmap(18, 15, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.CYAN)
            val bytes = ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it))
                it.toByteArray()
            }
            val uri = fixture.save(bitmap)
            val row = fixture.row(ContentUris.parseId(uri))
            assertEquals("image/jpeg", row.mimeType)
            assertEquals(0, row.pending)
            assertTrue(row.displayName.endsWith(".jpg"))
            assertArrayEquals(bytes, fixture.read(uri))
        } finally {
            bitmap.recycle()
        }
    }

    @Test(timeout = 30_000)
    fun sourceCloseFailureDiscardsPendingRowAndPreservesOlderSave() = withFixture { fixture, first, second ->
        val sentinel = fixture.insertSentinel("sentinel.png", first)
        val injected = IOException("Page close failed")
        var closes = 0
        var pending = emptyList<Row>()
        try {
            fixture.save("broken") {
                object : FilterInputStream(second.inputStream()) {
                    override fun close() {
                        closes++
                        super.close()
                        pending = fixture.rows().filter { it.id != sentinel }
                        throw injected
                    }
                }
            }
            fail("The page close failure must be reported")
        } catch (error: IOException) {
            assertTrue(hasCause(error, injected))
        }
        assertEquals(1, closes)
        assertEquals(1, pending.single().pending)
        assertEquals(listOf(sentinel), fixture.rows().map { it.id })
        fixture.assertPublished(fixture.uri(sentinel), first)
    }

    @Test(timeout = 30_000)
    fun copyFailureRemovesOnlyItsFreshRowAndPreservesExistingSentinel() = withFixture { fixture, first, second ->
        val sentinel = fixture.insertSentinel("sentinel.png", first)
        val before = fixture.row(sentinel)
        val supplier = FailingCopySupplier(second) { fixture.rows().map { it.id }.toSet() }
        val failure = try {
            fixture.save("broken", supplier::open)
            fail("The injected copy read failure must be reported")
            error("Unreachable")
        } catch (error: IOException) {
            error
        }

        assertEquals("Failure must occur on the same input used for format detection", 1, supplier.openCount)
        assertTrue(
            "The failure must occur after the PNG prefix was supplied to the real copy",
            supplier.copyFailureReached,
        )
        assertEquals(
            "The real copy must receive a bounded nonempty prefix before failing",
            FAILURE_PREFIX,
            supplier.prefixServed,
        )
        assertTrue("The failed copy stream must close", supplier.copyStreamClosed)
        assertTrue("The sentinel must be present when the actual copy fails", sentinel in supplier.rowsAtFailure)
        assertEquals(
            "One fresh MediaStore row must exist before the copy failure",
            1,
            (
                supplier.rowsAtFailure -
                    sentinel
                ).size,
        )

        assertEquals(
            "A failed save must remove its fresh partial row",
            setOf(sentinel),
            fixture.rows().map {
                it.id
            }.toSet(),
        )
        assertEquals("Failure cleanup must preserve the existing sentinel row and URI", before, fixture.row(sentinel))
        assertArrayEquals(
            "Failure cleanup must preserve the existing sentinel bytes",
            first,
            fixture.read(fixture.uri(sentinel)),
        )
        fixture.assertPublished(fixture.uri(sentinel), first)
        assertTrue(
            "The reported save failure must retain the actual copy IOException as a cause",
            hasCause(failure, supplier.failure),
        )
    }

    private fun withFixture(block: (Fixture, ByteArray, ByteArray) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val fixture = Fixture(context)
        val first = encoded(Color.rgb(20, 80, 140))
        val second = encoded(Color.rgb(180, 120, 40))
        var failure: Throwable? = null
        try {
            assertFalse("The two synthetic PNG controls must differ", first.contentEquals(second))
            block(fixture, first, second)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            first.fill(0)
            second.fill(0)
            try {
                fixture.cleanup()
            } catch (cleanupError: Throwable) {
                val original = failure
                if (original != null) original.addSuppressed(cleanupError) else throw cleanupError
            }
        }
    }

    private fun encoded(color: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
        val bitmap = Bitmap.createBitmap(12, 10, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            bitmap.setPixel(3, 4, Color.WHITE)
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(format, 100, output))
                output.toByteArray().also { check(it.size in FAILURE_PREFIX + 1..MAX_PNG_BYTES) }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun hasCause(error: Throwable, expected: Throwable): Boolean {
        var current: Throwable? = error
        repeat(8) {
            if (current === expected) return true
            current = current?.cause
        }
        return false
    }

    private class Fixture(private val context: Context) {
        private val resolver = context.contentResolver
        private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        private val scope = "image-saver-${UUID.randomUUID()}"
        private val path = listOf(
            Environment.DIRECTORY_PICTURES,
            context.stringResource(MR.strings.app_name),
            scope,
        ).joinToString("/", postfix = "/")
        private val ownedIds = mutableSetOf<Long>()

        init {
            assertTrue("The exact UUID MediaStore path must be empty before creating any test row", rows().isEmpty())
        }

        fun uri(id: Long): Uri {
            check(id in ownedIds)
            return ContentUris.withAppendedId(collection, id)
        }

        fun rows(): List<Row> {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            )

            @Suppress("DEPRECATION")
            val includingPending = MediaStore.setIncludePending(collection)
            return checkNotNull(
                resolver.query(
                    includingPending,
                    projection,
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                    arrayOf(path),
                    null,
                ),
            ).use { cursor ->
                check(cursor.count in 0..MAX_ROWS)
                buildList {
                    while (cursor.moveToNext()) {
                        val row = Row(
                            id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)),
                            displayName = cursor.getString(
                                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME),
                            ),
                            relativePath = cursor.getString(
                                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH),
                            ),
                            mimeType = cursor.getString(
                                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE),
                            ),
                            pending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)),
                            owner = cursor.getString(
                                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME),
                            ),
                        )
                        check(row.id > 0 && row.relativePath == path && row.owner == context.packageName)
                        add(row)
                    }
                }.also { check(it.map { row -> row.id }.distinct().size == it.size) }
            }
        }

        fun row(id: Long): Row {
            check(id in ownedIds)
            return rows().single { it.id == id }
        }

        fun insertSentinel(name: String, bytes: ByteArray): Long {
            check(name == "same.png" || name == "sentinel.png")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(collection, values))
            val id = ContentUris.parseId(uri)
            check(id > 0)
            ownedIds += id
            check(row(id).pending == 1)
            checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(bytes) }
            assertEquals(
                "The owned sentinel must publish successfully",
                1,
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null),
            )
            assertPublished(uri, bytes)
            return id
        }

        fun save(name: String, bytes: ByteArray): Uri = save(name) { ByteArrayInputStream(bytes) }

        fun save(name: String, source: () -> InputStream): Uri =
            save(Image.Page(source, name, Location.Pictures.create(scope)))

        fun save(bitmap: Bitmap): Uri = save(Image.Cover(bitmap, "same", Location.Pictures.create(scope)))

        private fun save(image: Image): Uri {
            check(image.name in setOf("same", "broken"))
            try {
                return ImageSaver(
                    context,
                ).save(image).also { saved ->
                    check(saved.scheme == "content" && saved.authority == "media")
                    val id = ContentUris.parseId(saved)
                    val visible = rows()
                    check(visible.any { it.id == id })
                    ownedIds += id
                }
            } finally {
                // The path was empty before this fixture. Discover only this audit/UUID's own IDs,
                // including a provider row created before save() threw or a baseline assertion failed.
                ownedIds += rows().map { it.id }
            }
        }

        fun assertPublished(uri: Uri, expected: ByteArray) {
            check(uri.scheme == "content" && uri.authority == "media")
            val id = ContentUris.parseId(uri)
            check(id in ownedIds)
            val row = row(id)
            assertEquals("A successful image must be published, not pending", 0, row.pending)
            assertEquals("The published MIME type must remain PNG", "image/png", row.mimeType)
            assertTrue(
                "MediaStore may normalize duplicate names but must retain the PNG extension",
                row.displayName.endsWith(".png", true),
            )
            assertArrayEquals("The published image must contain the exact supplied PNG bytes", expected, read(uri))
        }

        fun read(uri: Uri): ByteArray {
            val id = ContentUris.parseId(uri)
            check(id in ownedIds)
            row(id) // Recheck exact UUID path and owner before opening this row.
            return checkNotNull(resolver.openInputStream(uri)).use { input ->
                ByteArrayOutputStream().use { output ->
                    val buffer = ByteArray(1024)
                    try {
                        while (true) {
                            val count = input.read(buffer, 0, minOf(buffer.size, MAX_PNG_BYTES - output.size() + 1))
                            if (count == -1) break
                            check(count > 0 && output.size() + count <= MAX_PNG_BYTES)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } finally {
                        buffer.fill(0)
                    }
                }
            }
        }

        fun cleanup() {
            val remaining = rows()
            ownedIds += remaining.map { it.id }
            for (row in remaining) {
                check(row.id in ownedIds && row.relativePath == path && row.owner == context.packageName)
                val current = this.row(row.id)
                check(current.id == row.id && current.owner == context.packageName && current.relativePath == path)
                assertEquals(
                    "Remove only one individually identified own MediaStore row",
                    1,
                    resolver.delete(uri(row.id), null, null),
                )
            }
            assertTrue("All own UUID rows, including failed partial rows, must be cleaned", rows().isEmpty())
        }
    }

    private data class Row(
        val id: Long,
        val displayName: String,
        val relativePath: String,
        val mimeType: String,
        val pending: Int,
        val owner: String,
    )

    private class FailingCopySupplier(
        private val bytes: ByteArray,
        private val observeRows: () -> Set<Long>,
    ) {
        val failure = IOException("Injected owned MediaStore copy read failure")
        var openCount = 0
            private set
        var prefixServed = 0
            private set
        var copyFailureReached = false
            private set
        var copyStreamClosed = false
            private set
        var rowsAtFailure = emptySet<Long>()
            private set

        fun open(): InputStream {
            openCount++
            return object : InputStream() {
                private var position = 0

                override fun read(): Int {
                    val single = ByteArray(1)
                    return if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 0xFF
                }

                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    check(offset >= 0 && length >= 0 && offset.toLong() + length <= target.size)
                    if (length == 0) return 0
                    if (position >= FAILURE_PREFIX) {
                        copyFailureReached = true
                        rowsAtFailure = observeRows()
                        throw failure
                    }
                    val count = minOf(length, FAILURE_PREFIX - position)
                    bytes.copyInto(target, offset, position, position + count)
                    position += count
                    prefixServed += count
                    return count
                }

                override fun close() {
                    copyStreamClosed = true
                }
            }
        }
    }

    companion object {
        private const val FAILURE_PREFIX = 32
        private const val MAX_PNG_BYTES = 64 * 1024
        private const val MAX_ROWS = 8
    }
}

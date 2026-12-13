package mihon.translation

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.SqlDriver
import com.hippo.unifile.UniFile
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.capture.CAPTURE_META_FILE
import eu.kanade.tachiyomi.ui.capture.CaptureSaveError
import eu.kanade.tachiyomi.ui.capture.CaptureSaveResult
import eu.kanade.tachiyomi.ui.capture.CaptureSiteSetting
import eu.kanade.tachiyomi.ui.capture.CaptureViewModel
import eu.kanade.tachiyomi.ui.capture.MANGA_META_FILE
import eu.kanade.tachiyomi.ui.capture.MANGA_META_FILE_LEGACY
import eu.kanade.tachiyomi.ui.capture.readMangaMeta
import eu.kanade.tachiyomi.ui.capture.readMeta
import eu.kanade.tachiyomi.ui.capture.writeMangaMeta
import eu.kanade.tachiyomi.util.editCover
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.testprovider.SafAliasDocumentsProvider
import mihon.testprovider.SafAliasDocumentsProvider.ReadFaultMode
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual fresh capture writes through a private SAF StorageManager; no Activity, native or HTTP. */
@RunWith(AndroidJUnit4::class)
class CaptureFreshStorageFailureTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 45_000)
    fun importedChapterOnSafStaysBoundAfterMoveAndClearsWhenBookChanges() = runBlocking {
        withFixture { f ->
            val imported = File(f.mangaFile, "$CHAPTER.").apply { check(mkdir()) }
            val firstPage = File(imported, PAGE).apply { writeBytes(encoded(Color.RED)) }
            val firstBytes = firstPage.readBytes()
            assertTrue(imported.name in checkNotNull(f.model.existingChapters()))
            onMain { f.model.selectChapter(imported.name, existing = true) }
            val capture = image(Color.BLUE)
            try {
                val page = f.model.saveCapture(capture, CAPTURE_URL) as CaptureSaveResult.Saved
                assertEquals(2, page.page)
                assertEquals(
                    f.session.documentId(File(imported, "002.png")),
                    DocumentsContract.getDocumentId(Uri.parse(page.path)),
                )
                assertArrayEquals(firstBytes, firstPage.readBytes())

                check(imported.renameTo(File(f.mangaFile, "Moved chapter")))
                onMain { f.model.selectChapter(imported.name, existing = false) }
                val missing = f.model.saveCapture(capture, CAPTURE_URL) as CaptureSaveResult.Failed
                assertEquals(CaptureSaveError.CHAPTER_DIR, missing.reason)
                assertFalse(imported.exists())
                assertFalse(f.freshFile.exists())
                f.assertPreviousUnchanged()

                onMain { f.model.bookName = "Another book" }
                assertEquals("", f.model.chapterName)
                assertEquals(CaptureSaveResult.MissingName, f.model.saveCapture(capture, CAPTURE_URL))
                onMain { f.model.selectChapter("New:chapter", existing = false) }
                val fresh = f.model.saveCapture(capture, CAPTURE_URL) as CaptureSaveResult.Saved
                assertEquals(
                    f.session.documentId(File(f.mangaFile.parentFile, "Another book/New_chapter/$PAGE")),
                    DocumentsContract.getDocumentId(Uri.parse(fresh.path)),
                )

                check(File(f.mangaFile.parentFile, "Not a book folder").createNewFile())
                onMain { f.model.bookName = "Not a book folder" }
                assertNull(f.model.existingChapters())
            } finally {
                capture.recycle()
            }
        }
    }

    @Test(timeout = 45_000)
    fun continuedBookKeepsItsSafFolderUntilTheUserChoosesAnotherTitle() = runBlocking {
        withFixture { f ->
            val importedName = "$BOOK."
            val imported = File(f.mangaFile.parentFile, importedName)
            val importedChapter = File(imported, "Imported chapter").apply { check(mkdirs()) }
            val displayTitle = "Imported display title"
            val meta = File(imported, MANGA_META_FILE)
            meta.writeText(JSONObject().put("url", CAPTURE_URL).toString())
            onMain {
                f.model.bookName = ""
                f.model.initializeBook(displayTitle, importedName)
                f.model.bookName = displayTitle
                f.model.selectChapter(importedChapter.name, existing = true)
            }
            assertEquals(listOf(importedChapter.name), f.model.existingChapters())
            assertEquals(CAPTURE_URL, f.model.readMangaMeta(displayTitle))
            val capture = image(Color.BLUE)
            try {
                val cover = f.model.saveCover(capture, Rect(0, 0, SIZE, SIZE), displayTitle)
                assertEquals(
                    f.session.documentId(File(imported, "cover.jpg")),
                    DocumentsContract.getDocumentId(Uri.parse(checkNotNull(cover))),
                )
                assertEquals(cover, f.model.findCoverUri(displayTitle))
                assertFalse(File(f.mangaFile, "cover.jpg").exists())

                check(imported.renameTo(File(imported.parentFile, "Moved import")))
                val missing = f.model.saveCapture(capture, CAPTURE_URL) as CaptureSaveResult.Failed
                assertEquals(CaptureSaveError.MANGA_DIR, missing.reason)
                assertFalse(imported.exists())
                assertFalse(f.freshFile.exists())

                onMain {
                    f.model.bookName = importedName
                    f.model.selectChapter(CHAPTER, existing = true)
                }
                assertTrue(f.model.saveCapture(capture, CAPTURE_URL) is CaptureSaveResult.Saved)
                assertTrue(f.freshFile.isFile)
                assertFalse(imported.exists())
                f.assertPreviousUnchanged()
            } finally {
                capture.recycle()
            }
        }
    }

    @Test(timeout = 45_000)
    fun simultaneousSavesKeepBothPageUrlsAndPixels() = runBlocking {
        withFixture { f ->
            val first = image(Color.BLUE)
            val second = image(Color.GREEN)
            val gate = f.session.gateNextWrite(File(f.chapterFile, CAPTURE_META_FILE))
            try {
                coroutineScope {
                    val a = async(Dispatchers.IO) { f.model.saveCapture(first, CAPTURE_URL) }
                    try {
                        assertTrue("First capture must reach its metadata write", gate.awaitEntered(10_000))
                        val b = async(Dispatchers.IO) { f.model.saveCapture(second, "$CAPTURE_URL/next") }
                        val finishedWhileHeld = withTimeoutOrNull(1_500) { b.await() } != null
                        gate.release()
                        assertEquals(1, (a.await() as CaptureSaveResult.Saved).page)
                        assertEquals(2, (b.await() as CaptureSaveResult.Saved).page)
                        val urls = readMeta(f.chapter)
                        emitOnlineReaderFlow(
                            "concurrentCaptureUrls",
                            JSONObject().put(
                                "pagesWithUrls",
                                urls.size,
                            ).put("secondFinishedWhileHeld", finishedWhileHeld),
                        )
                        assertEquals(mapOf("001" to CAPTURE_URL, "002" to "$CAPTURE_URL/next"), urls)
                        assertArrayEquals(encoded(Color.BLUE), File(f.chapterFile, "001.png").readBytes())
                        assertArrayEquals(encoded(Color.GREEN), File(f.chapterFile, "002.png").readBytes())
                        f.assertPreviousUnchanged()
                    } finally {
                        gate.release()
                    }
                }
            } finally {
                if (!first.isRecycled) first.recycle()
                if (!second.isRecycled) second.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun providerWriteFailureRemovesFreshIncompletePageAndPreservesPreviousFile(): Unit = runBlocking {
        withFixture { fixture ->
            // The provider accepts an owned future document ID before createDocument creates it.
            val freshId = fixture.session.documentId(fixture.freshFile)
            fixture.session.failNextWriteDocumentId.set(freshId)
            val capture = image(Color.BLUE)
            try {
                val result = fixture.model.saveCapture(capture, CAPTURE_URL)
                assertTrue("A real provider write failure must be reported", result is CaptureSaveResult.Failed)
                assertEquals(CaptureSaveError.WRITE, (result as CaptureSaveResult.Failed).reason)
                assertNull(
                    "The exact-document provider fault must be consumed",
                    fixture.session.failNextWriteDocumentId.get(),
                )
                assertTrue(
                    "The fresh page must have reached provider creation",
                    ("image/png" to "001") in fixture.session.createRequests,
                )
                assertTrue(
                    "The fresh page must reach ContentResolver's truncating write path",
                    fixture.session.writeModes.any { it.first == freshId && it.second == "wt" },
                )
                fixture.assertPreviousUnchanged()
                assertFalse("The caller retains ownership of its input bitmap", capture.isRecycled)
                // This is deliberately the required behavior, not an assertion that preserves the bug.
                assertFalse(
                    "A rejected fresh write must remove the provider-created incomplete PNG",
                    fixture.freshFile.exists(),
                )
                assertNull("The failed page must not remain visible through SAF", fixture.chapter.findFile(PAGE))
                assertFalse(
                    "A failed new page must not be recorded in chapter metadata",
                    "001" in readMeta(fixture.chapter),
                )
                val retry = fixture.model.saveCapture(capture, CAPTURE_URL)
                assertTrue("The consumed one-shot fault must allow a normal retry", retry is CaptureSaveResult.Saved)
                retry as CaptureSaveResult.Saved
                assertEquals("A rejected fresh write must not consume a page number", 1, retry.page)
                val retryUri = Uri.parse(retry.path)
                assertEquals("The retry must still use real SAF storage", "content", retryUri.scheme)
                assertEquals(freshId, DocumentsContract.getDocumentId(retryUri))
                val retryBytes = fixture.read(retryUri)
                assertArrayEquals(fixture.freshFile.readBytes(), retryBytes)
                assertArrayEquals(
                    "The retry must persist a PNG",
                    byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10),
                    retryBytes.copyOfRange(0, 8),
                )
                val storedRetry = checkNotNull(BitmapFactory.decodeByteArray(retryBytes, 0, retryBytes.size)) {
                    "The retried PNG must decode"
                }
                try {
                    assertEquals(SIZE, storedRetry.width)
                    assertEquals(SIZE, storedRetry.height)
                    assertEquals(Color.BLUE, storedRetry.getPixel(SIZE / 2, SIZE / 2))
                } finally {
                    storedRetry.recycle()
                }
                assertEquals(CAPTURE_URL, readMeta(fixture.chapter)["001"])
                fixture.assertPreviousUnchanged()
            } finally {
                if (!capture.isRecycled) capture.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun successfulFreshCapturePersistsRealPngAndMetadataAndPreservesPreviousFile(): Unit = runBlocking {
        withFixture { fixture ->
            val capture = image(Color.BLUE)
            try {
                val result = fixture.model.saveCapture(capture, CAPTURE_URL)
                assertTrue("The normal SAF control must save successfully", result is CaptureSaveResult.Saved)
                result as CaptureSaveResult.Saved
                assertEquals(1, result.page)
                val savedUri = Uri.parse(result.path)
                assertEquals("The control must use actual SAF storage", "content", savedUri.scheme)
                assertEquals(fixture.session.documentId(fixture.freshFile), DocumentsContract.getDocumentId(savedUri))
                val providerBytes = fixture.read(savedUri)
                assertArrayEquals(
                    "SAF reads and owned backing bytes must agree",
                    fixture.freshFile.readBytes(),
                    providerBytes,
                )
                assertArrayEquals(
                    "The persisted page must have a PNG signature",
                    byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10),
                    providerBytes.copyOfRange(0, 8),
                )
                val stored = checkNotNull(BitmapFactory.decodeByteArray(providerBytes, 0, providerBytes.size)) {
                    "The persisted fresh page must be a decodable PNG"
                }
                try {
                    assertEquals(SIZE, stored.width)
                    assertEquals(SIZE, stored.height)
                    val actual = IntArray(SIZE * SIZE)
                    stored.getPixels(actual, 0, SIZE, 0, 0, SIZE, SIZE)
                    assertArrayEquals(IntArray(SIZE * SIZE) { Color.BLUE }, actual)
                } finally {
                    stored.recycle()
                }
                assertEquals(CAPTURE_URL, readMeta(fixture.chapter)["001"])
                assertEquals(CAPTURE_URL, readMangaMeta(fixture.manga))
                assertTrue(
                    "Chapter metadata must really exist on the provider",
                    File(fixture.chapterFile, CAPTURE_META_FILE).isFile,
                )
                assertTrue(
                    "Manga metadata must really exist on the provider",
                    File(fixture.mangaFile, MANGA_META_FILE).isFile,
                )
                assertTrue(
                    "The normal control must use the same truncating SAF write path",
                    fixture.session.writeModes.any {
                        it.first == fixture.session.documentId(fixture.freshFile) && it.second == "wt"
                    },
                )
                fixture.assertPreviousUnchanged()
                assertFalse("The caller retains ownership of its input bitmap", capture.isRecycled)
            } finally {
                if (!capture.isRecycled) capture.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun failedMetaReadOpenPreservesExistingUrlsAndRecoversOnRetry(): Unit = runBlocking {
        verifyExistingMetaFaultRecovery(
            armFault = { f, meta, _ -> f.session.failNextRead(meta, ReadFaultMode.OPEN) },
            assertConsumed = { f, id ->
                assertNull(f.session.nextReadFault.get())
                assertTrue(id in f.session.readOpens)
                assertEquals(1, f.session.readOpenFailures.get())
            },
        )
    }

    @Test(timeout = 30_000)
    fun shortMetaReadStreamPreservesExistingUrlsAndRecoversOnRetry(): Unit = runBlocking {
        verifyExistingMetaFaultRecovery(
            armFault = { f, meta, _ -> f.session.failNextRead(meta, ReadFaultMode.SHORT_STREAM) },
            assertConsumed = { f, id ->
                assertNull(f.session.nextReadFault.get())
                assertTrue(id in f.session.readOpens)
                assertEquals(257, f.session.shortReadBytes.get())
            },
        )
    }

    @Test(timeout = 30_000)
    fun truncatingMetaWritePreservesExistingUrlsAndRecoversOnRetry(): Unit = runBlocking {
        verifyExistingMetaFaultRecovery(
            armFault = { f, _, id ->
                f.session.failNextWriteDocumentId.set(id)
                AutoCloseable { f.session.failNextWriteDocumentId.set(null) }
            },
            assertConsumed = { f, id ->
                assertNull(f.session.failNextWriteDocumentId.get())
                assertTrue(f.session.writeModes.any { it.first == id && it.second == "wt" })
            },
        )
    }

    /** Seeded restart-state recovery control (distinct from a true SIGKILL crash). */
    @Test(timeout = 30_000)
    fun seededBackupMetaRecoversPreviousUrlsAndCleansStaleBackupOnFreshCapture(): Unit = runBlocking {
        withFixture { fixture ->
            val urlA = "$CAPTURE_URL/existing?pad=${"a".repeat(90)}"
            val urlB = "$CAPTURE_URL/prior?pad=${"b".repeat(90)}"
            val seedBytes = seedMetaBytes(urlA, urlB)
            val backupName = "$CAPTURE_META_FILE.previous"
            val backupDoc = requireNotNull(fixture.chapter.createFile(backupName))
            requireNotNull(context.contentResolver.openOutputStream(backupDoc.uri, "wt")).use { it.write(seedBytes) }
            val primaryDoc = requireNotNull(fixture.chapter.createFile(CAPTURE_META_FILE))
            requireNotNull(context.contentResolver.openOutputStream(primaryDoc.uri, "wt")).use {
                it.write(byteArrayOf(1, 2, 3))
            }
            assertEquals(mapOf("existing" to urlA, "prior" to urlB), readMeta(fixture.chapter))

            val capture = image(Color.BLUE)
            try {
                val saved = fixture.model.saveCapture(capture, "$CAPTURE_URL/recovered") as CaptureSaveResult.Saved
                assertEquals(1, saved.page)
                assertFalse("Caller must retain bitmap ownership", capture.isRecycled)
                assertArrayEquals(encoded(Color.BLUE), fixture.read(Uri.parse(saved.path)))
                assertArrayEquals(encoded(Color.BLUE), fixture.freshFile.readBytes())
                fixture.assertPreviousUnchanged()

                val metaFile = fixture.session.checked(File(fixture.chapterFile, CAPTURE_META_FILE))
                val publishedBytes = fixture.read(requireNotNull(fixture.chapter.findFile(CAPTURE_META_FILE)).uri)
                assertArrayEquals(metaFile.readBytes(), publishedBytes)
                assertEquals(
                    mapOf("existing" to urlA, "prior" to urlB, "001" to "$CAPTURE_URL/recovered"),
                    readMeta(fixture.chapter),
                )
                val json = JSONObject(publishedBytes.toString(Charsets.UTF_8))
                assertEquals("preserve-root-v1", json.optString("schemaTag"))
                assertEquals(
                    "keep-page-field",
                    json.getJSONObject("pages").getJSONObject("existing").optString("extra"),
                )
                assertFalse("Stale backup file must be cleaned", File(fixture.chapterFile, backupName).exists())
                assertNull("Stale backup must not remain visible through SAF", fixture.chapter.findFile(backupName))
            } finally {
                if (!capture.isRecycled) capture.recycle()
            }
        }
    }

    private fun seedMetaBytes(urlA: String, urlB: String): ByteArray =
        JSONObject().put("schemaTag", "preserve-root-v1").put(
            "pages",
            JSONObject()
                .put("existing", JSONObject().put("url", urlA).put("extra", "keep-page-field"))
                .put("prior", JSONObject().put("url", urlB)),
        ).toString().toByteArray(Charsets.UTF_8)

    private suspend fun verifyExistingMetaFaultRecovery(
        armFault: (Fixture, File, String) -> AutoCloseable,
        assertConsumed: (Fixture, String) -> Unit,
    ) = withFixture { fixture ->
        val urlA = "$CAPTURE_URL/existing?pad=${"a".repeat(90)}"
        val urlB = "$CAPTURE_URL/prior?pad=${"b".repeat(90)}"
        val seedBytes = seedMetaBytes(urlA, urlB)
        assertTrue("Seed metadata must exceed 257-byte short-read prefix", seedBytes.size > 257)
        val seededDoc = requireNotNull(fixture.chapter.createFile(CAPTURE_META_FILE))
        requireNotNull(context.contentResolver.openOutputStream(seededDoc.uri, "wt")).use { it.write(seedBytes) }
        val metaFile = fixture.session.checked(File(fixture.chapterFile, CAPTURE_META_FILE))
        val metaId = fixture.session.documentId(metaFile)
        assertArrayEquals(seedBytes, fixture.read(seededDoc.uri))
        assertEquals(mapOf("existing" to urlA, "prior" to urlB), readMeta(fixture.chapter))
        fixture.session.reads.clear()
        fixture.session.readOpens.clear()
        fixture.session.writeModes.clear()
        fixture.session.readOpenFailures.set(0)
        fixture.session.shortReadBytes.set(0)
        val first = image(Color.BLUE)
        val second = image(Color.GREEN)
        try {
            val savedFirst = armFault(fixture, metaFile, metaId).use {
                fixture.model.saveCapture(first, "$CAPTURE_URL/first")
            } as CaptureSaveResult.Saved
            assertEquals(1, savedFirst.page)
            assertConsumed(fixture, metaId)
            assertArrayEquals(encoded(Color.BLUE), fixture.read(Uri.parse(savedFirst.path)))
            assertArrayEquals(encoded(Color.BLUE), fixture.freshFile.readBytes())
            fixture.assertPreviousUnchanged()
            val afterFault = readMeta(fixture.chapter)
            assertEquals(urlA, afterFault["existing"])
            assertEquals(urlB, afterFault["prior"])
            assertArrayEquals(seedBytes, metaFile.readBytes())
            assertArrayEquals(seedBytes, fixture.read(seededDoc.uri))
            val retry = fixture.model.saveCapture(second, "$CAPTURE_URL/retry") as CaptureSaveResult.Saved
            assertEquals(2, retry.page)
            assertArrayEquals(encoded(Color.GREEN), fixture.read(Uri.parse(retry.path)))
            assertArrayEquals(encoded(Color.BLUE), fixture.freshFile.readBytes())
            fixture.assertPreviousUnchanged()
            val recoveredBytes = fixture.read(requireNotNull(fixture.chapter.findFile(CAPTURE_META_FILE)).uri)
            assertArrayEquals(metaFile.readBytes(), recoveredBytes)
            val recovered = readMeta(fixture.chapter)
            assertEquals(urlA, recovered["existing"])
            assertEquals(urlB, recovered["prior"])
            assertEquals("$CAPTURE_URL/retry", recovered["002"])
            val json = JSONObject(recoveredBytes.toString(Charsets.UTF_8))
            assertEquals("preserve-root-v1", json.optString("schemaTag"))
            assertEquals("keep-page-field", json.getJSONObject("pages").getJSONObject("existing").optString("extra"))
        } finally {
            if (!first.isRecycled) first.recycle()
            if (!second.isRecycled) second.recycle()
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlOpenReadFaultPreservesHomeUnknownFieldAndPixels(): Unit = runBlocking {
        verifyBookMetaReadFault(ReadFaultMode.OPEN) { f, metaId ->
            assertNull(f.session.nextReadFault.get())
            assertTrue(metaId in f.session.readOpens)
            assertEquals(1, f.session.readOpenFailures.get())
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlShortReadFaultPreservesHomeUnknownFieldAndPixels(): Unit = runBlocking {
        verifyBookMetaReadFault(ReadFaultMode.SHORT_STREAM) { f, metaId ->
            assertNull(f.session.nextReadFault.get())
            assertTrue(metaId in f.session.readOpens)
            assertEquals(257, f.session.shortReadBytes.get())
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlTruncatingWriteFaultRecoversHomeAndRepairsAboutBlank(): Unit = runBlocking {
        withFixture { f ->
            val homeUrl = "$CAPTURE_URL/book-home?pad=${"a".repeat(220)}"
            val updatedUrl = "$CAPTURE_URL/book-updated?pad=${"b".repeat(220)}"
            val homeBytes = f.seedMangaJson(MANGA_META_FILE, homeUrl, "keep-book-root")
            val metaFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
            val metaId = f.session.documentId(metaFile)
            f.clearSessionCounters()
            f.session.failNextWriteDocumentId.set(metaId)
            try {
                writeMangaMeta(context, f.manga, updatedUrl)
                assertNull("Write fault must be consumed before cleanup", f.session.failNextWriteDocumentId.get())
                assertTrue(f.session.writeModes.any { it.first == metaId && it.second == "wt" })
            } finally {
                f.session.failNextWriteDocumentId.set(null)
            }
            assertEquals(homeUrl, readMangaMeta(f.manga))
            assertArrayEquals(homeBytes, metaFile.readBytes())
            assertArrayEquals(homeBytes, f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))

            writeMangaMeta(context, f.manga, updatedUrl)
            assertEquals(updatedUrl, readMangaMeta(f.manga))
            val updatedBytes = f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri)
            assertArrayEquals(metaFile.readBytes(), updatedBytes)
            val updatedJson = JSONObject(updatedBytes.toString(Charsets.UTF_8))
            assertEquals(updatedUrl, updatedJson.getString("url"))
            assertEquals("keep-book-root", updatedJson.optString("bookSchemaTag"))

            // Invalid about:blank primary must still be repaired on a real capture save.
            f.seedMangaJson(MANGA_META_FILE, "about:blank", null)
            val blue = image(Color.BLUE)
            try {
                val saved = f.model.saveCapture(blue, "$CAPTURE_URL/repaired") as CaptureSaveResult.Saved
                assertEquals(1, saved.page)
                assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(saved.path)))
                f.assertPreviousUnchanged()
                assertEquals("$CAPTURE_URL/repaired", readMangaMeta(f.manga))
            } finally {
                if (!blue.isRecycled) blue.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlFailedMigrationAndCorruptPrimaryDoNotMaskLegacySecondRead(): Unit = runBlocking {
        withFixture { f ->
            val homeUrl = "$CAPTURE_URL/book-legacy?pad=${"a".repeat(220)}"
            val legacyBytes = f.seedMangaJson(MANGA_META_FILE_LEGACY, homeUrl, "keep-book-root")
            val primaryFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
            val legacyFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE_LEGACY))
            val futurePrimaryId = f.session.documentId(primaryFile)
            f.clearSessionCounters()
            f.session.failNextWriteDocumentId.set(futurePrimaryId)
            try {
                assertEquals(homeUrl, readMangaMeta(f.manga))
                assertNull("Migration fault must be consumed before cleanup", f.session.failNextWriteDocumentId.get())
            } finally {
                f.session.failNextWriteDocumentId.set(null)
            }
            assertTrue(legacyFile.isFile)
            assertArrayEquals(legacyBytes, legacyFile.readBytes())
            // Ensure primary is explicitly corrupted before the second read, even if rollback deleted it.
            val corruptDoc = f.manga.findFile(MANGA_META_FILE) ?: requireNotNull(f.manga.createFile(MANGA_META_FILE))
            requireNotNull(context.contentResolver.openOutputStream(corruptDoc.uri, "wt")).use {
                it.write(byteArrayOf(1, 2, 3))
            }
            assertEquals("Corrupt primary must not mask valid legacy URL", homeUrl, readMangaMeta(f.manga))
            val blue = image(Color.BLUE)
            try {
                val saved = f.model.saveCapture(blue, "$CAPTURE_URL/deep-after-legacy") as CaptureSaveResult.Saved
                assertEquals(1, saved.page)
                assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(saved.path)))
                f.assertPreviousUnchanged()
                assertEquals(homeUrl, readMangaMeta(f.manga))
                val activeJson = listOf(MANGA_META_FILE, MANGA_META_FILE_LEGACY).firstNotNullOf { name ->
                    f.manga.findFile(name)?.let { doc ->
                        runCatching { JSONObject(f.read(doc.uri).toString(Charsets.UTF_8)) }.getOrNull()
                    }
                }
                assertEquals(homeUrl, activeJson.getString("url"))
                assertEquals("keep-book-root", activeJson.optString("bookSchemaTag"))
            } finally {
                if (!blue.isRecycled) blue.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun localRefreshDiscoversSameSizeArchiveReplacementAtSameTimestampOnSaf(): Unit = runBlocking {
        withFixture { f ->
            val fs = LocalSourceFileSystem(f.storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            val document = requireNotNull(f.manga.createFile("Chapter.cbz"))
            val backing = f.session.checked(File(f.mangaFile, "Chapter.cbz"))
            val xml = "<ComicInfo><Series>Replaced series</Series></ComicInfo>".toByteArray()
            fun archive(entry: String): ByteArray {
                val output = ByteArrayOutputStream()
                ZipOutputStream(output).use { zip ->
                    zip.putNextEntry(ZipEntry(entry).apply { time = 946684800000L })
                    zip.write(xml)
                    zip.closeEntry()
                }
                return output.toByteArray()
            }
            fun write(bytes: ByteArray) {
                requireNotNull(context.contentResolver.openOutputStream(document.uri, "wt")).use { it.write(bytes) }
            }
            fun book() = SManga.create().apply {
                url = BOOK
                title = BOOK
            }

            val initial = archive("OtherName.xml")
            val updated = archive("ComicInfo.xml")
            assertEquals(initial.size, updated.size)
            write(initial)
            val modified = backing.lastModified()
            val listed = requireNotNull(f.manga.findFile("Chapter.cbz"))
            val initialSize = listed.length()
            val initialTime = listed.lastModified()
            assertEquals(BOOK, source.getMangaUpdate(book(), emptyList(), true, false).manga.title)
            assertTrue(requireNotNull(f.manga.findFile(".noxml")).isFile)
            assertNull(f.manga.findFile("ComicInfo.xml"))

            write(updated)
            assertTrue(backing.setLastModified(modified))
            val replaced = requireNotNull(f.manga.findFile("Chapter.cbz"))
            assertEquals(document.uri, replaced.uri)
            assertEquals(initialSize, replaced.length())
            assertEquals(initialTime, replaced.lastModified())
            assertEquals("Replaced series", source.getMangaUpdate(book(), emptyList(), true, false).manga.title)
            assertArrayEquals(xml, f.read(requireNotNull(f.manga.findFile("ComicInfo.xml")).uri))
            assertArrayEquals(updated, f.read(replaced.uri))
        }
    }

    @Test(timeout = 30_000)
    fun localRefreshFindsNewChapterXmlOnSafAndPreservesMarkerDirectory(): Unit = runBlocking {
        withFixture { f ->
            val chapterOnly = requireNotNull(f.chapter.createFile("ComicInfo.xml"))
            val chapterBytes = "<ComicInfo><Title>Chapter title only</Title></ComicInfo>".toByteArray()
            requireNotNull(context.contentResolver.openOutputStream(chapterOnly.uri, "wt")).use {
                it.write(chapterBytes)
            }
            val marker = requireNotNull(f.manga.createDirectory(".noxml"))
            val note = requireNotNull(marker.createFile("keep.txt"))
            val noteBytes = "user note".toByteArray()
            requireNotNull(context.contentResolver.openOutputStream(note.uri, "wt")).use { it.write(noteBytes) }
            val fs = LocalSourceFileSystem(f.storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            fun book() = SManga.create().apply {
                url = BOOK
                title = BOOK
            }
            source.getMangaUpdate(book(), emptyList(), true, false)
            assertNull(f.manga.findFile("ComicInfo.xml"))
            val chapter = requireNotNull(f.manga.createDirectory("New folder chapter"))
            val embedded = requireNotNull(chapter.createFile("ComicInfo.xml"))
            val bytes = "<ComicInfo><Series>New folder series</Series></ComicInfo>".toByteArray()
            requireNotNull(context.contentResolver.openOutputStream(embedded.uri, "wt")).use { it.write(bytes) }

            repeat(2) {
                assertEquals("New folder series", source.getMangaUpdate(book(), emptyList(), true, false).manga.title)
                assertArrayEquals(bytes, f.read(requireNotNull(f.manga.findFile("ComicInfo.xml")).uri))
                assertArrayEquals(noteBytes, f.read(note.uri))
                assertArrayEquals(chapterBytes, f.read(chapterOnly.uri))
            }
        }
    }

    @Test(timeout = 30_000)
    fun localRefreshImportsSupportedFieldsAndPreservesMixedJsonOnSaf(): Unit = runBlocking {
        withFixture { f ->
            val details = requireNotNull(f.manga.createFile("details.json"))
            val bytes = """{"title":"Imported title","bookmarks":[2,7]}""".toByteArray()
            requireNotNull(context.contentResolver.openOutputStream(details.uri, "wt")).use { it.write(bytes) }
            val fs = LocalSourceFileSystem(f.storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            repeat(2) {
                val manga = SManga.create().apply {
                    url = BOOK
                    title = BOOK
                }
                val updated = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false)
                assertEquals("Imported title", updated.manga.title)
                val xml = requireNotNull(f.manga.findFile("ComicInfo.xml"))
                assertTrue(f.read(xml.uri).toString(Charsets.UTF_8).contains("Imported title"))
                assertArrayEquals(bytes, f.read(requireNotNull(f.manga.findFile("details.json")).uri))
            }
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlLocalSourceRefreshMigratesDetailsJsonAndPreservesLegacyUrl(): Unit = runBlocking {
        withFixture { f ->
            val homeUrl = "$CAPTURE_URL/book-coexist?pad=${"a".repeat(220)}"
            val legacyBytes = f.seedMangaJson(MANGA_META_FILE_LEGACY, homeUrl, "keep-book-root")
            val detailsDoc = requireNotNull(f.manga.createFile("details.json"))
            val detailsBytes = JSONObject()
                .put("title", "Neutral Coexist Title")
                .put("author", "Neutral Author")
                .toString()
                .toByteArray(Charsets.UTF_8)
            requireNotNull(context.contentResolver.openOutputStream(detailsDoc.uri, "wt")).use {
                it.write(detailsBytes)
            }
            val fs = LocalSourceFileSystem(f.storage)
            val localSource = LocalSource(context, fs, LocalCoverManager(context, fs))
            val smanga = SManga.create().apply {
                url = BOOK
                title = BOOK
            }
            val updated = localSource.getMangaUpdate(smanga, emptyList(), fetchDetails = true, fetchChapters = false)
            assertEquals("Neutral Coexist Title", updated.manga.title)
            val comicInfo = File(f.mangaFile, "ComicInfo.xml")
            assertTrue("Valid legacy details.json must migrate to ComicInfo.xml", comicInfo.isFile)
            assertTrue(comicInfo.readText().contains("Neutral Coexist Title"))
            assertFalse("Migrated details.json must be removed", File(f.mangaFile, "details.json").exists())
            assertArrayEquals(legacyBytes, File(f.mangaFile, MANGA_META_FILE_LEGACY).readBytes())
            assertEquals(homeUrl, readMangaMeta(f.manga))
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlUnknownSizeRepeatedShortReadPreservesLargeHomeAndPixels(): Unit = runBlocking {
        withFixture { f ->
            val homeUrl = "$CAPTURE_URL/book-home-500?pad=${"a".repeat(480)}"
            val homeBytes = f.seedMangaJson(MANGA_META_FILE, homeUrl, "keep-book-root")
            assertTrue("Seeded HOME metadata must be at least 500 bytes", homeBytes.size >= 500)
            val metaFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
            val metaId = f.session.documentId(metaFile)
            f.clearSessionCounters()
            val first = image(Color.BLUE)
            val second = image(Color.GREEN)
            try {
                f.session.hideDocumentSize(metaFile).use {
                    assertTrue(requireNotNull(f.manga.findFile(MANGA_META_FILE)).length() <= 0L)
                    val savedFirst = f.session.failNextRead(metaFile, ReadFaultMode.SHORT_STREAM, count = 2).use {
                        f.model.saveCapture(first, "$CAPTURE_URL/deep-unknown-short")
                    } as CaptureSaveResult.Saved
                    assertEquals(1, savedFirst.page)
                    assertEquals(2, f.session.readFaultHits.get())
                    assertEquals(257, f.session.shortReadBytes.get())
                    assertTrue(f.session.readOpens.count { it == metaId } >= 2)
                    assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(savedFirst.path)))
                    assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                    f.assertPreviousUnchanged()
                }
                assertArrayEquals(homeBytes, metaFile.readBytes())
                assertArrayEquals(homeBytes, f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))
                assertEquals(homeUrl, readMangaMeta(f.manga))

                f.clearSessionCounters()
                f.session.hideDocumentSize(metaFile).use {
                    assertTrue(requireNotNull(f.manga.findFile(MANGA_META_FILE)).length() <= 0L)
                    assertEquals(homeUrl, readMangaMeta(f.manga))
                    f.session.writeModes.clear()
                    val savedSecond = f.model.saveCapture(
                        second,
                        "$CAPTURE_URL/deep-unknown-full",
                    ) as CaptureSaveResult.Saved
                    assertEquals(2, savedSecond.page)
                    assertArrayEquals(encoded(Color.GREEN), f.read(Uri.parse(savedSecond.path)))
                    assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                    f.assertPreviousUnchanged()
                    assertTrue(
                        "Unknown-size readable HOME must not be rewritten on normal capture",
                        f.session.writeModes.none { it.first == metaId },
                    )
                }
                assertArrayEquals(homeBytes, metaFile.readBytes())
                assertArrayEquals(homeBytes, f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))
            } finally {
                if (!first.isRecycled) first.recycle()
                if (!second.isRecycled) second.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlRepairsDeclaredEmptyFileButPreservesUnknownSizeEmptyRead(): Unit = runBlocking {
        withFixture { f ->
            val doc = requireNotNull(f.manga.createFile(MANGA_META_FILE))
            val metaFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
            assertEquals(0L, doc.length())
            val blue = image(Color.BLUE)
            try {
                f.session.hideDocumentSize(metaFile).use {
                    val saved = f.model.saveCapture(blue, "$CAPTURE_URL/ambiguous") as CaptureSaveResult.Saved
                    assertEquals(1, saved.page)
                    assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(saved.path)))
                    assertArrayEquals(byteArrayOf(), metaFile.readBytes())
                }
                val saved = f.model.saveCapture(blue, "$CAPTURE_URL/repaired-known-size") as CaptureSaveResult.Saved
                assertEquals(2, saved.page)
                assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(saved.path)))
                assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                f.assertPreviousUnchanged()
                assertEquals("$CAPTURE_URL/repaired-known-size", readMangaMeta(f.manga))
                assertArrayEquals(metaFile.readBytes(), f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))
            } finally {
                if (!blue.isRecycled) blue.recycle()
            }
        }
    }

    private suspend fun verifyBookMetaReadFault(
        mode: ReadFaultMode,
        assertConsumed: (Fixture, String) -> Unit,
    ) = withFixture { f ->
        val homeUrl = "$CAPTURE_URL/book-home?pad=${"a".repeat(220)}"
        val homeBytes = f.seedMangaJson(MANGA_META_FILE, homeUrl, "keep-book-root")
        assertTrue("HOME metadata must exceed 257-byte short-read prefix", homeBytes.size > 257)
        val metaFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
        val metaId = f.session.documentId(metaFile)
        f.clearSessionCounters()
        val first = image(Color.BLUE)
        val second = image(Color.GREEN)
        try {
            val savedFirst = f.session.failNextRead(metaFile, mode).use {
                f.model.saveCapture(first, "$CAPTURE_URL/deep-1")
            } as CaptureSaveResult.Saved
            assertEquals(1, savedFirst.page)
            assertConsumed(f, metaId)
            assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(savedFirst.path)))
            assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
            f.assertPreviousUnchanged()
            assertArrayEquals(homeBytes, metaFile.readBytes())
            assertArrayEquals(homeBytes, f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))
            assertEquals(homeUrl, readMangaMeta(f.manga))

            // Follow-up normal save must succeed and perform no rewrite of valid HOME metadata.
            f.session.writeModes.clear()
            val savedSecond = f.model.saveCapture(second, "$CAPTURE_URL/deep-2") as CaptureSaveResult.Saved
            assertEquals(2, savedSecond.page)
            assertArrayEquals(encoded(Color.GREEN), f.read(Uri.parse(savedSecond.path)))
            assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
            f.assertPreviousUnchanged()
            assertTrue(
                "Valid HOME must not be rewritten on normal capture",
                f.session.writeModes.none { it.first == metaId },
            )
            assertArrayEquals(homeBytes, metaFile.readBytes())
            assertArrayEquals(homeBytes, f.read(requireNotNull(f.manga.findFile(MANGA_META_FILE)).uri))
            assertEquals(homeUrl, readMangaMeta(f.manga))
        } finally {
            if (!first.isRecycled) first.recycle()
            if (!second.isRecycled) second.recycle()
        }
    }

    @Test(timeout = 30_000)
    fun bookUrlLegacyOnlyUnknownSizeShortReadPreservesAuthoritativeHome(): Unit = runBlocking {
        withFixture { f ->
            val homeUrl = "$CAPTURE_URL/legacy-only-home?pad=${"a".repeat(480)}"
            val legacyBytes = f.seedMangaJson(MANGA_META_FILE_LEGACY, homeUrl, "keep-legacy-root")
            assertTrue("Seeded legacy HOME metadata must exceed 500 bytes", legacyBytes.size > 500)
            assertNull(f.manga.findFile(MANGA_META_FILE))
            val legacyFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE_LEGACY))
            val primaryFile = f.session.checked(File(f.mangaFile, MANGA_META_FILE))
            val legacyId = f.session.documentId(legacyFile)
            f.clearSessionCounters()
            val blue = image(Color.BLUE)
            try {
                f.session.hideDocumentSize(legacyFile).use {
                    assertTrue(requireNotNull(f.manga.findFile(MANGA_META_FILE_LEGACY)).length() <= 0L)
                    val saved = f.session.failNextRead(legacyFile, ReadFaultMode.SHORT_STREAM, count = 2).use {
                        f.model.saveCapture(blue, "$CAPTURE_URL/deep-legacy-only")
                    } as CaptureSaveResult.Saved
                    assertEquals(1, saved.page)
                    assertTrue("Short-read fault on legacy must be consumed", f.session.readFaultHits.get() >= 1)
                    assertEquals(257, f.session.shortReadBytes.get())
                    assertTrue(legacyId in f.session.readOpens)
                    assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(saved.path)))
                    assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                    f.assertPreviousUnchanged()
                }
                assertTrue("Authoritative legacy HOME must survive short read", legacyFile.isFile)
                assertArrayEquals(legacyBytes, legacyFile.readBytes())
                assertFalse("Primary must not be created with DEEP_URL", primaryFile.exists())
                assertEquals(homeUrl, readMangaMeta(f.manga))
                val active = f.manga.findFile(MANGA_META_FILE)
                    ?: requireNotNull(f.manga.findFile(MANGA_META_FILE_LEGACY))
                val activeJson = JSONObject(f.read(active.uri).toString(Charsets.UTF_8))
                assertEquals(homeUrl, activeJson.getString("url"))
                assertEquals("keep-legacy-root", activeJson.optString("bookSchemaTag"))
            } finally {
                if (!blue.isRecycled) blue.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun chapterMetaPrimaryUnknownSizeShortReadDoesNotRevertToStalePrevious(): Unit = runBlocking {
        withFixture { f ->
            val latestExistingUrl = "$CAPTURE_URL/existing-latest?pad=${"a".repeat(180)}"
            val latestNewerUrl = "$CAPTURE_URL/newer-latest?pad=${"b".repeat(180)}"
            val staleExistingUrl = "$CAPTURE_URL/existing-stale"
            val latestBytes = JSONObject()
                .put("schemaTag", "latest-chapter-v2")
                .put(
                    "pages",
                    JSONObject()
                        .put("existing", JSONObject().put("url", latestExistingUrl).put("extra", "latest-extra"))
                        .put("newer", JSONObject().put("url", latestNewerUrl).put("note", "must-not-vanish")),
                ).toString().toByteArray(Charsets.UTF_8)
            val staleBytes = JSONObject()
                .put("schemaTag", "stale-chapter-v1")
                .put("pages", JSONObject().put("existing", JSONObject().put("url", staleExistingUrl)))
                .toString().toByteArray(Charsets.UTF_8)
            assertTrue("Latest chapter map must exceed 500 bytes", latestBytes.size > 500)

            val backupName = "$CAPTURE_META_FILE.previous"
            val primaryDoc = requireNotNull(f.chapter.createFile(CAPTURE_META_FILE))
            requireNotNull(context.contentResolver.openOutputStream(primaryDoc.uri, "wt")).use { it.write(latestBytes) }
            val backupDoc = requireNotNull(f.chapter.createFile(backupName))
            requireNotNull(context.contentResolver.openOutputStream(backupDoc.uri, "wt")).use { it.write(staleBytes) }
            val primaryFile = f.session.checked(File(f.chapterFile, CAPTURE_META_FILE))
            val primaryId = f.session.documentId(primaryFile)
            assertArrayEquals(latestBytes, f.read(primaryDoc.uri))
            assertEquals(mapOf("existing" to latestExistingUrl, "newer" to latestNewerUrl), readMeta(f.chapter))

            // Read-only UI fallback may temporarily display stale .previous without modifying primary.
            f.clearSessionCounters()
            f.session.hideDocumentSize(primaryFile).use {
                assertTrue(requireNotNull(f.chapter.findFile(CAPTURE_META_FILE)).length() <= 0L)
                val uiFallback = f.session.failNextRead(primaryFile, ReadFaultMode.SHORT_STREAM, count = 1).use {
                    readMeta(f.chapter)
                }
                assertEquals(mapOf("existing" to staleExistingUrl), uiFallback)
                assertArrayEquals(latestBytes, primaryFile.readBytes())
            }

            f.clearSessionCounters()
            val first = image(Color.BLUE)
            val second = image(Color.GREEN)
            try {
                f.session.hideDocumentSize(primaryFile).use {
                    val savedFirst = f.session.failNextRead(primaryFile, ReadFaultMode.SHORT_STREAM, count = 2).use {
                        f.model.saveCapture(first, "$CAPTURE_URL/new-under-fault")
                    } as CaptureSaveResult.Saved
                    assertEquals(1, savedFirst.page)
                    assertEquals(2, f.session.readFaultHits.get())
                    assertEquals(257, f.session.shortReadBytes.get())
                    assertTrue(primaryId in f.session.readOpens)
                    assertArrayEquals(encoded(Color.BLUE), f.read(Uri.parse(savedFirst.path)))
                    assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                    f.assertPreviousUnchanged()
                }
                assertArrayEquals(
                    "Primary must not be overwritten with stale backup",
                    latestBytes,
                    primaryFile.readBytes(),
                )
                assertArrayEquals(latestBytes, f.read(requireNotNull(f.chapter.findFile(CAPTURE_META_FILE)).uri))
                assertEquals(mapOf("existing" to latestExistingUrl, "newer" to latestNewerUrl), readMeta(f.chapter))

                val savedSecond = f.model.saveCapture(second, "$CAPTURE_URL/retry-normal") as CaptureSaveResult.Saved
                assertEquals(2, savedSecond.page)
                assertArrayEquals(encoded(Color.GREEN), f.read(Uri.parse(savedSecond.path)))
                assertArrayEquals(encoded(Color.BLUE), f.freshFile.readBytes())
                f.assertPreviousUnchanged()
                val recoveredBytes = f.read(requireNotNull(f.chapter.findFile(CAPTURE_META_FILE)).uri)
                assertArrayEquals(primaryFile.readBytes(), recoveredBytes)
                val recoveredUrls = readMeta(f.chapter)
                assertEquals(latestExistingUrl, recoveredUrls["existing"])
                assertEquals(latestNewerUrl, recoveredUrls["newer"])
                assertEquals("$CAPTURE_URL/retry-normal", recoveredUrls["002"])
                val json = JSONObject(recoveredBytes.toString(Charsets.UTF_8))
                assertEquals("latest-chapter-v2", json.optString("schemaTag"))
                val pages = json.getJSONObject("pages")
                assertEquals("latest-extra", pages.getJSONObject("existing").optString("extra"))
                assertEquals("must-not-vanish", pages.getJSONObject("newer").optString("note"))
                assertFalse("Stale backup must be cleaned after good update", File(f.chapterFile, backupName).exists())
            } finally {
                if (!first.isRecycled) first.recycle()
                if (!second.isRecycled) second.recycle()
            }
        }
    }

    @Test(timeout = 30_000)
    fun localCoverCanReadItsOwnDocumentThroughAnAliasAndReplaceItWithAShorterImage(): Unit = runBlocking {
        withFixture { f ->
            val covers = LocalCoverManager(context, LocalSourceFileSystem(f.storage))
            val manga = SManga.create().apply { url = BOOK }
            val shorter = failureEncoded(Color.BLUE)
            val pixels = IntArray(SIZE * SIZE) { i -> Color.rgb(i % 251, i % 157, i % 97) }
            val bitmap = Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
            val original = try {
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            check(original.size > maxOf(shorter.size, 257))
            val cover = requireNotNull(covers.update(manga, original.inputStream()))
            val file = f.session.checked(File(f.mangaFile, "cover.jpg"))
            val alias = DocumentsContract.buildDocumentUri(
                requireNotNull(cover.uri.authority),
                f.session.documentId(file),
            )
            assertFalse(alias == cover.uri)
            assertArrayEquals(original, f.read(alias))
            val input = requireNotNull(context.contentResolver.openInputStream(alias))
            assertEquals(cover.uri, covers.update(manga, input)?.uri)
            assertArrayEquals("Selecting another URI for this cover preserves all bytes", original, file.readBytes())
            f.session.failNextRead(file, SafAliasDocumentsProvider.ReadFaultMode.STREAM_ERROR).use {
                assertThrows(IOException::class.java) {
                    covers.update(manga, requireNotNull(context.contentResolver.openInputStream(alias)))
                }
            }
            assertArrayEquals(original, f.read(alias))
            assertEquals(cover.uri, covers.update(manga, shorter.inputStream())?.uri)
            assertArrayEquals(shorter, f.read(cover.uri))
            assertArrayEquals(shorter, file.readBytes())
            assertEquals(cover.uri.toString(), manga.thumbnail_url)
        }
    }

    @Test(timeout = 30_000)
    fun localCoverRestoresPreviousDocumentAfterProviderTruncatesAndThrows(): Unit = runBlocking {
        withFixture { f ->
            val covers = LocalCoverManager(context, LocalSourceFileSystem(f.storage))
            val manga = SManga.create().apply { url = BOOK }
            val previous = failureEncoded(Color.BLUE)
            val replacement = failureEncoded(Color.GREEN)
            val cover = requireNotNull(covers.update(manga, previous.inputStream()))
            val file = f.session.checked(File(f.mangaFile, "cover.jpg"))
            f.session.failNextWriteDocumentId.set(f.session.documentId(file))

            assertThrows(IOException::class.java) { covers.update(manga, replacement.inputStream()) }
            assertNull(f.session.failNextWriteDocumentId.get())
            assertArrayEquals("Existing cover survives provider-side truncation", previous, file.readBytes())
            assertArrayEquals(previous, f.read(cover.uri))
            assertEquals(cover.uri.toString(), manga.thumbnail_url)
            assertEquals(cover.uri, covers.update(manga, replacement.inputStream())?.uri)
            assertArrayEquals(replacement, file.readBytes())
            assertArrayEquals(replacement, f.read(cover.uri))
        }
    }

    @Test(timeout = 30_000)
    fun localChapterRefreshKeepsCustomCoverWhenThumbnailIsMissingOrStale(): Unit = runBlocking {
        withFixture { f ->
            val fs = LocalSourceFileSystem(f.storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            val custom = failureEncoded(Color.MAGENTA)
            val cover = requireNotNull(f.manga.createFile("cover.png"))
            requireNotNull(context.contentResolver.openOutputStream(cover.uri, "wt")).use { it.write(custom) }
            for (oldUrl in listOf(null, f.chapter.uri.toString())) {
                val manga = SManga.create().apply {
                    url = BOOK
                    title = BOOK
                    thumbnail_url = oldUrl
                }
                f.clearSessionCounters()
                val updated = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
                assertEquals(1, updated.chapters.size)
                assertArrayEquals("Existing custom cover bytes", custom, File(f.mangaFile, "cover.png").readBytes())
                assertEquals(cover.uri.toString(), updated.manga.thumbnail_url)
                assertTrue("Existing cover must not be rewritten", f.session.writeModes.isEmpty())
                assertFalse(f.session.documentId(File(f.chapterFile, PREVIOUS)) in f.session.readOpens)
            }
        }
    }

    @Test(timeout = 30_000)
    fun localChapterRefreshRegeneratesMissingCoverDespiteStoredThumbnail(): Unit = runBlocking {
        withFixture { f ->
            val fs = LocalSourceFileSystem(f.storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            val removed = requireNotNull(f.manga.createFile("cover.png"))
            val manga = SManga.create().apply {
                url = BOOK
                title = BOOK
                thumbnail_url = removed.uri.toString()
            }
            check(removed.delete())
            val updated = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
            assertEquals(1, updated.chapters.size)
            val cover = requireNotNull(f.manga.findFile("cover.jpg")) { "Chapter refresh must regenerate the cover" }
            assertEquals(cover.uri.toString(), updated.manga.thumbnail_url)
            assertArrayEquals(encoded(Color.WHITE), f.read(cover.uri))
            assertArrayEquals(encoded(Color.WHITE), File(f.mangaFile, "cover.jpg").readBytes())
        }
    }

    @Test(timeout = 30_000)
    fun manualCoverEditPersistsTheDocumentUriAndPreservesItOnFailure(): Unit = runBlocking {
        withFixture { f ->
            val local = requireNotNull(f.storage.getLocalSourceDirectory())
            val covers = LocalCoverManager(context, LocalSourceFileSystem(f.storage))
            val repository = Injekt.get<MangaRepository>()
            val driver = Injekt.get<SqlDriver>()
            val image = failureEncoded(Color.GREEN)
            for (priorUri in listOf(null, f.chapter.uri.toString())) {
                val slug = "manual-cover-${f.session.id}-${priorUri == null}"
                val directory = requireNotNull(local.createDirectory(slug))
                check(repository.getMangaByUrlAndSourceId(slug, LocalSource.ID) == null)
                val manga = Manga.create().copy(
                    source = LocalSource.ID,
                    url = slug,
                    title = slug,
                    thumbnailUrl = priorUri,
                )
                val row = repository.insertNetworkManga(listOf(manga)).single()
                try {
                    row.editCover(covers, image.inputStream())
                    val saved = repository.getMangaById(row.id)
                    val cover = requireNotNull(directory.findFile("cover.jpg"))
                    assertArrayEquals(image, f.read(cover.uri))
                    assertEquals(
                        "Persist the document returned by the cover manager",
                        cover.uri.toString(),
                        saved.thumbnailUrl,
                    )
                    assertTrue(saved.coverLastModified > row.coverLastModified)
                    try {
                        saved.editCover(covers, byteArrayOf().inputStream())
                        error("Empty cover input was accepted")
                    } catch (_: IOException) {
                        assertEquals(saved, repository.getMangaById(row.id))
                        assertArrayEquals(image, f.read(cover.uri))
                    }
                } finally {
                    check(
                        driver.execute(null, "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?", 3) {
                            bindLong(0, row.id)
                            bindLong(1, LocalSource.ID)
                            bindString(2, slug)
                        }.await() == 1L,
                    )
                    driver.notifyListeners("mangas")
                }
            }
        }
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        assertEquals("Isolated audit installation required", "app.yomitori.yakuyomi.audit", context.packageName)
        val session = SafAliasDocumentsProvider.createSession(context)
        val models = ViewModelStore()
        var storage: StorageManager? = null
        var storageStopped = false
        var failure: Throwable? = null
        try {
            val authority = context.packageManager.getProviderInfo(
                ComponentName(context, SafAliasDocumentsProvider::class.java),
                0,
            ).authority
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-a")
            val storagePreferences = StoragePreferences(
                object : FolderProvider {
                    override fun directory(): File = session.directory
                    override fun path(): String = tree.toString()
                },
                InMemoryPreferenceStore(),
            )
            val privateStorage = StorageManager(context, storagePreferences).also { storage = it }
            val local = requireNotNull(privateStorage.getLocalSourceDirectory())
            assertEquals("The real StorageManager must resolve a content tree", "content", local.uri.scheme)
            val manga = requireNotNull(local.createDirectory(BOOK))
            val chapter = requireNotNull(manga.createDirectory(CHAPTER))
            val previous = requireNotNull(chapter.createFile(PREVIOUS))
            val previousBytes = encoded(Color.WHITE)
            context.contentResolver.openOutputStream(previous.uri, "wt").use { output ->
                requireNotNull(output).write(previousBytes)
            }
            val model = CaptureViewModel(
                context.applicationContext as Application,
                privateStorage,
                UiPreferences(InMemoryPreferenceStore()),
            )
            onMain {
                models.put("private-fresh-capture", model)
                model.bookName = BOOK
                model.selectChapter(CHAPTER, existing = false)
            }
            model.saveSiteSetting(CAPTURE_URL, CaptureSiteSetting(autoTrim = false))
            session.createRequests.clear()
            session.writeModes.clear()
            block(Fixture(session, privateStorage, manga, chapter, model, previousBytes))
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            fun cleanup(block: () -> Unit) {
                try {
                    block()
                } catch (caught: Throwable) {
                    if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                }
            }
            cleanup { onMain { models.clear() } }
            cleanup {
                storage?.let { privateStorage ->
                    val scope = StorageManager::class.java.getDeclaredField("scope").apply { isAccessible = true }
                        .get(privateStorage) as CoroutineScope
                    scope.cancel()
                    runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]?.join() } }
                }
                storageStopped = true
            }
            cleanup {
                // Session.close only deletes its UUID-owned cache root after checking its identity.
                // Retain an unexpectedly live worker's files instead of racing their removal.
                check(storageStopped) { "Private storage did not stop; retaining its owned fixture" }
                check(
                    session.directory.canonicalFile ==
                        File(context.cacheDir.canonicalFile, "saf-alias-${session.id}"),
                )
                session.close()
            }
        }
        failure?.let { throw it }
    }

    private inner class Fixture(
        val session: SafAliasDocumentsProvider.Session,
        val storage: StorageManager,
        val manga: UniFile,
        val chapter: UniFile,
        val model: CaptureViewModel,
        private val previousBytes: ByteArray,
    ) {
        val mangaFile = session.checked(File(session.directory, "local/$BOOK"))
        val chapterFile = session.checked(File(mangaFile, CHAPTER))
        val freshFile = session.checked(File(chapterFile, PAGE))

        fun read(uri: Uri): ByteArray =
            requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

        fun assertPreviousUnchanged() {
            val previous = requireNotNull(chapter.findFile(PREVIOUS))
            assertArrayEquals("Existing bytes must survive a new-page save attempt", previousBytes, read(previous.uri))
            assertArrayEquals(previousBytes, File(chapterFile, PREVIOUS).readBytes())
        }

        fun seedMangaJson(name: String, url: String, extraTag: String?): ByteArray {
            val json = JSONObject().put("url", url).apply { if (extraTag != null) put("bookSchemaTag", extraTag) }
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            val doc = manga.findFile(name) ?: requireNotNull(manga.createFile(name))
            requireNotNull(context.contentResolver.openOutputStream(doc.uri, "wt")).use { it.write(bytes) }
            assertArrayEquals(bytes, read(doc.uri))
            return bytes
        }

        fun clearSessionCounters() {
            session.reads.clear()
            session.readOpens.clear()
            session.writeModes.clear()
            session.readFaultHits.set(0)
            session.readOpenFailures.set(0)
            session.shortReadBytes.set(0)
        }
    }

    private fun onMain(block: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        failure?.let { throw it }
    }

    private fun image(color: Int): Bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(color) }

    private fun encoded(color: Int): ByteArray = image(color).let { bitmap ->
        try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val BOOK = "NeutralFreshCapture"
        const val CHAPTER = "01"
        const val PAGE = "001.png"
        const val PREVIOUS = "existing.png"
        const val SIZE = 64
        const val CAPTURE_URL = "https://capture.example.invalid/neutral-page"
    }
}

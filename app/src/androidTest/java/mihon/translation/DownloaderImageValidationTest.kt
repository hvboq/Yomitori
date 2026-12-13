package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.core.archive.archiveReader
import mihon.testprovider.SafAliasDocumentsProvider
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.getDisplayMaxHeightInPx
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Public queue/start -> actual HTTP body -> owned SAF staging/publication/cache.
 * All bodies are synthetic or an existing neutral AVIF asset. No Activity, live site or OCR model.
 */
@RunWith(AndroidJUnit4::class)
class DownloaderImageValidationTest {
    @Test(timeout = 60_000)
    fun plainHtml200NeverPublishesAChapterThroughThePublicQueue(): Unit = runBlocking {
        rejectCase("plainHtml200NeverPublishesAChapterThroughThePublicQueue", "text/html")
    }

    @Test(timeout = 60_000)
    fun imageMimeCannotMakeHtml200IntoACompletedChapter(): Unit = runBlocking {
        rejectCase("imageMimeCannotMakeHtml200IntoACompletedChapter", "image/jpeg")
    }

    @Test(timeout = 60_000)
    fun unknownBinaryWithImageMimeNeverPublishesAChapter(): Unit = runBlocking {
        rejectCase(
            "unknownBinaryWithImageMimeNeverPublishesAChapter",
            "image/jpeg",
            payload = UNKNOWN_BINARY,
        )
    }

    @Test(timeout = 60_000)
    fun rejectedHtmlPrefixIsRetriedAsAFullImageThroughThePublicQueue(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        assertTrue("DL_IMAGE_RETRY_PAYLOAD_EXCEEDS_REJECTED_PREFIX", png.size > INVALID_BODY.size)
        withFixture("rejectedHtmlPrefixIsRetriedAsAFullImageThroughThePublicQueue", "retry") { fixture, report ->
            val outcome = download(fixture, INVALID_BODY, "text/html", retryPayload = png)
            assertEquals("DL_IMAGE_RETRY_FIRST_CHAPTER_ERROR", Download.State.ERROR, outcome.queued.status)
            assertTrue("DL_IMAGE_RETRY_FIRST_PAGE_ERROR", outcome.page.status is Page.State.Error)
            assertNull("DL_IMAGE_RETRY_FIRST_HAS_NO_PUBLICATION", outcome.readable())
            assertEquals("DL_IMAGE_RETRY_FIRST_CACHE_EMPTY", 0, outcome.cache.getDownloadCount(outcome.manga))
            assertArrayEquals(
                "DL_IMAGE_RETRY_FIRST_REJECTED_PREFIX_RETAINED",
                INVALID_BODY,
                File(outcome.staging, "001.tmp").readBytes(),
            )
            assertEquals("DL_IMAGE_RETRY_FIRST_FULL_REQUEST", listOf(-1L), outcome.requestedOffsets.toList())
            assertEquals("DL_IMAGE_RETRY_FIRST_BODY_CLOSED", 1, outcome.closedBodies.get())
            assertProtectedMetadata(outcome)
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("explicitPublicRetryExercised", true)
                .put("retryRequestedFullResponse", outcome.requestedOffsets.toList() == listOf(-1L, -1L))
            assertEquals(
                "DL_IMAGE_RETRY_REJECTED_PREFIX_NOT_RESUMED",
                listOf(-1L, -1L),
                outcome.requestedOffsets.toList(),
            )
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 2)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun droppedKnownLengthBodyResumesWithARealPartialResponseThroughPublicQueue(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val firstResponseBytes = 16
        assertTrue("DL_IMAGE_WIRE_PARTIAL_PREFIX_IS_INCOMPLETE", firstResponseBytes < png.size)
        withFixture(
            "droppedKnownLengthBodyResumesWithARealPartialResponseThroughPublicQueue",
            "wire-partial-resume",
        ) { fixture, report ->
            val outcome = download(
                fixture,
                png,
                "image/png",
                retryPayload = png,
                firstResponseBytes = firstResponseBytes,
            )
            outcome.report(report)
            report.put("serverDisconnectedFirstKnownLengthBody", true).put("firstResponseBytes", firstResponseBytes)
            emit(report)
            assertEquals(
                "DL_IMAGE_WIRE_PARTIAL_REQUEST_OFFSETS",
                listOf(-1L, firstResponseBytes.toLong()),
                outcome.requestedOffsets.toList(),
            )
            assertEquals("DL_IMAGE_WIRE_PARTIAL_RESPONSE_CODES", listOf(200, 206), outcome.responseCodes.toList())
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 2)
            assertDownloadWrites(fixture, outcome, listOf("wt", "wa"))
            assertProtectedMetadata(outcome)
            report.put("actualServerSent206", true).put("partialResponseAppendedToOwnedSafFile", true)
        }
    }

    @Test(timeout = 60_000)
    fun ignoredRangeFullResponseTruncatesLongerPrefixThroughPublicQueue(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val legacyPrefix = UNKNOWN_BINARY + png
        assertTrue("DL_IMAGE_IGNORED_RANGE_FULL_IMAGE_IS_SHORTER", png.size < legacyPrefix.size)
        withFixture(
            "ignoredRangeFullResponseTruncatesLongerPrefixThroughPublicQueue",
            "wire-ignored-range",
        ) { fixture, report ->
            val outcome = download(
                fixture,
                png,
                "image/png",
                stagingFiles = mapOf("001.tmp" to legacyPrefix),
            )
            outcome.report(report)
            emit(report)
            assertEquals(
                "DL_IMAGE_IGNORED_RANGE_REQUESTED_OLD_PREFIX",
                listOf(legacyPrefix.size.toLong()),
                outcome.requestedOffsets.toList(),
            )
            assertEquals("DL_IMAGE_IGNORED_RANGE_FULL_RESPONSE", listOf(200), outcome.responseCodes.toList())
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40)
            assertDownloadWrites(fixture, outcome, listOf("wt"))
            assertProtectedMetadata(outcome)
            report.put("serverIgnoredRangeWithFullResponse", true).put("freshImageShorterThanLegacyTemp", true)
                .put("fullResponseWritesUseTruncation", true)
        }
    }

    @Test(timeout = 60_000)
    fun poisonedCachedHtmlFetchesAFullImageThroughThePublicQueue(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val legacyPrefix = UNKNOWN_BINARY + png
        assertTrue("DL_IMAGE_POISONED_CACHE_FRESH_IMAGE_SHORTER_THAN_PREFIX", png.size < legacyPrefix.size)
        val otherBytes = encoded(Bitmap.CompressFormat.JPEG)
        withFixture("poisonedCachedHtmlFetchesAFullImageThroughThePublicQueue", "cached-html") { fixture, report ->
            val other = cacheImage(fixture, OTHER_CACHE_URL, otherBytes)
            val otherModified = other.lastModified()
            val outcome = download(
                fixture,
                png,
                "image/png",
                stagingFiles = mapOf("001.tmp" to legacyPrefix),
                cachedPayload = INVALID_BODY,
            )
            outcome.report(report)
            report.put("invalidChapterCacheSeeded", true).put("legacyTempPrefixSeeded", true)
                .put("syntheticCacheSeedResponsesClosed", true)
            emit(report)
            assertEquals("DL_IMAGE_POISONED_CACHE_FETCH_FULL", listOf(-1L), outcome.requestedOffsets.toList())
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40)
            assertDownloadWrites(fixture, outcome, listOf("wt"))
            assertArrayEquals(
                "DL_IMAGE_POISONED_CACHE_PRESERVED_AFTER_BYPASS",
                INVALID_BODY,
                (field(fixture, "chapterCache") as ChapterCache)
                    .getImageFile(outcome.source.baseUrl + "/image/1").readBytes(),
            )
            assertOtherCachedImage(fixture, otherBytes, otherModified)
            assertProtectedMetadata(outcome)
            report.put("invalidChapterCachePreserved", true).put("unrelatedChapterCachePreserved", true)
                .put("cacheBypassRequestedFullResponse", true).put("fullResponseWritesUseTruncation", true)
                .put("freshImageShorterThanLegacyTemp", true)
        }
    }

    @Test(timeout = 60_000)
    fun validCachedImageIsReusedWithoutHttp(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val otherBytes = encoded(Bitmap.CompressFormat.JPEG)
        withFixture("validCachedImageIsReusedWithoutHttp", "cached-png") { fixture, report ->
            val other = cacheImage(fixture, OTHER_CACHE_URL, otherBytes)
            val otherModified = other.lastModified()
            val outcome = download(
                fixture,
                INVALID_BODY,
                "text/html",
                stagingFiles = mapOf("001.tmp" to UNKNOWN_BINARY),
                cachedPayload = png,
            )
            outcome.report(report)
            report.put("validChapterCacheSeeded", true).put("legacyTempPrefixSeeded", true)
                .put("syntheticCacheSeedResponsesClosed", true)
            assertTrue("DL_IMAGE_VALID_CACHE_REQUESTS_EMPTY", outcome.requestedOffsets.isEmpty())
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 0)
            assertOtherCachedImage(fixture, otherBytes, otherModified)
            assertProtectedMetadata(outcome)
            report.put("unrelatedChapterCachePreserved", true)
        }
    }

    @Test(timeout = 60_000)
    fun poisonedCacheSurvivesInvalidFreshBodyAndNextPublicRetryRecovers(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        assertTrue("DL_IMAGE_POISONED_CACHE_BAD_RESPONSE_SHORTER_THAN_PREFIX", INVALID_BODY.size < UNKNOWN_BINARY.size)
        val otherBytes = encoded(Bitmap.CompressFormat.JPEG)
        withFixture(
            "poisonedCacheSurvivesInvalidFreshBodyAndNextPublicRetryRecovers",
            "cached-html-retry",
        ) { fixture, report ->
            val other = cacheImage(fixture, OTHER_CACHE_URL, otherBytes)
            val otherModified = other.lastModified()
            val outcome = download(
                fixture,
                INVALID_BODY,
                "text/html",
                retryPayload = png,
                stagingFiles = mapOf("001.tmp" to UNKNOWN_BINARY),
                cachedPayload = INVALID_BODY,
            )
            outcome.report(report)
            report.put("invalidChapterCacheSeeded", true).put("legacyTempPrefixSeeded", true)
                .put("syntheticCacheSeedResponsesClosed", true)
            emit(report)
            assertNotPublished(outcome, expectedResponses = 1)
            assertEquals("DL_IMAGE_POISONED_CACHE_FIRST_FETCH_FULL", listOf(-1L), outcome.requestedOffsets.toList())
            assertDownloadWrites(fixture, outcome, listOf("wt"))
            val chapterCache = field(fixture, "chapterCache") as ChapterCache
            val imageUrl = outcome.source.baseUrl + "/image/1"
            assertTrue("DL_IMAGE_POISONED_CACHE_RETAINED_AFTER_FAILURE", chapterCache.isImageInCache(imageUrl))
            assertArrayEquals(
                "DL_IMAGE_POISONED_CACHE_BYTES_RETAINED_AFTER_FAILURE",
                INVALID_BODY,
                chapterCache.getImageFile(imageUrl).readBytes(),
            )
            assertArrayEquals(
                "DL_IMAGE_POISONED_CACHE_FRESH_INVALID_TEMP_RETAINED",
                INVALID_BODY,
                File(outcome.staging, "001.tmp").readBytes(),
            )
            assertOtherCachedImage(fixture, otherBytes, otherModified)
            assertProtectedMetadata(outcome)
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            assertEquals(
                "DL_IMAGE_POISONED_CACHE_PUBLIC_RETRY_FULL",
                listOf(-1L, -1L),
                outcome.requestedOffsets.toList(),
            )
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 2)
            assertDownloadWrites(fixture, outcome, listOf("wt", "wt"))
            assertTrue("DL_IMAGE_POISONED_CACHE_RETAINED_AFTER_RECOVERY", chapterCache.isImageInCache(imageUrl))
            assertArrayEquals(
                "DL_IMAGE_POISONED_CACHE_BYTES_RETAINED_AFTER_RECOVERY",
                INVALID_BODY,
                chapterCache.getImageFile(imageUrl).readBytes(),
            )
            assertOtherCachedImage(fixture, otherBytes, otherModified)
            assertProtectedMetadata(outcome)
            report.put("explicitPublicRetryExercised", true).put("invalidChapterCachePreserved", true)
                .put("unrelatedChapterCachePreserved", true).put("cacheBypassRequestedFullResponse", true)
                .put("fullResponseWritesUseTruncation", true).put("failedFreshBodyShorterThanLegacyTemp", true)
        }
    }

    @Test(timeout = 60_000)
    fun rejectedNamedImageIsRetriedWithoutReplacingAnotherStagedPage(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val initial = mapOf("001.png" to INVALID_BODY, "002.png" to png)
        withFixture("rejectedNamedImageIsRetriedWithoutReplacingAnotherStagedPage", "named-retry") { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("explicitNamedImageRetryExercised", true)
            assertEquals("DL_IMAGE_NAMED_RETRY_FULL_RESPONSE", listOf(-1L), outcome.requestedOffsets.toList())
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40)
            assertPublishedSibling(outcome, png, siblingModified)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun rejectedFirstSplitImageRetiresOnlyItsOldPartsAfterAValidFetch(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val tail = encoded(Bitmap.CompressFormat.JPEG)
        val initial = mapOf(
            "001__001.jpg" to INVALID_BODY,
            "001__002.jpg" to tail,
            "001__003.jpg" to tail,
            "002.png" to png,
        )
        withFixture("rejectedFirstSplitImageRetiresOnlyItsOldPartsAfterAValidFetch", "split-retry") { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("explicitNamedImageRetryExercised", true)
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40)
            assertFalse(
                "DL_IMAGE_NAMED_RETRY_NO_STALE_SPLIT_PARTS",
                requireNotNull(outcome.readable()).listFiles().orEmpty().any { it.name.orEmpty().startsWith("001__") },
            )
            assertPublishedSibling(outcome, png, siblingModified)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun inPlaceEditDuringSplitRetryPreservesStagedPage(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val jpeg = encoded(Bitmap.CompressFormat.JPEG)

        // A one-byte JPEG comment models an editor saving metadata without changing length or pixels.
        fun commented(value: Byte): ByteArray = jpeg.copyOfRange(0, 2) +
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 3, value) + jpeg.copyOfRange(2, jpeg.size)
        val original = commented(1)
        val edited = commented(2)
        val tail = "001__003.jpg"
        val initial = mapOf("001__001.jpg" to jpeg, tail to original, "002.png" to png)
        withFixture("inPlaceEditDuringSplitRetryPreservesStagedPage", "same-uri-edit") { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
            val raw = File(outcome.staging, tail)
            val doc = checkNotNull(
                outcome.provider.findMangaDir(outcome.manga.title, outcome.source)
                    ?.findFile(outcome.staging.name)?.findFile(tail),
            )
            val uri = doc.uri
            val modified = raw.lastModified()
            val gate = session.gateNextWrite(File(outcome.staging, "001.tmp"))
            coroutineScope {
                val retry = launch(start = CoroutineStart.UNDISPATCHED) { retryThroughPublicQueue(fixture, outcome) }
                try {
                    assertTrue("DL_IMAGE_EDIT_RESPONSE_IN_FLIGHT", gate.awaitEntered(10_000))
                    assertEquals(1, outcome.responses.get())
                    assertEquals(0, outcome.closedBodies.get())
                    doc.openOutputStream().use { it.write(edited) }
                    check(raw.setLastModified(modified))
                    val current = checkNotNull(doc.parentFile?.findFile(tail))
                    assertEquals(uri, current.uri)
                    assertEquals(original.size.toLong(), current.length())
                    assertEquals(modified, raw.lastModified())
                    assertArrayEquals(edited, current.openInputStream().use { it.readBytes() })
                } finally {
                    gate.release()
                }
                retry.join()
            }
            outcome.report(report)
            report.put("sameUriLengthAndMtime", true)
            assertEquals(
                "DL_IMAGE_CONCURRENT_STAGED_EDIT_MUST_BLOCK_PUBLICATION",
                Download.State.ERROR,
                outcome.queued.status,
            )
            assertNotPublished(outcome, expectedResponses = 1)
            assertStagingBytes(outcome, initial + (tail to edited))
            assertEquals(listOf(-1L), outcome.requestedOffsets.toList())
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun rejectedNamedImageIsPreservedWhenTheFreshBodyIsAlsoInvalid(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val initial = mapOf("001.png" to INVALID_BODY, "002.png" to png)
        withFixture(
            "rejectedNamedImageIsPreservedWhenTheFreshBodyIsAlsoInvalid",
            "named-invalid-retry",
        ) { fixture, report ->
            val outcome = download(
                fixture,
                UNKNOWN_BINARY,
                "image/jpeg",
                retryPayload = png,
                stagingFiles = initial,
            )
            assertRejectedNamedImage(outcome, initial)
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            retryThroughPublicQueue(fixture, outcome)
            assertNotPublished(outcome, expectedResponses = 1)
            assertStagingBytes(outcome, initial)
            assertArrayEquals(
                "DL_IMAGE_NAMED_RETRY_REJECTED_NEW_BODY",
                UNKNOWN_BINARY,
                File(outcome.staging, "001.tmp").readBytes(),
            )
            assertProtectedMetadata(outcome)
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("failedFreshBodyPreservedPreviousNamedImage", true)
            assertEquals(
                "DL_IMAGE_NAMED_RETRY_RESTARTS_AFTER_SECOND_FAILURE",
                listOf(-1L, -1L),
                outcome.requestedOffsets.toList(),
            )
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 2)
            assertPublishedSibling(outcome, png, siblingModified)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun rejectedNamedImageSurvivesDeletionFailureAndTheNextPublicRetryRecovers(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val initial = mapOf("001.png" to INVALID_BODY, "002.png" to png)
        withFixture(
            "rejectedNamedImageSurvivesDeletionFailureAndTheNextPublicRetryRecovers",
            "named-delete-failure",
        ) { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            File(outcome.staging, "001.tmp").writeBytes(byteArrayOf())
            try {
                assertTrue("DL_IMAGE_NAMED_RETRY_DIRECTORY_WRITABLE_BEFORE_FAULT", outcome.staging.canWrite())
                assertTrue("DL_IMAGE_NAMED_RETRY_READ_ONLY_DIRECTORY", outcome.staging.setWritable(false))
                assertFalse("DL_IMAGE_NAMED_RETRY_ACTUAL_DELETE_PERMISSION_DENIED", outcome.staging.canWrite())
                retryThroughPublicQueue(fixture, outcome)
                assertNotPublished(outcome, expectedResponses = 4)
                assertStagingBytes(outcome, initial)
                assertArrayEquals(
                    "DL_IMAGE_NAMED_RETRY_VALID_BODY_RETAINED_AFTER_DELETE_FAILURE",
                    png,
                    File(outcome.staging, "001.tmp").readBytes(),
                )
                assertProtectedMetadata(outcome)
            } finally {
                assertTrue("DL_IMAGE_NAMED_RETRY_DIRECTORY_PERMISSION_RESTORED", outcome.staging.setWritable(true))
            }
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("failedRetirementPreservedPreviousNamedImage", true)
            assertEquals(
                "DL_IMAGE_NAMED_RETRY_RESTARTS_AFTER_DELETE_FAILURE",
                List(5) { -1L },
                outcome.requestedOffsets.toList(),
            )
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 5)
            assertPublishedSibling(outcome, png, siblingModified)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun rejectedNamedImageRetainsTheFreshImageAfterRenameFailureAndRecovers(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val initial = mapOf("001.png" to INVALID_BODY, "002.png" to png)
        withFixture(
            "rejectedNamedImageRetainsTheFreshImageAfterRenameFailureAndRecovers",
            "named-rename-failure",
        ) { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
            val observed = AtomicBoolean()
            val observation = session.observeNextRename(File(outcome.staging, "001.tmp"), "001.png") {
                observed.set(true)
                throw IOException("Intentional owned image rename failure")
            }
            try {
                retryThroughPublicQueue(fixture, outcome)
                assertTrue("DL_IMAGE_NAMED_RETRY_RENAME_FAILURE_OBSERVED", observed.get())
                assertNotPublished(outcome, expectedResponses = 1)
                assertArrayEquals(
                    "DL_IMAGE_NAMED_RETRY_VALID_BODY_RETAINED_AFTER_RENAME_FAILURE",
                    png,
                    File(outcome.staging, "001.tmp").readBytes(),
                )
                assertArrayEquals(
                    "DL_IMAGE_NAMED_RETRY_SIBLING_RETAINED_AFTER_RENAME_FAILURE",
                    png,
                    File(outcome.staging, "002.png").readBytes(),
                )
                assertProtectedMetadata(outcome)
            } finally {
                session.clearRenameObservation(observation)
            }
            retryThroughPublicQueue(fixture, outcome)
            outcome.report(report)
            report.put("failedRenameRetainedVerifiedFreshImage", true)
            assertEquals(
                "DL_IMAGE_NAMED_RETRY_RESTARTS_AFTER_RENAME_FAILURE",
                listOf(-1L, -1L),
                outcome.requestedOffsets.toList(),
            )
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40, expectedResponses = 2)
            assertPublishedSibling(outcome, png, siblingModified)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun namedRetryWithSplittingPreservesForeignOriginalAndMetadata(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        val tallHeight = Math.addExact(Math.multiplyExact(getDisplayMaxHeightInPx, 2), 1)
        check(tallHeight in 97..32768)
        val foreign = encoded(Bitmap.CompressFormat.PNG, width = 32, height = tallHeight)
        val metadata = "{\"retained\":true}".toByteArray()
        val initial = mapOf("001.png" to INVALID_BODY, "002.png" to png)
        withFixture(
            "namedRetryWithSplittingPreservesForeignOriginalAndMetadata",
            "named-foreign-material",
        ) { fixture, report ->
            val outcome = download(fixture, png, "image/png", stagingFiles = initial)
            assertRejectedNamedImage(outcome, initial)
            val original = File(outcome.staging, "001.orig.png").apply { writeBytes(foreign) }
            val record = File(outcome.staging, "001.json").apply { writeBytes(metadata) }
            val originalModified = original.lastModified()
            val recordModified = record.lastModified()
            val siblingModified = File(outcome.staging, "002.png").lastModified()
            val preferences = field(fixture, "downloadPreferences") as DownloadPreferences
            assertFalse("DL_IMAGE_NAMED_FOREIGN_SPLITTING_INITIALLY_DISABLED", preferences.splitTallImages.get())
            try {
                preferences.splitTallImages.set(true)
                retryThroughPublicQueue(fixture, outcome)
            } finally {
                preferences.splitTallImages.set(false)
            }
            outcome.report(report)
            report.put("splitEnabledNamedRetryPreservedForeignMaterial", true)
            assertEquals("DL_IMAGE_NAMED_FOREIGN_SINGLE_FULL_REQUEST", listOf(-1L), outcome.requestedOffsets.toList())
            assertEquals("DL_IMAGE_NAMED_FOREIGN_FRESH_BODY_CLOSED", 1, outcome.closedBodies.get())
            assertEquals("DL_IMAGE_NAMED_FOREIGN_FRESH_PAGE_READY", Page.State.Ready, outcome.page.status)
            assertArrayEquals(
                "DL_IMAGE_NAMED_FOREIGN_READY_URI_IS_FRESH_IMAGE",
                png,
                InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
                    .openInputStream(requireNotNull(outcome.page.uri))!!.use { it.readBytes() },
            )
            assertStagingBytes(
                outcome,
                mapOf("001.png" to png, "001.orig.png" to foreign, "001.json" to metadata, "002.png" to png),
            )
            assertEquals("DL_IMAGE_NAMED_FOREIGN_ORIGINAL_MTIME", originalModified, original.lastModified())
            assertEquals("DL_IMAGE_NAMED_FOREIGN_RECORD_MTIME", recordModified, record.lastModified())
            assertEquals(
                "DL_IMAGE_NAMED_FOREIGN_SIBLING_MTIME",
                siblingModified,
                File(
                    outcome.staging,
                    "002.png",
                ).lastModified(),
            )
            assertFalse(
                "DL_IMAGE_NAMED_FOREIGN_NO_SPLIT_OUTPUT",
                outcome.staging.listFiles().orEmpty().any { it.name.startsWith("001__") },
            )
            // The retained original is an extra reader image, so publication must stay blocked.
            assertEquals("DL_IMAGE_NAMED_FOREIGN_CHAPTER_NOT_PUBLISHED", Download.State.ERROR, outcome.queued.status)
            assertNull("DL_IMAGE_NAMED_FOREIGN_NO_PUBLICATION", outcome.readable())
            assertEquals("DL_IMAGE_NAMED_FOREIGN_CACHE_EMPTY", 0, outcome.cache.getDownloadCount(outcome.manga))
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 60_000)
    fun nonImageExistingStagingNeverBecomesReadyOrDownloaded(): Unit = runBlocking {
        rejectCase(
            "nonImageExistingStagingNeverBecomesReadyOrDownloaded",
            "image/png",
            existingStaging = true,
        )
    }

    @Test(timeout = 60_000)
    fun actualImageFormatWinsOverTheResponseMime(): Unit = runBlocking {
        val png = encoded(Bitmap.CompressFormat.PNG)
        withFixture("actualImageFormatWinsOverTheResponseMime", "png") { fixture, report ->
            val outcome = download(fixture, png, "image/jpeg")
            outcome.report(report)
            assertSuccessfulImage(outcome, png, ImageUtil.ImageType.PNG, 32, 40)
            assertProtectedMetadata(outcome)
        }
    }

    @Test(timeout = 90_000)
    fun publicQueuePublishesEveryTallSplitInLooseAndArchivedChapters(): Unit = runBlocking {
        val height = getDisplayMaxHeightInPx * 4 + 16
        val original = encoded(Bitmap.CompressFormat.PNG, 16, height)
        val names = listOf("001__001.jpg", "001__002.jpg", "001__003.jpg")
        var looseHashes = emptyList<String>()
        for (archive in listOf(false, true)) {
            val mode = if (archive) "cbz" else "folder"
            withFixture("publicQueuePublishesEveryTallSplitInLooseAndArchivedChapters", mode) { fixture, report ->
                val preferences = field(fixture, "downloadPreferences") as DownloadPreferences
                preferences.splitTallImages.set(true)
                preferences.saveChaptersAsCBZ.set(archive)
                val outcome = download(fixture, original, "image/png")
                outcome.report(report)
                assertEquals(Download.State.DOWNLOADED, outcome.queued.status)
                assertEquals(listOf(-1L), outcome.requestedOffsets.toList())
                val chapter = checkNotNull(outcome.readable())
                assertEquals("content", chapter.uri.scheme)
                val parts = if (archive) {
                    assertTrue(chapter.isFile)
                    val target = InstrumentationRegistry.getInstrumentation().targetContext
                    val central = ZipFile(File(outcome.mangaDirectory, checkNotNull(chapter.name))).use { zip ->
                        zip.entries().asSequence().associate { entry ->
                            entry.name to zip.getInputStream(entry).use { it.readBytes() }
                        }
                    }
                    report.put("centralDirectoryMembers", JSONArray(central.keys.sorted()))
                    ZipInputStream(chapter.openInputStream()).use { zip ->
                        val streamed = generateSequence(zip::getNextEntry).associate { it.name to zip.readBytes() }
                        assertEquals(central.keys, streamed.keys)
                        central.forEach { (name, bytes) -> assertArrayEquals(bytes, streamed.getValue(name)) }
                    }
                    assertFalse(central.keys.any { it.endsWith(".tmp") })
                    assertEquals(names, central.keys.filter { ImageUtil.isImage(it) }.sorted())
                    chapter.archiveReader(target).use { reader ->
                        val visible = reader.useEntries { entries ->
                            entries.filter { it.isFile && ImageUtil.isImage(it.name) }.map { it.name }.sorted().toList()
                        }
                        assertEquals(names, visible)
                        visible.map { name ->
                            checkNotNull(reader.getInputStream(name)).use { it.readBytes() }.also {
                                assertArrayEquals(central.getValue(name), it)
                            }
                        }
                    }
                } else {
                    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
                    val manager = field(fixture, "manager") as DownloadManager
                    val pages = manager.buildPageList(outcome.source, outcome.manga, outcome.chapter)
                    assertEquals(names.map { checkNotNull(chapter.findFile(it)).uri }, pages.map { it.uri })
                    pages.map { page ->
                        checkNotNull(resolver.openInputStream(checkNotNull(page.uri))).use { it.readBytes() }
                    }
                }
                assertEquals(
                    height,
                    parts.sumOf { bytes ->
                        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                        try {
                            assertEquals(16, image.width)
                            assertEquals(Color.WHITE, image.getPixel(8, image.height / 2))
                            image.height
                        } finally {
                            image.recycle()
                        }
                    },
                )
                val hashes = parts.map(::sha)
                if (archive) assertEquals(looseHashes, hashes) else looseHashes = hashes
                assertTrue(outcome.downloaded(skipCache = true))
                assertFalse(outcome.staging.exists())
                assertProtectedMetadata(outcome)
            }
        }
    }

    @Test(timeout = 180_000)
    fun supportedPngJpegWebpAndAvifRemainReadableAndByteExact(): Unit = runBlocking {
        val avif = InstrumentationRegistry.getInstrumentation().context.assets
            .open("translation-formats/white-32.avif").use { it.readBytes() }
        assertEquals("DL_IMAGE_NEUTRAL_AVIF_BYTES", 300, avif.size)
        assertEquals(
            "DL_IMAGE_NEUTRAL_AVIF_PIN",
            "c03ca656b1ca74938cc7b270a34caa9e0147f2038ed1225464a4a2ed62c5594d",
            sha(avif),
        )
        val cases = listOf(
            ValidImage(encoded(Bitmap.CompressFormat.PNG), ImageUtil.ImageType.PNG, 32, 40),
            ValidImage(encoded(Bitmap.CompressFormat.JPEG), ImageUtil.ImageType.JPEG, 32, 40),
            ValidImage(encoded(Bitmap.CompressFormat.WEBP_LOSSLESS), ImageUtil.ImageType.WEBP, 32, 40),
            ValidImage(avif, ImageUtil.ImageType.AVIF, 32, 32),
        )
        for (case in cases) {
            withFixture(
                "supportedPngJpegWebpAndAvifRemainReadableAndByteExact",
                case.type.extension,
            ) { fixture, report ->
                // The positive-control input itself must have the stated format, independent of MIME.
                assertEquals(
                    "DL_IMAGE_POSITIVE_INPUT_TYPE",
                    case.type,
                    ImageUtil.findImageType { case.bytes.inputStream() },
                )
                val outcome = download(fixture, case.bytes, case.type.mime)
                outcome.report(report)
                assertSuccessfulImage(outcome, case.bytes, case.type, case.width, case.height)
                assertProtectedMetadata(outcome)
            }
        }
    }

    private suspend fun retryThroughPublicQueue(fixture: DownloaderEndToEndFixture, outcome: Outcome) {
        val manager = field(fixture, "manager") as DownloadManager
        assertTrue("DL_IMAGE_RETRY_PUBLIC_RESTART", manager.downloaderStart(retryErrors = true))
        withTimeout(25_000) {
            while (manager.isRunning || outcome.queued.status.value < Download.State.DOWNLOADED.value) delay(20)
        }
        withTimeout(10_000) { scopeJob(field(manager, "downloader")).children.toList().forEach { it.join() } }
    }

    private fun assertNotPublished(outcome: Outcome, expectedResponses: Int) {
        assertEquals("DL_IMAGE_NAMED_RETRY_CHAPTER_ERROR", Download.State.ERROR, outcome.queued.status)
        assertTrue("DL_IMAGE_NAMED_RETRY_PAGE_ERROR", outcome.page.status is Page.State.Error)
        assertEquals("DL_IMAGE_NAMED_RETRY_PROGRESS_RESET", 0, outcome.page.progress)
        assertNull("DL_IMAGE_NAMED_RETRY_NO_READY_URI", outcome.page.uri)
        assertNull("DL_IMAGE_NAMED_RETRY_NO_PUBLICATION", outcome.readable())
        assertEquals("DL_IMAGE_NAMED_RETRY_CACHE_EMPTY", 0, outcome.cache.getDownloadCount(outcome.manga))
        assertEquals("DL_IMAGE_NAMED_RETRY_HTTP_COUNT", expectedResponses, outcome.responses.get())
        assertEquals("DL_IMAGE_NAMED_RETRY_BODIES_CLOSED", expectedResponses, outcome.closedBodies.get())
    }

    private fun assertStagingBytes(outcome: Outcome, expected: Map<String, ByteArray>) {
        expected.forEach { (name, bytes) ->
            assertArrayEquals(
                "DL_IMAGE_NAMED_RETRY_PRESERVED_STAGING_FILE",
                bytes,
                File(outcome.staging, name).readBytes(),
            )
        }
    }

    private fun assertRejectedNamedImage(outcome: Outcome, expected: Map<String, ByteArray>) {
        assertNotPublished(outcome, expectedResponses = 0)
        assertStagingBytes(outcome, expected)
        assertEquals(
            "DL_IMAGE_NAMED_RETRY_INITIAL_FILE_SET",
            expected.keys,
            outcome.staging.listFiles().orEmpty().map { it.name }.toSet(),
        )
        assertTrue("DL_IMAGE_NAMED_RETRY_INITIAL_REQUESTS_EMPTY", outcome.requestedOffsets.isEmpty())
        assertProtectedMetadata(outcome)
    }

    private fun assertPublishedSibling(outcome: Outcome, bytes: ByteArray, modified: Long) {
        val sibling = requireNotNull(requireNotNull(outcome.readable()).findFile("002.png"))
        assertArrayEquals(
            "DL_IMAGE_NAMED_RETRY_OTHER_PAGE_BYTES_PRESERVED",
            bytes,
            sibling.openInputStream().use { it.readBytes() },
        )
        assertEquals("DL_IMAGE_NAMED_RETRY_OTHER_PAGE_MTIME_PRESERVED", modified, sibling.lastModified())
    }

    private suspend fun rejectCase(
        method: String,
        mime: String,
        existingStaging: Boolean = false,
        payload: ByteArray = INVALID_BODY,
    ) {
        withFixture(method, if (existingStaging) "existing-staging" else mime.substringAfter('/')) { fixture, report ->
            assertNull("DL_IMAGE_NEGATIVE_INPUT_TYPE_UNKNOWN", ImageUtil.findImageType { payload.inputStream() })
            val outcome = download(fixture, payload, mime, existingStaging)
            outcome.report(report)
            // Report the complete observed state before the first expected baseline failure.
            emit(report)
            assertFalse("DL_IMAGE_NONIMAGE_MUST_NOT_BE_READY", outcome.page.status == Page.State.Ready)
            assertTrue("DL_IMAGE_NONIMAGE_PAGE_ERROR", outcome.page.status is Page.State.Error)
            assertEquals("DL_IMAGE_NONIMAGE_CHAPTER_ERROR", Download.State.ERROR, outcome.queued.status)
            assertEquals("DL_IMAGE_NONIMAGE_PROGRESS_RESET", 0, outcome.page.progress)
            assertNull("DL_IMAGE_NONIMAGE_HAS_NO_READY_URI", outcome.page.uri)
            assertNull("DL_IMAGE_NONIMAGE_HAS_NO_READABLE_PUBLICATION", outcome.readable())
            assertEquals("DL_IMAGE_NONIMAGE_NO_CACHE_CHAPTER", 0, outcome.cache.getDownloadCount(outcome.manga))
            assertFalse("DL_IMAGE_NONIMAGE_CACHE_NOT_DOWNLOADED", outcome.downloaded(skipCache = false))
            assertFalse("DL_IMAGE_NONIMAGE_FILESYSTEM_NOT_DOWNLOADED", outcome.downloaded(skipCache = true))
            assertFalse(
                "DL_IMAGE_NONIMAGE_NO_ALIAS",
                File(outcome.mangaDirectory, outcome.chapterName + "_dl").exists(),
            )
            assertFalse(
                "DL_IMAGE_NONIMAGE_NO_CBZ",
                File(outcome.mangaDirectory, outcome.chapterName + "_dl.cbz").exists(),
            )
            val retained = File(outcome.staging, if (existingStaging) "001.png" else "001.tmp")
            assertArrayEquals("DL_IMAGE_NONIMAGE_RETAIN_EXACT_STAGING_BYTES", payload, retained.readBytes())
            assertEquals(
                "DL_IMAGE_NONIMAGE_STAGING_NAME_SET",
                setOf(retained.name),
                outcome.staging.listFiles().orEmpty().mapTo(mutableSetOf()) { it.name },
            )
            assertEquals(
                "DL_IMAGE_NONIMAGE_RESPONSE_BODIES_CLOSED",
                outcome.responses.get(),
                outcome.closedBodies.get(),
            )
            if (existingStaging) {
                assertEquals("DL_IMAGE_EXISTING_STAGING_HTTP_ZERO", 0, outcome.responses.get())
            } else {
                assertTrue("DL_IMAGE_NETWORK_RESPONSE_OBSERVED", outcome.responses.get() in 1..4)
            }
            val error = (outcome.page.status as Page.State.Error).error
            assertTrue("DL_IMAGE_NONIMAGE_FIXED_IO_FAILURE", error is IOException)
            assertFalse("DL_IMAGE_ERROR_DOES_NOT_ECHO_BODY", error.message.orEmpty().contains("neutral-invalid-image"))
            assertProtectedMetadata(outcome)
        }
    }

    private suspend fun download(
        fixture: DownloaderEndToEndFixture,
        payload: ByteArray,
        mime: String,
        existingStaging: Boolean = false,
        retryPayload: ByteArray? = null,
        stagingFiles: Map<String, ByteArray>? = null,
        cachedPayload: ByteArray? = null,
        firstResponseBytes: Int? = null,
    ): Outcome {
        val initialFiles = stagingFiles ?: if (existingStaging) mapOf("001.png" to payload) else emptyMap()
        val pageCount = if ("002.png" in initialFiles) 2 else 1
        val original = field(field(fixture, "server"), "source") as HttpSource
        val responses = AtomicInteger()
        val closedBodies = AtomicInteger()
        val responseCodes = CopyOnWriteArrayList<Int>()
        val server = ImageResponseServer(payload, mime, retryPayload, firstResponseBytes)
        val transport = original.client.newBuilder()
            .dispatcher(Dispatcher())
            .connectionPool(ConnectionPool())
            .cache(null)
            .addNetworkInterceptor { chain ->
                check(chain.request().url.host == "127.0.0.1")
                check(chain.request().url.encodedPath == "/image/1")
                val response = chain.proceed(chain.request())
                responses.incrementAndGet()
                responseCodes += response.code
                response.newBuilder().body(trackedBody(response.body, closedBodies)).build()
            }
            .build()
        val resources = OwnedTransport(transport, server)
        ownedTransports += resources
        val owned = object : HttpSource() {
            override val name = "Neutral image validation ${UUID.randomUUID()}"
            override val lang = "ja"
            override val baseUrl = server.baseUrl
            override val supportsLatest = false
            override val client = transport
            override fun headersBuilder() = Headers.Builder().add("User-Agent", "Yomitori image validation regression")
            override suspend fun getPageList(chapter: SChapter) =
                List(pageCount) { index -> Page(index, "$baseUrl/image/1", "$baseUrl/image/1") }
        }
        val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
        val manager = field(fixture, "manager") as DownloadManager
        val provider = field(fixture, "provider") as DownloadProvider
        val cache = field(fixture, "cache") as DownloadCache
        val manga = (field(fixture, "manga") as Manga).copy(source = owned.id)
        val chapter = field(fixture, "chapter") as Chapter
        resources.registration = OnlineReaderSourceRegistration(field(fixture, "sources") as SourceManager, owned)
        val mangaDirectory = session.checked(
            File(
                session.directory,
                "downloads/${provider.getSourceDirName(owned)}/${provider.getMangaDirName(manga.title)}",
            ),
        ).apply { check(mkdirs()) }
        val chapterName = provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
        val canonical = session.checked(File(mangaDirectory, chapterName)).apply { check(mkdir()) }
        session.checked(File(canonical, ".nomedia")).writeBytes(byteArrayOf())
        session.checked(File(canonical, "ComicInfo")).writeBytes(METADATA)
        val protected = metadata(canonical)
        val originalMetadata = metadata(field(fixture, "canonical") as File)
        val staging = session.checked(File(mangaDirectory, chapterName + "_tmp"))
        if (initialFiles.isNotEmpty()) {
            check(staging.mkdir())
            initialFiles.forEach { (name, bytes) -> session.checked(File(staging, name)).writeBytes(bytes) }
        }
        if (cachedPayload != null) cacheImage(fixture, owned.baseUrl + "/image/1", cachedPayload)
        manager.downloadChapters(manga, listOf(chapter), autoStart = false)
        val queued = manager.queueState.value.single()
        assertEquals("DL_IMAGE_PUBLIC_QUEUE_OWNED_SOURCE", owned.id, queued.source.id)
        assertEquals("DL_IMAGE_PUBLIC_QUEUE_OWNED_CHAPTER", chapter.id, queued.chapter.id)
        assertEquals("DL_IMAGE_PUBLIC_QUEUE_NOT_STARTED", Download.State.QUEUE, queued.status)
        assertEquals("DL_IMAGE_NO_HTTP_AT_ADMISSION", 0, responses.get())
        assertTrue("DL_IMAGE_PUBLIC_START", manager.downloaderStart())
        withTimeout(25_000) {
            while (manager.isRunning || queued.status.value < Download.State.DOWNLOADED.value) delay(20)
        }
        // The public stop handle can clear before the final cache/status and body cleanup finishes.
        withTimeout(10_000) { scopeJob(field(manager, "downloader")).children.toList().forEach { it.join() } }
        val pages = requireNotNull(queued.pages)
        assertEquals("DL_IMAGE_OWNED_PAGE_COUNT", pageCount, pages.size)
        val page = pages.first()
        assertEquals("DL_IMAGE_ALL_RESPONSE_BODIES_CLOSED_AFTER_JOIN", responses.get(), closedBodies.get())
        assertEquals("DL_IMAGE_ACTUAL_WIRE_REQUESTS", responses.get(), server.requests.get())
        assertEquals("DL_IMAGE_ACTUAL_WIRE_RESPONSE_CODES", responses.get(), responseCodes.size)
        check(server.failure == null) { "Owned neutral image server failed" }
        return Outcome(
            queued, page, manga, chapter, owned, provider, cache, mangaDirectory, canonical, staging, chapterName,
            protected, field(fixture, "canonical") as File, originalMetadata, responses, closedBodies,
            server.requestedOffsets, responseCodes,
        )
    }

    private fun assertSuccessfulImage(
        outcome: Outcome,
        bytes: ByteArray,
        type: ImageUtil.ImageType,
        width: Int,
        height: Int,
        expectedResponses: Int = 1,
    ) {
        assertEquals("DL_IMAGE_POSITIVE_CHAPTER_READY", Download.State.DOWNLOADED, outcome.queued.status)
        assertEquals("DL_IMAGE_POSITIVE_PAGE_READY", Page.State.Ready, outcome.page.status)
        assertEquals("DL_IMAGE_POSITIVE_PROGRESS", 100, outcome.page.progress)
        val publication = requireNotNull(outcome.readable())
        assertEquals("DL_IMAGE_POSITIVE_OWNED_SAF", "content", publication.uri.scheme)
        assertEquals("DL_IMAGE_POSITIVE_ALIAS", outcome.chapterName + "_dl", publication.name)
        assertEquals(
            "DL_IMAGE_ACTUAL_FORMAT_EXTENSION",
            listOf("001.${type.extension}"),
            publication.listFiles().orEmpty().filter { it.name.orEmpty().startsWith("001.") }.map { it.name },
        )
        val image = requireNotNull(publication.findFile("001.${type.extension}"))
        val actual = image.openInputStream().use { it.readBytes() }
        assertArrayEquals("DL_IMAGE_POSITIVE_BYTES_EXACT", bytes, actual)
        assertEquals("DL_IMAGE_POSITIVE_ACTUAL_TYPE", type, ImageUtil.findImageType { actual.inputStream() })
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(actual, 0, actual.size))
        try {
            assertEquals("DL_IMAGE_POSITIVE_WIDTH", width, bitmap.width)
            assertEquals("DL_IMAGE_POSITIVE_HEIGHT", height, bitmap.height)
            assertEquals("DL_IMAGE_POSITIVE_WHITE_PIXEL", Color.WHITE, bitmap.getPixel(width / 2, height / 2))
        } finally {
            bitmap.recycle()
        }
        assertEquals("DL_IMAGE_POSITIVE_ONE_CACHE_CHAPTER", 1, outcome.cache.getDownloadCount(outcome.manga))
        assertTrue("DL_IMAGE_POSITIVE_CACHE_DOWNLOADED", outcome.downloaded(skipCache = false))
        assertTrue("DL_IMAGE_POSITIVE_FILESYSTEM_DOWNLOADED", outcome.downloaded(skipCache = true))
        assertFalse("DL_IMAGE_POSITIVE_STAGING_PUBLISHED", outcome.staging.exists())
        assertEquals("DL_IMAGE_POSITIVE_HTTP_COUNT", expectedResponses, outcome.responses.get())
        assertEquals("DL_IMAGE_POSITIVE_RESPONSE_CLOSED", expectedResponses, outcome.closedBodies.get())
    }

    private fun assertProtectedMetadata(outcome: Outcome) {
        assertEquals("DL_IMAGE_CANONICAL_METADATA_PRESERVED", outcome.protectedMetadata, metadata(outcome.canonical))
        assertEquals(
            "DL_IMAGE_UNRELATED_SOURCE_METADATA_PRESERVED",
            outcome.originalMetadata,
            metadata(outcome.originalCanonical),
        )
    }

    private fun cacheImage(fixture: DownloaderEndToEndFixture, imageUrl: String, bytes: ByteArray): File {
        val chapterCache = field(fixture, "chapterCache") as ChapterCache
        val closedBodies = AtomicInteger()
        Response.Builder()
            .request(Request.Builder().url(imageUrl).build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(trackedBody(bytes.toResponseBody("application/octet-stream".toMediaType()), closedBodies))
            .build()
            .use { chapterCache.putImageToCache(imageUrl, it) }
        assertEquals("DL_IMAGE_SEEDED_CHAPTER_CACHE_BODY_CLOSED_ONCE", 1, closedBodies.get())
        assertTrue("DL_IMAGE_SEEDED_CHAPTER_CACHE_PRESENT", chapterCache.isImageInCache(imageUrl))
        return chapterCache.getImageFile(imageUrl).also {
            assertArrayEquals("DL_IMAGE_SEEDED_CHAPTER_CACHE_BYTES", bytes, it.readBytes())
        }
    }

    private fun assertOtherCachedImage(fixture: DownloaderEndToEndFixture, bytes: ByteArray, modified: Long) {
        val chapterCache = field(fixture, "chapterCache") as ChapterCache
        assertTrue("DL_IMAGE_OTHER_CHAPTER_CACHE_PRESENT", chapterCache.isImageInCache(OTHER_CACHE_URL))
        val file = chapterCache.getImageFile(OTHER_CACHE_URL)
        assertArrayEquals("DL_IMAGE_OTHER_CHAPTER_CACHE_BYTES_PRESERVED", bytes, file.readBytes())
        assertEquals("DL_IMAGE_OTHER_CHAPTER_CACHE_MTIME_PRESERVED", modified, file.lastModified())
    }

    private fun assertDownloadWrites(
        fixture: DownloaderEndToEndFixture,
        outcome: Outcome,
        expectedModes: List<String>,
    ) {
        val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
        val temporaryId = session.documentId(File(outcome.staging, "001.tmp"))
        assertEquals(
            "DL_IMAGE_EXACT_TEMP_WRITE_MODES",
            expectedModes,
            session.writeModes.filter { it.first == temporaryId }.map { it.second },
        )
    }

    private val ownedTransports = mutableListOf<OwnedTransport>()

    private suspend fun withFixture(
        method: String,
        case: String,
        block: suspend (DownloaderEndToEndFixture, JSONObject) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("downloaderImageValidation") == "true") {
            "Explicit downloaderImageValidation opt-in required"
        }
        val runId = requireNotNull(arguments.getString("downloaderImageValidationRunId"))
        check(UUID.fromString(runId).toString() == runId) { "Canonical downloaderImageValidationRunId required" }
        NativeDiagnosticIdleGuard.requireIdle(target)
        var applicationDownloads: DownloadManager? = null
        instrumentation.runOnMainSync { applicationDownloads = Injekt.get<DownloadManager>() }
        withTimeout(10_000) { checkNotNull(applicationDownloads).awaitInitialization() }
        withTimeout(10_000) {
            while (target.getSharedPreferences("active_downloads", Context.MODE_PRIVATE).all.isNotEmpty() ||
                !emptyDownloadStoreOnDisk(target)
            ) {
                delay(20)
            }
        }
        NativeDiagnosticIdleGuard.requireIdle(target)
        val beforePreferences = preferenceSnapshot(target)
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("testMethod", method).put("case", case).put("terminal", false).put("passed", false)
            .put("actualPublicQueueAndDownloaderStart", true).put("actualSafProvider", true)
            .put("pageListFromOwnedSyntheticSource", true).put("actualActivity", false)
            .put("liveSiteOrTranslationServerCalls", 0).put("nativeOcrOrTranslationInvoked", false)
            .put("nativeImageFormatSniffingInvoked", true)
            .put("downloadStartupAwaited", true).put("downloadStoreDiskReady", true)
        val fixture = DownloaderEndToEndFixture(target, archive = false)
        var failure: Throwable? = null
        try {
            fixture.prepare()
            block(fixture, report)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                    report.put("fixtureClosed", true)
                } catch (cleanup: Throwable) {
                    failure = preserveFailure(failure, cleanup)
                }
                for (resource in ownedTransports.asReversed()) {
                    try {
                        resource.close()
                    } catch (cleanup: Throwable) {
                        failure = preserveFailure(failure, cleanup)
                    }
                }
                ownedTransports.clear()
                try {
                    assertEquals("DL_IMAGE_RAW_PREFERENCES_PRESERVED", beforePreferences, preferenceSnapshot(target))
                    NativeDiagnosticIdleGuard.requireIdle(target)
                    report.put("rawPreferencesUnchanged", true).put("ownedSourcesAndClientsClosed", true)
                } catch (cleanup: Throwable) {
                    failure = preserveFailure(failure, cleanup)
                }
                report.put("terminal", true).put("passed", failure == null)
                emit(report)
            }
        }
        failure?.let { throw it }
    }

    private fun emptyDownloadStoreOnDisk(context: Context): Boolean {
        val file = File(context.applicationInfo.dataDir, "shared_prefs/active_downloads.xml")
        if (!file.isFile || file.length() !in 1L..1_048_576L) return false
        return try {
            file.inputStream().use { input ->
                val parser = Xml.newPullParser().apply { setInput(input, "UTF-8") }
                var rootSeen = false
                while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                    when (parser.eventType) {
                        XmlPullParser.START_TAG -> {
                            if (rootSeen || parser.depth != 1 || parser.name != "map") return false
                            rootSeen = true
                        }
                        XmlPullParser.TEXT -> if (!parser.isWhitespace) return false
                    }
                    parser.next()
                }
                rootSeen
            }
        } catch (_: IOException) {
            false
        } catch (_: XmlPullParserException) {
            false
        }
    }

    private data class ValidImage(val bytes: ByteArray, val type: ImageUtil.ImageType, val width: Int, val height: Int)

    private data class Outcome(
        val queued: Download,
        val page: Page,
        val manga: Manga,
        val chapter: Chapter,
        val source: HttpSource,
        val provider: DownloadProvider,
        val cache: DownloadCache,
        val mangaDirectory: File,
        val canonical: File,
        val staging: File,
        val chapterName: String,
        val protectedMetadata: Map<String, String>,
        val originalCanonical: File,
        val originalMetadata: Map<String, String>,
        val responses: AtomicInteger,
        val closedBodies: AtomicInteger,
        val requestedOffsets: CopyOnWriteArrayList<Long>,
        val responseCodes: CopyOnWriteArrayList<Int>,
    ) {
        fun readable() = provider.findReadableDownloadedChapterDir(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            source,
        )

        fun downloaded(skipCache: Boolean) = cache.isChapterDownloaded(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            source.id,
            skipCache,
        )

        fun report(report: JSONObject) {
            report.put("pageReady", page.status == Page.State.Ready).put("pageError", page.status is Page.State.Error)
                .put("chapterState", queued.status.name).put("readablePublication", readable() != null)
                .put("cachedChapterCount", cache.getDownloadCount(manga))
                .put("httpImageResponses", responses.get()).put("closedImageResponseBodies", closedBodies.get())
                .put("httpImageResponseCodes", JSONArray(responseCodes.toList()))
                .put("payloadAndMimeSentByActualLoopbackServer", responses.get() > 0)
                .put("stagingStillExists", staging.exists())
                .put("canonicalMetadataPreserved", protectedMetadata == metadata(canonical))
                .put("unrelatedSourceMetadataPreserved", originalMetadata == metadata(originalCanonical))
        }
    }

    private class OwnedTransport(
        private val client: OkHttpClient,
        private val server: ImageResponseServer,
    ) {
        var registration: OnlineReaderSourceRegistration? = null

        fun close() {
            // Fixture.close has joined every owned downloader/cache callback before this source lease ends.
            var failure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try {
                    action()
                } catch (cleanup: Throwable) {
                    failure = preserveFailure(failure, cleanup)
                }
            }
            attempt { registration?.close() }
            attempt { client.dispatcher.cancelAll() }
            attempt { client.connectionPool.evictAll() }
            attempt { client.dispatcher.executorService.shutdownNow() }
            attempt { check(client.dispatcher.executorService.awaitTermination(3, TimeUnit.SECONDS)) }
            attempt { server.close() }
            attempt {
                check(client.dispatcher.runningCallsCount() == 0 && client.connectionPool.connectionCount() == 0)
            }
            failure?.let { throw it }
        }
    }

    /** Bounded neutral wire response, including the intentionally false MIME; never reaches a live source. */
    private class ImageResponseServer(
        private val bytes: ByteArray,
        private val mime: String,
        private val retryPayload: ByteArray? = null,
        private val firstResponseBytes: Int? = null,
    ) {
        init {
            check(firstResponseBytes == null || firstResponseBytes in 1 until bytes.size)
        }

        private val socket = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        private val workers = Executors.newFixedThreadPool(2)
        private val closed = AtomicBoolean()
        val requests = AtomicInteger()
        val requestedOffsets = CopyOnWriteArrayList<Long>()
        val baseUrl = "http://127.0.0.1:${socket.localPort}"

        @Volatile var failure: Exception? = null
            private set

        private val acceptor = Thread({
            try {
                while (!closed.get()) {
                    val client = socket.accept()
                    clients += client
                    workers.execute { serve(client) }
                }
            } catch (error: Exception) {
                if (!closed.get()) failure = error
            }
        }, "downloader-image-validation-http").apply {
            isDaemon = true
            start()
        }

        private fun serve(client: Socket) {
            try {
                client.use {
                    it.soTimeout = 5_000
                    val input = it.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val request = requireNotNull(input.readLine())
                        .also { line -> check(line.length <= 4096) }.split(' ')
                    check(request.size == 3 && request[0] == "GET" && request[1] == "/image/1")
                    var headers = 0
                    var offset: Long? = null
                    while (true) {
                        val line = requireNotNull(input.readLine())
                        if (line.isEmpty()) break
                        check(++headers <= 64 && line.length <= 8192)
                        if (line.substringBefore(':').equals("Range", ignoreCase = true)) {
                            check(offset == null)
                            val range = Regex("bytes=([0-9]+)-").matchEntire(line.substringAfter(':').trim())
                            offset = checkNotNull(range?.groupValues?.get(1)?.toLongOrNull())
                        }
                    }
                    val attempt = requests.incrementAndGet()
                    requestedOffsets += offset ?: -1L
                    val payload = if (attempt > 1) retryPayload ?: bytes else bytes
                    val partial = attempt > 1 && retryPayload != null && offset != null
                    val start = if (partial) checkNotNull(offset) else 0L
                    check(start in 0 until payload.size.toLong())
                    val length = payload.size - start.toInt()
                    val status = if (partial) "206 Partial Content" else "200 OK"
                    val rangeHeader = if (partial) {
                        "Content-Range: bytes $start-${payload.lastIndex}/${payload.size}\r\n"
                    } else {
                        ""
                    }
                    it.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: $length\r\n" +
                                    rangeHeader + "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII),
                        )
                        write(payload, start.toInt(), if (attempt == 1) firstResponseBytes ?: length else length)
                        flush()
                    }
                }
            } catch (error: Exception) {
                if (!closed.get()) failure = error
            } finally {
                clients -= client
            }
        }

        fun close() {
            closed.set(true)
            socket.close()
            clients.forEach { runCatching { it.close() } }
            workers.shutdownNow()
            acceptor.join(3_000)
            check(!acceptor.isAlive && workers.awaitTermination(3, TimeUnit.SECONDS))
            check(clients.isEmpty())
            check(failure == null) { "Owned neutral image server failed" }
        }
    }

    private companion object {
        const val OTHER_CACHE_URL = "http://127.0.0.1/neutral-other-cached-image"
        val INVALID_BODY = "<!doctype html><html><body>neutral-invalid-image</body></html>"
            .toByteArray(Charsets.US_ASCII)
        val UNKNOWN_BINARY = ByteArray(64) { (it * 37 + 13).toByte() }
        val METADATA = "<?xml version=\"1.0\"?><ComicInfo><Title>Neutral preserved metadata</Title></ComicInfo>"
            .toByteArray()

        fun field(owner: Any, name: String): Any = requireNotNull(
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner),
        )

        fun scopeJob(owner: Any): Job = requireNotNull((field(owner, "scope") as CoroutineScope).coroutineContext[Job])

        fun metadata(directory: File): Map<String, String> = directory.listFiles().orEmpty().associate {
            check(it.isFile)
            it.name to sha(it.readBytes())
        }

        fun preferenceSnapshot(context: Context): Map<String, String> {
            val preferences = File(context.applicationInfo.dataDir, "shared_prefs")
            return preferences.walkTopDown().filter { it.isFile }.associate {
                it.relativeTo(preferences).invariantSeparatorsPath to sha(it.readBytes())
            }
        }

        fun encoded(format: Bitmap.CompressFormat, width: Int = 32, height: Int = 40): ByteArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.eraseColor(Color.WHITE)
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(format, 100, out))
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun trackedBody(delegate: ResponseBody, closedBodies: AtomicInteger): ResponseBody = object : ResponseBody() {
            private val closed = AtomicBoolean()
            private val input = object : ForwardingSource(delegate.source()) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        if (closed.compareAndSet(false, true)) closedBodies.incrementAndGet()
                    }
                }
            }.buffer()
            override fun contentType() = delegate.contentType()
            override fun contentLength() = delegate.contentLength()
            override fun source(): BufferedSource = input
        }

        fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

        fun preserveFailure(previous: Throwable?, cleanup: Throwable): Throwable {
            if (previous == null || cleanup is VirtualMachineError || cleanup is ThreadDeath ||
                cleanup is LinkageError
            ) {
                previous?.let(cleanup::addSuppressed)
                return cleanup
            }
            previous.addSuppressed(cleanup)
            return previous
        }

        fun emit(report: JSONObject) {
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply { putString("downloaderImageValidationEvidence", report.toString()) },
            )
        }
    }
}

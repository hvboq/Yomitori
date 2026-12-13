// This test-only package permits delegation through UniFile's package-private constructor.
package com.hippo.unifile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.testprovider.SafAliasDocumentsProvider
import mihon.translation.DownloaderEndToEndFixture
import mihon.translation.NativeDiagnosticIdleGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.getDisplayMaxHeightInPx
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Actual Downloader boundaries; neutral private files, platform image decoding and libarchive ZIP writing. */
@RunWith(AndroidJUnit4::class)
class DownloaderStorageBoundaryTest {
    @Test(timeout = 60_000)
    fun thousandPageTallImageUsesItsStoredPrefixAndPreservesCollidingNeighbors() = assertTallSplitSuccess(
        "thousandPageTallImageUsesItsStoredPrefixAndPreservesCollidingNeighbors",
        Faults(priority = listOf("00010.png", "0010.png")),
    )

    @Test(timeout = 60_000)
    fun sourceDeletedBeforeFalseReturnKeepsCompleteSplitPages() = assertTallSplitSuccess(
        "sourceDeletedBeforeFalseReturnKeepsCompleteSplitPages",
        Faults(deleteSourceThenRefuse = true),
    )

    private fun assertTallSplitSuccess(method: String, faults: Faults): Unit = runBlocking {
        withFixture(method) { fixture, report ->
            val directory = caseDirectory(fixture, "tall")
            val height = getDisplayMaxHeightInPx * 2 + 16
            check(height in 97..32_768)
            val target = File(directory, "0001.png").apply { writeBytes(encoded(Color.WHITE, height)) }
            val neighbors = listOf("0010.png", "00010.png").associateWith { encoded(Color.BLACK, height) }
            neighbors.forEach { (name, bytes) -> File(directory, name).writeBytes(bytes) }
            val unrelated = File(directory, "unrelated.bin").apply { writeBytes(byteArrayOf(3, 1, 4, 1, 5)) }
            val source = field(field(fixture, "server"), "source") as HttpSource
            val pages = List(1000) { Page(it, "/neutral/$it", "${source.baseUrl}/image/1.png") }
            val download = Download(source, field(fixture, "manga") as Manga, field(fixture, "chapter") as Chapter)
                .apply { this.pages = pages }
            (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(true)
            // Provider enumeration order must not make either prefix collision the selected source.
            val wrapped = FaultFile(uni(directory), faults)
            val owner = downloader(fixture)
            invokeSuspend(owner, "getOrDownloadImage", pages[0], download, wrapped)
            val parts = directory.listFiles().orEmpty().filter { it.name.startsWith("0001__") }.sortedBy { it.name }
            report.put("pageCount", pages.size).put("storedPrefixDigits", 4).put("splitPartCount", parts.size)
                .put("collidingNeighborCount", neighbors.size)
            assertEquals("TALL_PAGE_READY", Page.State.Ready, pages[0].status)
            assertEquals("TALL_EXACT_PART_NAMES", listOf("0001__001.jpg", "0001__002.jpg"), parts.map { it.name })
            assertFalse("TALL_SOURCE_REPLACED_BY_SPLITS", target.exists())
            assertEquals("TALL_READY_URI_IS_FIRST_SPLIT", Uri.fromFile(parts.first()), pages[0].uri)
            val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
            val readyBytes = checkNotNull(resolver.openInputStream(checkNotNull(pages[0].uri))).use { it.readBytes() }
            assertArrayEquals("TALL_READY_URI_READABLE", parts.first().readBytes(), readyBytes)
            var decodedHeight = 0
            for (part in parts) {
                val bitmap = checkNotNull(BitmapFactory.decodeFile(part.path))
                try {
                    assertEquals("TALL_SPLIT_WIDTH", 16, bitmap.width)
                    val center = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    assertTrue("TALL_CORRECT_SOURCE_PIXELS", Color.red(center) >= 250 && Color.green(center) >= 250)
                    decodedHeight += bitmap.height
                } finally {
                    bitmap.recycle()
                }
            }
            assertEquals("TALL_COMPLETE_HEIGHT", height, decodedHeight)
            if (faults.deleteSourceThenRefuse) assertEquals("TALL_AMBIGUOUS_DELETE_REACHED", 1, faults.splitFaultHits)
            neighbors.forEach { (name, bytes) ->
                assertArrayEquals("TALL_NEIGHBOR_PRESERVED", bytes, File(directory, name).readBytes())
            }
            assertArrayEquals("TALL_UNRELATED_PRESERVED", byteArrayOf(3, 1, 4, 1, 5), unrelated.readBytes())
            val beforeRetry = snapshot(directory)
            invokeSuspend(owner, "getOrDownloadImage", pages[0], download, wrapped)
            assertEquals("TALL_REPEAT_DOES_NOT_RESPLIT", beforeRetry, snapshot(directory))
            assertEquals("TALL_REPEAT_READY", Page.State.Ready, pages[0].status)
            report.put("decodedHeightMatched", true).put("neighborBytesPreserved", true)
                .put("samePageRepeatUnchanged", true).put("realImageDecode", true)
        }
    }

    @Test(timeout = 60_000)
    fun silentlyDiscardedSecondSplitKeepsOriginalPage() = assertTallSplitFallback(
        "silentlyDiscardedSecondSplitKeepsOriginalPage",
        Faults(discardSecondSplit = true),
    )

    @Test(timeout = 60_000)
    fun refusedSourceDeletionKeepsOnlyOriginalPage() = assertTallSplitFallback(
        "refusedSourceDeletionKeepsOnlyOriginalPage",
        Faults(refuseSourceDeletion = true),
    )

    @Test(timeout = 60_000)
    fun cancellationAfterLastSplitWriteKeepsOnlyOriginalPage(): Unit = runBlocking {
        withFixture("cancellationAfterLastSplitWriteKeepsOnlyOriginalPage") { fixture, _ ->
            val directory = caseDirectory(fixture, "tall-cancel")
            val original = encoded(Color.WHITE, getDisplayMaxHeightInPx * 2 + 16)
            val source = File(directory, "001.png").apply { writeBytes(original) }
            val download = singlePageDownload(fixture)
            val page = download.pages!!.single()
            (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(true)
            var cancellationObserved = false
            val attempt = launch {
                val splitJob = coroutineContext.job
                val faults = Faults(afterSecondSplitClosed = { closed ->
                    check(source.isFile && closed.length() > 0)
                    splitJob.cancel()
                })
                try {
                    val staging = FaultFile(uni(directory), faults)
                    invokeSuspend(downloader(fixture), "getOrDownloadImage", page, download, staging)
                } catch (cancelled: CancellationException) {
                    cancellationObserved = true
                    throw cancelled
                }
            }
            attempt.join()
            assertTrue("TALL_SPLIT_CANCEL_PROPAGATED", attempt.isCancelled && cancellationObserved)
            assertTrue("TALL_SPLIT_CANCEL_SOURCE_RETAINED", source.isFile)
            assertArrayEquals(original, source.readBytes())
            assertEquals(listOf(source.name), directory.list()?.toList())
            assertFalse(page.status == Page.State.Ready)
        }
    }

    private fun assertTallSplitFallback(method: String, faults: Faults): Unit = runBlocking {
        withFixture(method) { fixture, report ->
            val directory = caseDirectory(fixture, "tall-rollback")
            val original = encoded(Color.WHITE, getDisplayMaxHeightInPx * 2 + 16)
            val image = File(directory, "001.png").apply { writeBytes(original) }
            val download = singlePageDownload(fixture)
            val page = download.pages!!.single()
            (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(true)
            invokeSuspend(downloader(fixture), "getOrDownloadImage", page, download, FaultFile(uni(directory), faults))

            report.put("faultHits", faults.splitFaultHits).put("sourceRetained", image.isFile)
            assertEquals("TALL_SPLIT_FAULT_REACHED", 1, faults.splitFaultHits)
            assertTrue("TALL_SPLIT_SOURCE_RETAINED", image.isFile)
            assertArrayEquals("TALL_SPLIT_ORIGINAL_BYTES", original, image.readBytes())
            assertEquals("TALL_SPLIT_NO_INCOMPLETE_OR_DUPLICATE_PARTS", listOf(image.name), directory.list()?.toList())
            assertEquals("TALL_SPLIT_FALLBACK_READY", Page.State.Ready, page.status)
            assertEquals("TALL_SPLIT_FALLBACK_URI", Uri.fromFile(image), page.uri)
        }
    }

    @Test(timeout = 60_000)
    fun mixedSourceAndSplitTailPreserveBothAndPreventPublication(): Unit = runBlocking {
        withFixture("mixedSourceAndSplitTailPreserveBothAndPreventPublication") { fixture, _ ->
            val directory = caseDirectory(fixture, "mixed")
            File(directory, "001.png").writeBytes(encoded(Color.WHITE, getDisplayMaxHeightInPx * 2 + 16))
            File(directory, "001__002.jpg").writeBytes(encoded(Color.BLACK, 40, Bitmap.CompressFormat.JPEG))
            val before = snapshot(directory)
            val owner = downloader(fixture)
            for (split in listOf(true, false)) {
                (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(split)
                val download = singlePageDownload(fixture)
                val page = download.pages!!.single()
                val staging = uni(directory)
                invokeSuspend(owner, "getOrDownloadImage", page, download, staging)
                assertEquals("TALL_MIXED_SOURCE_AND_TAIL_PRESERVED", before, snapshot(directory))
                assertNull(
                    "TALL_MIXED_PUBLICATION_REFUSED",
                    invokeSuspend(owner, "downloadInventory", download, staging),
                )
            }
        }
    }

    @Test(timeout = 60_000)
    fun receiptWithMatchingOriginalCannotClaimForeignPart(): Unit = runBlocking {
        withFixture("receiptWithMatchingOriginalCannotClaimForeignPart") { fixture, _ ->
            val directory = caseDirectory(fixture, "conflicting-part")
            val original = encoded(Color.WHITE, getDisplayMaxHeightInPx * 4 + 16)
            val source = File(directory, "001.png").apply { writeBytes(original) }
            assertTrue(ImageUtil.splitTallImage(uni(directory), uni(source), "001"))
            assertFalse(source.exists())
            val receipt = directory.list().orEmpty().single { it.startsWith(".yomitori-split-001-v1-3-") }
            assertTrue(receipt.endsWith(".tmp"))
            val conflicted = File(directory, "001__002.jpg")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(conflicted.path, bounds)
            assertEquals(16, bounds.outWidth)
            source.writeBytes(original)
            conflicted.writeBytes(encoded(Color.BLUE, bounds.outHeight, Bitmap.CompressFormat.JPEG))
            val before = snapshot(directory)
            val owner = downloader(fixture)
            for (split in listOf(true, false)) {
                (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(split)
                val download = singlePageDownload(fixture)
                val page = download.pages!!.single()
                repeat(2) {
                    invokeSuspend(owner, "getOrDownloadImage", page, download, uni(directory))
                    assertTrue("TALL_FOREIGN_PART_REFUSED", page.status is Page.State.Error)
                    assertEquals("TALL_FOREIGN_GROUP_PRESERVED", before, snapshot(directory))
                }
            }
        }
    }

    @Test(timeout = 60_000)
    fun missingMiddleSplitRecoversFromFreshPage() = assertLegacySplitRetry(
        "missingMiddleSplitRecoversFromFreshPage",
        "001__003.jpg",
        encoded(Color.BLACK, 40, Bitmap.CompressFormat.JPEG),
    )

    @Test(timeout = 60_000)
    fun intactLegacySplitRefreshesFromAuthoritativePageOnFirstResume() = assertLegacySplitRetry(
        "intactLegacySplitRefreshesFromAuthoritativePageOnFirstResume",
        "001__002.jpg",
        encoded(Color.WHITE, 40, Bitmap.CompressFormat.JPEG),
        rejectFirst = false,
    )

    @Test(timeout = 60_000)
    fun lostFinalPartOfCompletedSplitCannotResumeAsShorterPage(): Unit = runBlocking {
        withFixture("lostFinalPartOfCompletedSplitCannotResumeAsShorterPage", listOf("/image/1.png")) { fixture, _ ->
            val directory = caseDirectory(fixture, "lost-last")
            val height = getDisplayMaxHeightInPx * 4 + 16
            File(directory, "001.png").writeBytes(encoded(Color.WHITE, height))
            val neighbor = File(directory, "002.png")
            val protectedBytes = encoded(Color.BLUE, 32).also(neighbor::writeBytes)
            (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(true)
            val initial = singlePageDownload(fixture)
            val staging = uni(directory)
            val owner = downloader(fixture)
            invokeSuspend(owner, "getOrDownloadImage", initial.pages!!.single(), initial, staging)
            val first = File(directory, "001__001.jpg")
            val last = File(directory, "001__003.jpg")
            assertEquals(Page.State.Ready, initial.pages!!.single().status)
            assertEquals(Uri.fromFile(first), initial.pages!!.single().uri)
            val parts = directory.listFiles().orEmpty().filter { it.name.endsWith(".jpg") }
            assertEquals(3, parts.size)
            assertEquals(
                height,
                parts.sumOf { part ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(part.path, bounds)
                    assertEquals(16, bounds.outWidth)
                    bounds.outHeight
                },
            )
            check(last.delete())
            val before = snapshot(directory)
            val resumed = singlePageDownload(fixture)
            val page = resumed.pages!!.single()
            invokeSuspend(owner, "getOrDownloadImage", page, resumed, staging)
            assertTrue("TALL_MISSING_FINAL_PART_REFUSED", page.status is Page.State.Error)
            assertEquals(before, snapshot(directory))

            invokeSuspend(owner, "getOrDownloadImage", page, resumed, staging)
            val fresh = File(directory, "001.png")
            assertEquals(Page.State.Ready, page.status)
            assertEquals(Uri.fromFile(fresh), page.uri)
            val expected = (field(field(fixture, "server"), "pages") as List<*>).first() as ByteArray
            assertArrayEquals(expected, fresh.readBytes())
            assertArrayEquals(protectedBytes, neighbor.readBytes())
            assertEquals(setOf(fresh.name, neighbor.name), directory.list()?.toSet())
        }
    }

    @Test(timeout = 60_000)
    fun lostSplitAfterReadyPreventsPublicChapterPublication(): Unit = runBlocking {
        withFixture(
            "lostSplitAfterReadyPreventsPublicChapterPublication",
            listOf("/chapter", "/image/2.png", "/image/1.png"),
        ) { fixture, report ->
            val manager = field(fixture, "manager") as DownloadManager
            val manga = field(fixture, "manga") as Manga
            val chapter = field(fixture, "chapter") as Chapter
            val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
            val canonical = field(fixture, "canonical") as File
            val metadata = snapshot(canonical)
            val staging = File(canonical.parentFile, canonical.name + "_tmp").apply { check(mkdir()) }
            File(staging, "001.png").writeBytes(encoded(Color.WHITE, getDisplayMaxHeightInPx * 4 + 16))
            (field(fixture, "downloadPreferences") as DownloadPreferences).apply {
                parallelPageLimit.set(1)
                splitTallImages.set(true)
            }
            manager.downloadChapters(manga, listOf(chapter), autoStart = false)
            val queued = manager.queueState.value.single()
            val gate = session.gateNextWrite(File(staging, "002.tmp"))
            val remaining = listOf("001__001.jpg", "001__002.jpg")
            val preserved = try {
                assertTrue(manager.downloaderStart())
                assertTrue("TALL_PUBLIC_SECOND_PAGE_WRITING", gate.awaitEntered(10_000))
                assertEquals("TALL_PUBLIC_FIRST_PAGE_READY", Page.State.Ready, queued.pages!!.first().status)
                val last = File(staging, "001__003.jpg")
                assertTrue(last.length() > 0 && last.delete())
                remaining.associateWith { File(staging, it).readBytes() }
            } finally {
                gate.release()
            }
            withTimeout(20_000) {
                while (manager.isRunning || queued.status == Download.State.DOWNLOADING) delay(10)
            }
            assertEquals("TALL_PUBLIC_INCOMPLETE_CHAPTER_REFUSED", Download.State.ERROR, queued.status)
            assertEquals(queued, manager.queueState.value.single())
            val pages = checkNotNull(queued.pages)
            assertTrue(pages.first().status is Page.State.Error)
            assertEquals(0, pages.first().progress)
            assertNull(pages.first().uri)
            assertEquals(Page.State.Ready, pages.last().status)
            assertTrue(staging.isDirectory)
            assertFalse(File(canonical.parentFile, canonical.name + "_dl").exists())
            assertEquals(metadata, snapshot(canonical))
            preserved.forEach { (name, bytes) -> assertArrayEquals(bytes, File(staging, name).readBytes()) }
            val server = field(fixture, "server")
            val expected = field(server, "pages") as List<*>
            assertArrayEquals(expected[1] as ByteArray, File(staging, "002.png").readBytes())
            for (skipCache in listOf(false, true)) {
                assertFalse(
                    manager.isChapterDownloaded(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        manga.title,
                        queued.source.id,
                        skipCache,
                    ),
                )
            }
            assertEquals(listOf("/chapter", "/image/2.png"), (field(server, "requests") as Collection<*>).toList())
            assertTrue("TALL_PUBLIC_SINGLE_RETRY", manager.downloaderStart(retryErrors = true))
            withTimeout(20_000) {
                while (manager.queueState.value.isNotEmpty() || manager.isRunning) {
                    check(queued.status != Download.State.ERROR || manager.isRunning)
                    delay(10)
                }
            }
            assertEquals(Download.State.DOWNLOADED, queued.status)
            val visible = manager.buildPageList(queued.source, manga, chapter)
            assertEquals(expected.size, visible.size)
            val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
            visible.forEachIndexed { index, page ->
                val bytes = checkNotNull(resolver.openInputStream(checkNotNull(page.uri))).use { it.readBytes() }
                assertArrayEquals(expected[index] as ByteArray, bytes)
            }
            assertEquals(metadata, snapshot(canonical))
            report.put("actualPublicQueue", true).put("firstPageReadyBeforePartRemoved", true)
                .put("recoveredOnSingleRetry", true)
        }
    }

    @RunWith(AndroidJUnit4::class)
    class SplitProcessDeath {
        private fun directory(): File {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val arguments = InstrumentationRegistry.getArguments()
            check(target.packageName == "app.yomitori.yakuyomi.audit")
            check(arguments.getString("downloaderStorageBoundaryRegression") == "true")
            val id = checkNotNull(arguments.getString("splitDeathRunId"))
            check(id == UUID.fromString(id).toString())
            NativeDiagnosticIdleGuard.requireIdle(target)
            return File(target.cacheDir.canonicalFile, "tall-split-$id").also { check(it == it.canonicalFile) }
        }

        @Test(timeout = 180_000)
        fun writeTwoPartsAndWait(): Unit = runBlocking {
            val root = directory()
            check(root.mkdir())
            try {
                val staging = File(root, "staging").apply { check(mkdir()) }
                val original = encoded(Color.WHITE, getDisplayMaxHeightInPx * 4 + 16)
                File(root, "reference.png").writeBytes(original)
                val source = File(staging, "001.png").apply { writeBytes(original) }
                File(staging, "002.png").writeBytes(encoded(Color.BLUE, 32))
                val faults = Faults(afterSecondSplitClosed = { closed ->
                    check(source.isFile && closed.isFile && closed.length() > 0)
                    check(File(staging, "001__001.jpg").length() > 0)
                    File(root, "writer").writeText("${Process.myPid()} ${Process.getStartElapsedRealtime()}")
                    check(File(root, "writer").renameTo(File(root, "armed")))
                    CountDownLatch(1).await(150, TimeUnit.SECONDS)
                    error("Host did not terminate the armed test process")
                })
                val wrapped = FaultFile(uni(staging), faults)
                ImageUtil.splitTallImage(wrapped, checkNotNull(wrapped.findFile(source.name)), "001")
                error("Split completed before host termination")
            } finally {
                removeRunDirectory(root)
            }
        }

        @Test(timeout = 60_000)
        fun recoverInNewProcess(): Unit = runBlocking {
            val root = directory()
            val writer = File(root, "armed").readText().split(' ')
            check(writer.size == 2 && writer[0].toInt() != Process.myPid())
            check(writer[1].toLong() < Process.getStartElapsedRealtime())
            try {
                DownloaderStorageBoundaryTest().withFixture("recoverInNewProcess") { fixture, _ ->
                    val staging = File(root, "staging")
                    val original = File(root, "reference.png").readBytes()
                    assertArrayEquals(original, File(staging, "001.png").readBytes())
                    val neighbor = File(staging, "002.png")
                    val neighborBytes = encoded(Color.BLUE, 32)
                    assertArrayEquals(neighborBytes, neighbor.readBytes())
                    val control = caseDirectory(fixture, "split-control")
                    val controlSource = File(control, "001.png").apply { writeBytes(original) }
                    assertTrue(ImageUtil.splitTallImage(uni(control), uni(controlSource), "001"))
                    val expected = control.listFiles().orEmpty().filter { it.name.endsWith(".jpg") }
                        .associate { it.name to it.readBytes() }
                    assertEquals(3, expected.size)
                    (field(fixture, "downloadPreferences") as DownloadPreferences).splitTallImages.set(true)
                    val download = singlePageDownload(fixture)
                    val page = download.pages!!.single()
                    val owner = downloader(fixture)
                    invokeSuspend(owner, "getOrDownloadImage", page, download, uni(staging))
                    if (page.status is Page.State.Error) {
                        assertArrayEquals(original, File(staging, "001.png").readBytes())
                        invokeSuspend(owner, "getOrDownloadImage", page, download, uni(staging))
                    }
                    assertEquals("TALL_RESTART_PAGE_READY", Page.State.Ready, page.status)
                    assertEquals(Uri.fromFile(File(staging, "001__001.jpg")), page.uri)
                    val canonical = field(fixture, "canonical") as File
                    staging.listFiles()!!.forEach { check(it.copyRecursively(File(canonical, it.name))) }
                    val manager = field(fixture, "manager") as DownloadManager
                    val pages = manager.buildPageList(download.source, download.manga, download.chapter)
                    val actual = pages.map { p ->
                        InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
                            .openInputStream(checkNotNull(p.uri))!!.use { it.readBytes() }
                    }
                    val wanted = expected.toSortedMap().values.toList() + listOf(neighborBytes)
                    assertEquals("TALL_RESTART_READER_PAGE_COUNT", wanted.size, actual.size)
                    wanted.zip(actual).forEach { (bytes, visible) -> assertArrayEquals(bytes, visible) }
                }
            } finally {
                removeRunDirectory(root)
            }
        }

        private fun removeRunDirectory(root: File) {
            check(
                root.walkTopDown().take(20).toList().let { files ->
                    files.size < 20 && files.all { it == it.canonicalFile }
                },
            )
            check(root.deleteRecursively())
        }
    }

    @Test(timeout = 60_000)
    fun unreadableSplitTailRecoversFromFreshPage() {
        val jpeg = encoded(Color.BLACK, 40, Bitmap.CompressFormat.JPEG)
        val endMarker = byteArrayOf(0xff.toByte(), 0xd9.toByte())
        assertArrayEquals(endMarker, jpeg.copyOfRange(jpeg.size - 2, jpeg.size))
        val truncated = jpeg.copyOf(jpeg.size - 8)
        assertFalse(endMarker.contentEquals(truncated.copyOfRange(truncated.size - 2, truncated.size)))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(truncated, 0, truncated.size, bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(16, bounds.outWidth)
        assertEquals(40, bounds.outHeight)
        assertLegacySplitRetry("unreadableSplitTailRecoversFromFreshPage", "001__002.jpg", truncated)
    }

    private fun assertLegacySplitRetry(
        method: String,
        tailName: String,
        tail: ByteArray,
        rejectFirst: Boolean = true,
    ): Unit = runBlocking {
        withFixture(method, expectedRequests = listOf("/image/1.png")) { fixture, _ ->
            val directory = caseDirectory(fixture, "legacy-split")
            File(directory, "001__001.jpg").writeBytes(encoded(Color.WHITE, 40, Bitmap.CompressFormat.JPEG))
            File(directory, tailName).writeBytes(tail)
            val neighbor = File(directory, "002.png").apply { writeBytes(encoded(Color.BLUE, 80)) }
            val before = snapshot(directory)
            val download = singlePageDownload(fixture)
            val page = download.pages!!.single()
            val owner = downloader(fixture)
            val staging = uni(directory)
            val server = field(fixture, "server")
            if (rejectFirst) {
                invokeSuspend(owner, "getOrDownloadImage", page, download, staging)
                assertTrue("TALL_LEGACY_INCOMPLETE_PAGE_REJECTED", page.status is Page.State.Error)
                assertEquals("TALL_LEGACY_NO_EARLY_REPLACEMENT", before, snapshot(directory))
                assertTrue("TALL_LEGACY_NO_EARLY_HTTP", (field(server, "requests") as Collection<*>).isEmpty())
            }

            invokeSuspend(owner, "getOrDownloadImage", page, download, staging)
            assertEquals("TALL_LEGACY_RETRY_READY", Page.State.Ready, page.status)
            val fresh = File(directory, "001.png")
            assertEquals("TALL_LEGACY_RETRY_URI", Uri.fromFile(fresh), page.uri)
            assertArrayEquals((field(server, "pages") as List<*>).first() as ByteArray, fresh.readBytes())
            assertEquals(setOf(fresh.name, neighbor.name), directory.list()?.toSet())
            assertEquals(before[neighbor.name], snapshot(directory)[neighbor.name])
        }
    }

    @Test(timeout = 60_000)
    fun repeatedZipWriteFailuresRemoveOnlyTheirNewStagingFiles(): Unit = runBlocking {
        withFixture("repeatedZipWriteFailuresRemoveOnlyTheirNewStagingFiles") { fixture, report ->
            val directory = archiveCase(fixture, "write-failure")
            val source = File(directory, "Chapter_tmp")
            val before = snapshot(directory)
            val faults = Faults(missingSource = File(source, "missing-owned-input.png"))
            val rows = JSONArray()
            repeat(2) { attempt ->
                val error = failure {
                    invokeArchive(
                        fixture,
                        FaultFile(uni(directory), faults),
                        FaultFile(uni(source), faults),
                    )
                }
                val ownStagesGone = faults.created.all { !File(directory, it).exists() }
                val unchanged = before == snapshot(directory)
                rows.put(
                    JSONObject().put("attempt", attempt + 1).put("writeFailed", error is IOException)
                        .put("ownedStagesGone", ownStagesGone).put("protectedTreeUnchanged", unchanged),
                )
                assertTrue("ZIP_SOURCE_DESCRIPTOR_FAULT_REACHED", error is FileNotFoundException)
                assertEquals("ZIP_NEW_STAGE_CREATED", attempt + 1, faults.created.size)
                assertTrue("ZIP_FAILED_NEW_STAGE_REMOVED", ownStagesGone)
                assertTrue("ZIP_SOURCE_AND_UNRELATED_PRESERVED", unchanged)
            }
            assertEquals("ZIP_DISTINCT_OWNED_STAGES", 2, faults.created.distinct().size)
            assertEquals("ZIP_ONLY_OWNED_STAGES_DELETED", faults.created.toSet(), faults.deleted.toSet())
            assertEquals("ZIP_NO_DUPLICATE_DELETE", 2, faults.deleted.size)
            report.put("attempts", rows).put("newStagesCreated", 2).put("newStagesRemaining", 0)
                .put("sourceDescriptorFaults", rows.length()).put("realZipWriter", true)
        }
    }

    @Test(timeout = 60_000)
    fun editedPageSurvivesCompletedArchivePublication() = assertArchivePreservesEdit(
        "editedPageSurvivesCompletedArchivePublication",
        editReceipt = false,
    )

    @Test(timeout = 60_000)
    fun changedSplitReceiptSurvivesCompletedArchivePublication() = assertArchivePreservesEdit(
        "changedSplitReceiptSurvivesCompletedArchivePublication",
        editReceipt = true,
    )

    private fun assertArchivePreservesEdit(method: String, editReceipt: Boolean): Unit = runBlocking {
        withFixture(method, listOf("/chapter", "/image/2.png")) { fixture, report ->
            val canonical = field(fixture, "canonical") as File
            val metadata = snapshot(canonical)
            val staging = File(canonical.parentFile, canonical.name + "_tmp").apply { check(mkdir()) }
            val archive = File(canonical.parentFile, canonical.name + ".cbz")
            val pageNames = if (editReceipt) {
                File(staging, "001.png").writeBytes(encoded(Color.WHITE, getDisplayMaxHeightInPx * 4 + 16))
                listOf("001__001.jpg", "001__002.jpg", "001__003.jpg", "002.png")
            } else {
                val jpeg = encoded(Color.WHITE, 40, Bitmap.CompressFormat.JPEG)
                // Give the simulated editor a one-byte JPEG comment it can change in place.
                File(staging, "001.jpg").writeBytes(
                    jpeg.copyOfRange(0, 2) + byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 3, 1) +
                        jpeg.copyOfRange(2, jpeg.size),
                )
                listOf("001.jpg", "002.png")
            }
            (field(fixture, "downloadPreferences") as DownloadPreferences).apply {
                saveChaptersAsCBZ.set(true)
                splitTallImages.set(editReceipt)
            }
            val manga = field(fixture, "manga") as Manga
            val chapter = field(fixture, "chapter") as Chapter
            val manager = field(fixture, "manager") as DownloadManager
            val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
            val stagingAfterEdit = CompletableDeferred<Map<String, String>>()
            fun archiveContents(file: File) = ZipFile(file).use { zip ->
                zip.entries().asSequence().associate { entry ->
                    entry.name to zip.getInputStream(entry).use { it.readBytes() }
                }
            }
            var archived = emptyMap<String, ByteArray>()
            val observation = session.observeNextRenameTo(archive) { candidate ->
                // The real writer has closed its ZIP; the provider has not renamed it yet.
                try {
                    archived = archiveContents(candidate)
                    assertEquals((pageNames + "ComicInfo.xml").toSet(), archived.keys)
                    archived.forEach { (name, bytes) -> assertArrayEquals(File(staging, name).readBytes(), bytes) }
                    val edited = if (editReceipt) {
                        staging.listFiles()!!.single { it.name.startsWith(".yomitori-split-001-v1-3-") }.also {
                            assertEquals(0L, it.length())
                        }
                    } else {
                        File(staging, "001.jpg")
                    }
                    val id = session.documentId(edited)
                    val modified = edited.lastModified()
                    val bytes = if (editReceipt) byteArrayOf(2) else edited.readBytes().apply { this[6] = 2 }
                    edited.writeBytes(bytes)
                    check(edited.setLastModified(modified))
                    assertEquals(id, session.documentId(edited))
                    assertEquals(modified, edited.lastModified())
                    assertArrayEquals(bytes, edited.readBytes())
                    stagingAfterEdit.complete(snapshot(staging))
                } catch (error: Throwable) {
                    stagingAfterEdit.completeExceptionally(error)
                }
            }
            val queued = try {
                runArchiveDownload(manager, manga, chapter)
            } finally {
                session.clearRenameObservation(observation)
            }
            assertTrue("CBZ_ARCHIVE_RENAME_OBSERVED", stagingAfterEdit.isCompleted)
            val expectedStaging = stagingAfterEdit.await()
            assertEquals(Download.State.DOWNLOADED, queued.status)
            assertEquals(1, manager.getDownloadCount(manga))
            val provider = field(fixture, "provider") as DownloadProvider
            val readable = provider.findReadableDownloadedChapterDir(
                chapter.name,
                chapter.scanlator,
                chapter.url,
                manga.title,
                queued.source,
            )
            assertEquals(archive.name, readable?.name)
            val published = archiveContents(archive)
            assertEquals(archived.keys, published.keys)
            archived.forEach { (name, bytes) -> assertArrayEquals(bytes, published.getValue(name)) }
            val neighbor = (field(field(fixture, "server"), "pages") as List<*>)[1] as ByteArray
            assertArrayEquals(neighbor, published.getValue("002.png"))
            assertEquals(metadata, snapshot(canonical))
            assertEquals("CBZ_CHANGED_STAGING_MUST_SURVIVE", expectedStaging, snapshot(staging))
            report.put("actualPublicQueue", true).put("editedSplitReceipt", editReceipt)
                .put("archiveVerifiedBeforeAndAfterRename", true).put("editedStagingPreserved", true)
        }
    }

    private suspend fun runArchiveDownload(manager: DownloadManager, manga: Manga, chapter: Chapter): Download {
        manager.downloadChapters(manga, listOf(chapter), autoStart = false)
        val queued = manager.queueState.value.single()
        assertTrue(manager.downloaderStart())
        withTimeout(20_000) {
            while (manager.isRunning || manager.queueState.value.isNotEmpty()) {
                check(queued.status != Download.State.ERROR)
                delay(10)
            }
        }
        return queued
    }

    @Test(timeout = 60_000)
    fun failedFinalChildQueryCannotDeleteNewUnarchivedFile(): Unit = runBlocking {
        withFixture(
            "failedFinalChildQueryCannotDeleteNewUnarchivedFile",
            listOf("/chapter", "/image/2.png"),
        ) { fixture, report ->
            val canonical = field(fixture, "canonical") as File
            val staging = File(canonical.parentFile, canonical.name + "_tmp").apply { check(mkdir()) }
            val first = encoded(Color.WHITE, 40)
            File(staging, "001.png").writeBytes(first)
            val archive = File(canonical.parentFile, canonical.name + ".cbz")
            val foreign = File(staging, "new-note.bin")
            val bytes = byteArrayOf(4, 7, 1, 9)
            val session = field(fixture, "session") as SafAliasDocumentsProvider.Session
            val manager = field(fixture, "manager") as DownloadManager
            val manga = field(fixture, "manga") as Manga
            val chapter = field(fixture, "chapter") as Chapter
            (field(fixture, "downloadPreferences") as DownloadPreferences).saveChaptersAsCBZ.set(true)
            val inserted = CompletableDeferred<Unit>()
            val queued = session.failNextEmptyChildQuery(staging) {
                check(archive.isFile && staging.list()?.isEmpty() == true)
                check(foreign.createNewFile())
                foreign.writeBytes(bytes)
                inserted.complete(Unit)
            }.use { runArchiveDownload(manager, manga, chapter) }
            assertTrue("CBZ_FINAL_EMPTY_CHILD_QUERY_FAILED", inserted.isCompleted)
            assertEquals(Download.State.DOWNLOADED, queued.status)
            assertEquals(1, manager.getDownloadCount(manga))
            val provider = field(fixture, "provider") as DownloadProvider
            assertEquals(
                archive.name,
                provider.findReadableDownloadedChapterDir(
                    chapter.name,
                    chapter.scanlator,
                    chapter.url,
                    manga.title,
                    queued.source,
                )?.name,
            )
            ZipFile(archive).use { zip ->
                assertEquals(
                    setOf("001.png", "002.png", "ComicInfo.xml"),
                    zip.entries().asSequence().map { it.name }.toSet(),
                )
                assertArrayEquals(first, zip.getInputStream(zip.getEntry("001.png")).use { it.readBytes() })
                val neighbor = (field(field(fixture, "server"), "pages") as List<*>)[1] as ByteArray
                assertArrayEquals(neighbor, zip.getInputStream(zip.getEntry("002.png")).use { it.readBytes() })
            }
            assertTrue("CBZ_FAILED_CHILD_QUERY_MUST_PRESERVE_FOREIGN_FILE", foreign.isFile)
            assertArrayEquals(bytes, foreign.readBytes())
            report.put("actualPublicQueue", true).put("foreignChildPreservedAfterQueryFailure", true)
        }
    }

    @Test(timeout = 60_000)
    fun editAfterFirstArchiveMemberComparisonSurvivesCleanup(): Unit = runBlocking {
        withFixture("editAfterFirstArchiveMemberComparisonSurvivesCleanup") { fixture, _ ->
            val directory = archiveCase(fixture, "late-edit")
            val source = File(directory, "Chapter_tmp")
            val first = File(source, "001.png")
            val base = first.readBytes()
            fun annotated(label: String): ByteArray {
                val chunk = "tEXtComment\u0000$label".toByteArray(Charsets.US_ASCII)
                val crc = CRC32().apply { update(chunk) }
                val encoded = ByteBuffer.allocate(chunk.size + 8)
                    .putInt(chunk.size - 4).put(chunk).putInt(crc.value.toInt()).array()
                // Insert the text chunk before the final 12-byte IEND chunk.
                return base.copyOf(base.size - 12) + encoded + base.copyOfRange(base.size - 12, base.size)
            }
            val original = annotated("A")
            val edited = annotated("B")
            first.writeBytes(original)
            val modified = first.lastModified()
            val neighbor = encoded(Color.BLUE, 40)
            File(source, "002.png").writeBytes(neighbor)
            val archive = File(directory, "Chapter.cbz")
            val order = listOf("001.png", "002.png")
            val initialReads = mutableListOf<String>()
            val faults = Faults(priority = order, beforeRead = { file ->
                val name = file.name
                if (archive.isFile && name != null && name in order && initialReads.size < 2) {
                    initialReads += name
                    if (initialReads == order) {
                        first.writeBytes(edited)
                        check(first.setLastModified(modified))
                    }
                }
            })
            invokeArchive(fixture, FaultFile(uni(directory), faults), FaultFile(uni(source), faults), pageCount = 2)
            assertEquals("CBZ_READ_SECOND_MEMBER_AFTER_FIRST_COMPARISON", order, initialReads)
            ZipFile(archive).use { zip ->
                assertEquals(order.toSet(), zip.entries().asSequence().map { it.name }.toSet())
                assertArrayEquals(original, zip.getInputStream(zip.getEntry("001.png")).use { it.readBytes() })
                assertArrayEquals(neighbor, zip.getInputStream(zip.getEntry("002.png")).use { it.readBytes() })
            }
            assertTrue("CBZ_EDIT_DURING_COMPARISON_RETAINS_SOURCE", first.isFile)
            assertArrayEquals(edited, first.readBytes())
            assertEquals(modified, first.lastModified())
            val remainingNeighbor = File(source, "002.png")
            if (remainingNeighbor.exists()) assertArrayEquals(neighbor, remainingNeighbor.readBytes())
        }
    }

    @Test(timeout = 60_000)
    fun archivedPagesWithUnknownProviderSizesReleaseStaging(): Unit = runBlocking {
        withFixture("archivedPagesWithUnknownProviderSizesReleaseStaging") { fixture, _ ->
            val directory = archiveCase(fixture, "unreliable-size")
            val source = File(directory, "Chapter_tmp")
            val expected = mapOf(
                "001.png" to File(source, "001.png").readBytes(),
                "002.png" to encoded(Color.BLUE, 40),
            )
            File(source, "002.png").writeBytes(expected.getValue("002.png"))
            val archive = File(directory, "Chapter.cbz")
            val faults = Faults(reportedLength = { file ->
                if (archive.isFile) mapOf("001.png" to 0L, "002.png" to -1L)[file.name] else null
            })
            invokeArchive(fixture, FaultFile(uni(directory), faults), FaultFile(uni(source), faults), pageCount = 2)
            ZipFile(archive).use { zip ->
                assertEquals(expected.keys, zip.entries().asSequence().map { it.name }.toSet())
                expected.forEach { (name, bytes) ->
                    assertArrayEquals(bytes, zip.getInputStream(zip.getEntry(name)).use { it.readBytes() })
                }
            }
            assertFalse("CBZ_UNKNOWN_PROVIDER_SIZE_MUST_RELEASE_VERIFIED_STAGING", source.exists())
        }
    }

    @Test(timeout = 60_000)
    fun disappearedArchiveInputCannotPublishShortenedChapter(): Unit = runBlocking {
        withFixture("disappearedArchiveInputCannotPublishShortenedChapter") { fixture, _ ->
            val directory = archiveCase(fixture, "lost-archive-input")
            val source = File(directory, "Chapter_tmp")
            val last = File(source, "002.png").apply { writeBytes(encoded(Color.BLUE, 40)) }
            val before = snapshot(directory) - "Chapter_tmp/002.png"
            val error = failure {
                invokeArchive(fixture, uni(directory), uni(source), pageCount = 2) {
                    check(last.delete())
                }
            }
            assertTrue("ZIP_STALE_INVENTORY_REFUSED", error is IOException)
            assertEquals("ZIP_NO_TRUNCATED_CHAPTER_OR_NEW_ARCHIVE_STAGE", before, snapshot(directory))
        }
    }

    @Test(timeout = 60_000)
    fun ambiguousArchivePublishFailurePreservesCompletedOutputAndSource(): Unit = runBlocking {
        withFixture("ambiguousArchivePublishFailurePreservesCompletedOutputAndSource") { fixture, report ->
            val directory = archiveCase(fixture, "publish-failure")
            val source = File(directory, "Chapter_tmp")
            val before = snapshot(directory)
            val faults = Faults(renameThenRefuse = true)
            val error = failure {
                invokeArchive(fixture, FaultFile(uni(directory), faults), FaultFile(uni(source), faults))
            }
            assertTrue("ZIP_PUBLISH_FAILURE_PROPAGATED", error is IOException)
            assertEquals("ZIP_AMBIGUOUS_RENAME_REACHED", 1, faults.ambiguousRenames)
            assertEquals("ZIP_AMBIGUOUS_OUTPUT_NOT_DELETED", emptyList<String>(), faults.deleted)
            val published = File(directory, "Chapter.cbz")
            assertTrue("ZIP_AMBIGUOUS_COMPLETE_OUTPUT_PRESERVED", published.isFile)
            ZipFile(published).use { zip ->
                val entry = checkNotNull(zip.getEntry("001.png"))
                assertArrayEquals(
                    "ZIP_AMBIGUOUS_OUTPUT_EXACT",
                    File(source, "001.png").readBytes(),
                    zip.getInputStream(entry).use { it.readBytes() },
                )
            }
            val after = snapshot(directory)
            assertEquals("ZIP_AMBIGUOUS_ONLY_NEW_OUTPUT", before.keys + "Chapter.cbz", after.keys)
            before.forEach { (name, hash) -> assertEquals("ZIP_AMBIGUOUS_SOURCE_PRESERVED", hash, after[name]) }
            report.put("providerRenamedBeforeReturningFalse", true).put("completedArchivePreserved", true)
                .put("protectedTreeUnchanged", true).put("realZipWriter", true)
        }
    }

    private suspend fun withFixture(
        method: String,
        expectedRequests: List<String> = emptyList(),
        block: suspend (DownloaderEndToEndFixture, JSONObject) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        check(InstrumentationRegistry.getArguments().getString("downloaderStorageBoundaryRegression") == "true") {
            "Explicit downloaderStorageBoundaryRegression opt-in required"
        }
        NativeDiagnosticIdleGuard.requireIdle(target)
        val preferencesBefore = preferenceSnapshot(target)
        val report = JSONObject().put("testMethod", method).put("terminal", false).put("passed", false)
            .put("actualDownloaderBoundary", true).put("actualPublicQueue", false).put("actualActivity", false)
            .put("modelInferenceCalls", 0).put("liveSiteOrTranslationServerCalls", 0)
        val fixture = DownloaderEndToEndFixture(target, archive = false)
        var failure: Throwable? = null
        try {
            fixture.prepare()
            block(fixture, report)
            val requests = field(field(fixture, "server"), "requests") as Collection<*>
            assertEquals("STORAGE_BOUNDARY_HTTP_REQUESTS", expectedRequests, requests.toList())
            report.put("httpImageRequests", requests.size)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                    assertEquals("STORAGE_BOUNDARY_RAW_PREFERENCES", preferencesBefore, preferenceSnapshot(target))
                    report.put("fixtureClosed", true).put("rawPreferencesUnchanged", true)
                } catch (cleanup: Throwable) {
                    if (failure == null || cleanup is VirtualMachineError || cleanup is ThreadDeath ||
                        cleanup is LinkageError
                    ) {
                        failure = cleanup
                    } else {
                        failure?.addSuppressed(cleanup)
                    }
                } finally {
                    report.put("terminal", true).put("passed", failure == null)
                    InstrumentationRegistry.getInstrumentation().sendStatus(
                        2,
                        Bundle().apply { putString("downloaderStorageBoundaryEvidence", report.toString()) },
                    )
                }
            }
        }
        failure?.let { throw it }
    }

    private class Faults(
        val priority: List<String> = emptyList(),
        val missingSource: File? = null,
        val renameThenRefuse: Boolean = false,
        val discardSecondSplit: Boolean = false,
        val refuseSourceDeletion: Boolean = false,
        val deleteSourceThenRefuse: Boolean = false,
        val afterSecondSplitClosed: ((UniFile) -> Unit)? = null,
        val beforeRead: ((UniFile) -> Unit)? = null,
        val reportedLength: ((UniFile) -> Long?)? = null,
    ) {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        var ambiguousRenames = 0
        var splitFaultHits = 0
        var splitWriteCount = 0
    }

    private class FaultFile(private val delegate: UniFile, private val faults: Faults) : UniFile(delegate.parentFile) {
        private fun wrap(file: UniFile?): UniFile? = file?.let { FaultFile(it, faults) }
        override fun createFile(name: String): UniFile? = wrap(delegate.createFile(name)).also {
            if (it != null && name.startsWith(".yomitori-download-")) faults.created += name
        }
        override fun createDirectory(name: String): UniFile? = wrap(delegate.createDirectory(name))
        override fun getUri(): Uri {
            if (delegate.name == "001.png" && faults.missingSource != null) {
                return Uri.fromFile(faults.missingSource)
            }
            return delegate.uri
        }
        override fun getName(): String? = delegate.name
        override fun getType(): String? = delegate.type
        override fun getFilePath(): String? = delegate.filePath
        override fun isDirectory(): Boolean = delegate.isDirectory
        override fun isFile(): Boolean = delegate.isFile
        override fun lastModified(): Long = delegate.lastModified()
        override fun length(): Long = faults.reportedLength?.invoke(delegate) ?: delegate.length()
        override fun canRead(): Boolean = delegate.canRead()
        override fun canWrite(): Boolean = delegate.canWrite()
        override fun delete(): Boolean {
            if (faults.deleteSourceThenRefuse && delegate.name == "0001.png") {
                faults.splitFaultHits++
                check(delegate.delete())
                return false
            }
            if (faults.refuseSourceDeletion && delegate.name == "001.png") {
                faults.splitFaultHits++
                return false
            }
            faults.deleted += checkNotNull(delegate.name)
            return delegate.delete()
        }
        override fun exists(): Boolean = delegate.exists()
        override fun listFiles(): Array<UniFile>? = delegate.listFiles()?.sortedBy {
            faults.priority.indexOf(it.name).takeIf { rank -> rank >= 0 } ?: faults.priority.size
        }?.map { checkNotNull(wrap(it)) }?.toTypedArray()
        override fun listFiles(filter: FilenameFilter): Array<UniFile>? =
            delegate.listFiles(filter)?.map { checkNotNull(wrap(it)) }?.toTypedArray()
        override fun findFile(name: String): UniFile? = wrap(delegate.findFile(name))
        override fun renameTo(name: String): Boolean {
            if (faults.renameThenRefuse && delegate.name.orEmpty().startsWith(".yomitori-download-")) {
                check(delegate.renameTo(name))
                faults.ambiguousRenames++
                return false
            }
            return delegate.renameTo(name)
        }
        override fun openOutputStream(): OutputStream {
            val name = delegate.name.orEmpty()
            val encoding = name.startsWith(".yomitori-split-work-") || name.endsWith(".jpg")
            if (encoding) faults.splitWriteCount++
            val second = encoding && faults.splitWriteCount == 2
            if (second && faults.afterSecondSplitClosed != null) {
                return object : FilterOutputStream(delegate.openOutputStream()) {
                    override fun close() {
                        super.close()
                        faults.afterSecondSplitClosed.invoke(delegate)
                    }
                }
            }
            if (faults.discardSecondSplit && second) {
                faults.splitFaultHits++
                return ByteArrayOutputStream()
            }
            return delegate.openOutputStream()
        }
        override fun openOutputStream(append: Boolean): OutputStream = delegate.openOutputStream(append)
        override fun openInputStream(): InputStream {
            faults.beforeRead?.invoke(delegate)
            return delegate.openInputStream()
        }
        override fun createRandomAccessFile(mode: String): UniRandomAccessFile = delegate.createRandomAccessFile(mode)
    }

    private companion object {
        fun field(owner: Any, name: String): Any = checkNotNull(
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner),
        )
        fun downloader(fixture: DownloaderEndToEndFixture) =
            field(field(fixture, "manager"), "downloader") as Downloader
        fun singlePageDownload(fixture: DownloaderEndToEndFixture): Download {
            val source = field(field(fixture, "server"), "source") as HttpSource
            return Download(source, field(fixture, "manga") as Manga, field(fixture, "chapter") as Chapter).apply {
                pages = listOf(Page(0, "/neutral/0", "${source.baseUrl}/image/1.png"))
            }
        }
        fun uni(file: File): UniFile = checkNotNull(UniFile.fromFile(file))
        fun caseDirectory(fixture: DownloaderEndToEndFixture, name: String) =
            File(field(fixture, "root") as File, name).apply { check(mkdir()) }
        fun archiveCase(fixture: DownloaderEndToEndFixture, name: String): File = caseDirectory(fixture, name).apply {
            File(this, "Chapter_tmp").apply { check(mkdir()) }.let { source ->
                File(source, "001.png").writeBytes(encoded(Color.WHITE, 40))
            }
            File(this, "unrelated.bin").writeBytes(byteArrayOf(2, 7, 1, 8))
            File(this, ".yomitori-download-existing_tmp").writeBytes(byteArrayOf(9, 4, 2))
        }
        fun encoded(color: Int, height: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
            val bitmap = Bitmap.createBitmap(16, height, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.eraseColor(color)
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(format, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
        fun snapshot(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }.associate {
            it.relativeTo(root).invariantSeparatorsPath to MessageDigest.getInstance("SHA-256")
                .digest(it.readBytes()).joinToString("") { value -> "%02x".format(value.toInt() and 255) }
        }
        fun preferenceSnapshot(context: Context) = snapshot(File(context.applicationInfo.dataDir, "shared_prefs"))
        inline fun failure(block: () -> Unit): Exception? = try {
            block()
            null
        } catch (error: Exception) {
            error
        }
        suspend fun invokeArchive(
            fixture: DownloaderEndToEndFixture,
            manga: UniFile,
            source: UniFile,
            pageCount: Int = 1,
            afterInventory: () -> Unit = {},
        ) {
            val owner = downloader(fixture)
            val download = singlePageDownload(fixture)
            download.pages = List(pageCount) { index ->
                Page(index).apply {
                    uri = checkNotNull(source.findFile("${(index + 1).toString().padStart(3, '0')}.png")).uri
                    status = Page.State.Ready
                }
            }
            val inventory = checkNotNull(invokeSuspend(owner, "downloadInventory", download, source))
            afterInventory()
            val method = owner.javaClass.declaredMethods.single { it.name == "archiveChapter" }
                .apply { isAccessible = true }
            try {
                method.invoke(owner, manga, "Chapter.cbz", source, inventory)
            } catch (error: InvocationTargetException) {
                throw checkNotNull(error.cause)
            }
        }
        suspend fun invokeSuspend(owner: Any, name: String, vararg arguments: Any): Any? =
            suspendCoroutineUninterceptedOrReturn { continuation ->
                val method = owner.javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }
                try {
                    method.invoke(owner, *arguments, continuation)
                } catch (error: InvocationTargetException) {
                    throw checkNotNull(error.cause)
                }
            }
    }
}

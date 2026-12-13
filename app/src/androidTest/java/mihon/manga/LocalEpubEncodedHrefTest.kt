package mihon.manga

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.SqlDriver
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.L2RPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import eu.kanade.tachiyomi.util.system.getBitmapOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.archive.ArchiveFixtureMapping
import mihon.translation.OnlineReaderSettings
import mihon.translation.accessibilityRoots
import mihon.translation.emitOnlineReaderFlow
import mihon.translation.findVisibleNode
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.Constants
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * Real MainActivity manga-detail automatic cover generation and actual ReaderActivity EPUB page
 * display for a neutral synthetic EPUB whose manifest XHTML href contains %20 and whose relative
 * image href contains %20, %23 (percent-encoded #), and literal +.
 */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class LocalEpubEncodedHrefTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 120_000)
    fun localEpubDetailGeneratesCoverAndOpensEncodedPagesInReader(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false)

    @Test(timeout = 120_000)
    fun localEpubDetailUsesDeclaredCoverImageOutsideSpineAndOpensEncodedPagesInReader(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = true)

    @Test(timeout = 120_000)
    fun localEpubDetailAndReaderPreferModernSvgImageHrefOverLegacyXlinkDecoy(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false, markup = PageMarkup.INLINE_SVG)

    @Test(timeout = 120_000)
    fun localEpubUsesFirstSvgSpineDocumentForCoverAndReader(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false, markup = PageMarkup.FIRST_STANDALONE_SVG)

    @Test(timeout = 120_000)
    fun localEpubResolvesSvgUseForCoverAndBothReaderPages(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false, markup = PageMarkup.SVG_USE)

    @Test(timeout = 120_000)
    fun localEpubOpensManifestFallbackInSpineOrder(): Unit =
        runLocalEpubEncodedScenario(
            declaredCoverImage = false,
            markup = PageMarkup.FIRST_STANDALONE_SVG,
            manifestFallback = true,
        )

    @Test(timeout = 120_000)
    fun localEpubRefreshShowsPublicationDayOnExistingChapter(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false, publicationDay = LocalDate.of(2016, 2, 29))

    @Test
    fun localEpubReadsPrefixedPackageCoverMetadataAndPages(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = true, prefixedPackage = true)

    @Test(timeout = 120_000)
    fun localEpubOpensPrefixedXhtmlAndInlineSvgImagesInReadingOrder(): Unit =
        runLocalEpubEncodedScenario(declaredCoverImage = false, markup = PageMarkup.PREFIXED_XHTML)

    private enum class PageMarkup(
        val firstPageHref: String = XHTML1_MANIFEST_HREF,
        val firstPageEntry: String = XHTML1_ZIP_ENTRY,
    ) {
        XHTML,
        PREFIXED_XHTML,
        INLINE_SVG,
        FIRST_STANDALONE_SVG("text/page%201.svg", "OEBPS/text/page 1.svg"),
        SVG_USE("text/page%201.svg", "OEBPS/text/page 1.svg"),
        ;

        val firstPageIsSvg get() = firstPageEntry.endsWith(".svg")
    }

    private fun runLocalEpubEncodedScenario(
        declaredCoverImage: Boolean,
        markup: PageMarkup = PageMarkup.XHTML,
        publicationDay: LocalDate? = null,
        prefixedPackage: Boolean = false,
        manifestFallback: Boolean = false,
    ): Unit = runBlocking {
        check(context.packageName == AUDIT_PACKAGE) { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archiveReaderActivity") == "true") {
            "ARCHIVE_READER_ACTIVITY_EXPLICIT_OPT_IN_REQUIRED"
        }

        val id = UUID.randomUUID().toString()
        val title = "Local EPUB encoded $id"
        val chapterTitle = "Encoded EPUB Ch 1"
        val root = File(context.filesDir, "local-epub-encoded-$id")
        val report = JSONObject()
            .put("passed", false)
            .put("actualMainActivityMangaDetail", true)
            .put("actualReaderActivity", true)
            .put("declaredCoverImage", declaredCoverImage)
            .put("prefixedPackage", prefixedPackage)
            .put("manifestFallback", manifestFallback)
            .put("prefixedXhtml", markup == PageMarkup.PREFIXED_XHTML)
            .put("svgImagePages", markup == PageMarkup.INLINE_SVG)
            .put("firstStandaloneSvg", markup.firstPageIsSvg)
            .put("svgUse", markup == PageMarkup.SVG_USE)
            .put("firstDocumentHref", markup.firstPageHref)
            .put("imageRelativeHref", IMAGE1_RELATIVE_HREF)
            .put("firstDocumentEntry", markup.firstPageEntry)
            .put("imageZipEntry", IMAGE1_ZIP_ENTRY)
            .put("coverVerified", false)
            .put("readerPagesVerified", false)
        if (!markup.firstPageIsSvg) {
            report.put("xhtmlManifestHref", XHTML1_MANIFEST_HREF).put("xhtmlZipEntry", XHTML1_ZIP_ENTRY)
        }
        if (declaredCoverImage) {
            report.put("coverManifestHref", COVER_MANIFEST_HREF)
                .put("coverZipEntry", COVER_ZIP_ENTRY)
        }
        if (markup == PageMarkup.INLINE_SVG || markup == PageMarkup.FIRST_STANDALONE_SVG) {
            report.put("page1LegacyXlinkDecoyHref", IMAGE2_RELATIVE_HREF)
        }

        val mangas = Injekt.get<MangaRepository>()
        val chapters = Injekt.get<ChapterRepository>()
        val storage = Injekt.get<StorageManager>()
        val storageBase = StorageManager::class.java.getDeclaredField("baseDir").apply { isAccessible = true }
        val originalBase = storageBase.get(storage)
        var ownedBase: UniFile? = null
        var mangaId: Long? = null
        var settings: OnlineReaderSettings? = null
        var failure: Throwable? = null
        val cleanupFailures = mutableListOf<Throwable>()

        try {
            assertIdle()
            val sources = Injekt.get<SourceManager>()
            withTimeout(20_000) { sources.isInitialized.first { it } }
            assertTrue(sources.get(LocalSource.ID) is LocalSource)
            check(root.mkdirs())

            settings = OnlineReaderSettings(context).apply {
                configurePreferences(this)
                if (publicationDay != null) {
                    set(Injekt.get<LibraryPreferences>().autoRefreshMangaOnOpen, true)
                    val ui = Injekt.get<UiPreferences>()
                    set(ui.relativeTime, false)
                    set(ui.dateFormat, "yyyy-MM-dd")
                }
            }
            val privateBase = checkNotNull(UniFile.fromFile(root))
            instrumentation.runOnMainSync { storageBase.set(storage, privateBase) }
            ownedBase = privateBase
            assertSame(privateBase, storageBase.get(storage))

            val page1Bytes = solidPng(PAGE1_COLOR)
            val page2Bytes = solidPng(PAGE2_COLOR)
            val declaredCoverBytes = if (declaredCoverImage) {
                solidPng(COVER_COLOR).also {
                    check(!it.contentEquals(page1Bytes) && !it.contentEquals(page2Bytes))
                }
            } else {
                null
            }
            val expectedCoverBytes = declaredCoverBytes ?: page1Bytes
            val expectedCoverColor = if (declaredCoverImage) COVER_COLOR else PAGE1_COLOR
            val mangaDir = File(root, "local/$title").apply { check(mkdirs()) }
            val epubFile = File(mangaDir, "Chapter 1.epub")
            writeEncodedEpub(
                epubFile,
                id,
                chapterTitle,
                page1Bytes,
                page2Bytes,
                declaredCoverBytes,
                markup,
                publicationDay,
                prefixedPackage,
                manifestFallback,
            )
            if (publicationDay != null) {
                check(epubFile.setLastModified(1_620_000_000_000L))
                report.put("fixtureFileModifiedMillis", epubFile.lastModified())
            }
            val epubBytes = epubFile.readBytes()
            val epubMap = ArchiveFixtureMapping(epubFile)
            val coverFile = File(mangaDir, "cover.jpg")
            assertFalse(coverFile.exists())

            val manga = withContext(NonCancellable) {
                mangas.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = LocalSource.ID,
                            url = title,
                            title = title,
                            initialized = false,
                        ),
                    ),
                ).single().also { mangaId = it.id }
            }
            assertTrue(
                mangas.update(
                    MangaUpdate(
                        manga.id,
                        viewerFlags = (
                            ReadingMode.LEFT_TO_RIGHT.flagValue or ReaderOrientation.LOCKED_PORTRAIT.flagValue
                            ).toLong(),
                    ),
                ),
            )

            val existingChapter = publicationDay?.let {
                chapters.addAll(
                    listOf(
                        Chapter.create().copy(
                            mangaId = manga.id,
                            url = "$title/${epubFile.name}",
                            name = "Imported filename",
                            dateUpload = epubFile.lastModified(),
                            bookmark = true,
                        ),
                    ),
                ).single()
            }
            val detailIntent = Intent(context, MainActivity::class.java)
                .setAction(Constants.SHORTCUT_MANGA)
                .putExtra(Constants.MANGA_EXTRA, manga.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

            var coverFailure: Throwable? = null
            var readerFailure: Throwable? = null

            ActivityScenario.launch<MainActivity>(detailIntent).use {
                waitFor("local manga detail automatic refresh") {
                    val current = mangas.getMangaById(manga.id)
                    val discovered = chapters.getChapterByMangaId(manga.id)
                    current.initialized && discovered.singleOrNull()?.name == chapterTitle
                }
                val refreshed = mangas.getMangaById(manga.id)
                val discoveredChapter = chapters.getChapterByMangaId(manga.id).single()
                if (publicationDay != null) {
                    val zone = ZoneId.systemDefault()
                    report.put("zone", zone.id).put("chapterDateMillis", discoveredChapter.dateUpload)
                        .put("chapterIdPreserved", existingChapter?.id == discoveredChapter.id)
                        .put("bookmarkPreserved", discoveredChapter.bookmark)
                    assertEquals(existingChapter?.id, discoveredChapter.id)
                    assertTrue(discoveredChapter.bookmark)
                    val expected = publicationDay.atStartOfDay(zone).toInstant().toEpochMilli()
                    assertEquals(expected, discoveredChapter.dateUpload)
                }
                val observedCoverBytes = if (coverFile.isFile) coverFile.readBytes() else null
                val observedCoverPixel = if (!refreshed.thumbnailUrl.isNullOrEmpty()) {
                    val bitmapResult = runCatching { loadCoverBitmap(refreshed) }
                    val error = bitmapResult.exceptionOrNull()
                    if (error is CancellationException) throw error
                    bitmapResult.getOrNull()?.let { it.getPixel(it.width / 2, it.height / 2) }
                } else {
                    null
                }
                report.put("mangaInitialized", refreshed.initialized)
                    .put("discoveredChapterName", discoveredChapter.name)
                    .put("coverFileExists", coverFile.isFile)
                    .put("thumbnailUrlPresent", !refreshed.thumbnailUrl.isNullOrEmpty())
                    .put("coverBytesEqualFirstPage", observedCoverBytes?.contentEquals(page1Bytes) ?: JSONObject.NULL)
                    .put("coverBytesEqualSecondPage", observedCoverBytes?.contentEquals(page2Bytes) ?: JSONObject.NULL)
                    .put(
                        "coverBytesEqualExpected",
                        observedCoverBytes?.contentEquals(expectedCoverBytes) ?: JSONObject.NULL,
                    )
                    .put("coverPixelArgb", observedCoverPixel ?: JSONObject.NULL)

                coverFailure = runCatching {
                    assertEquals(chapterTitle, discoveredChapter.name)
                    assertTrue("Automatic EPUB cover file must be created", coverFile.isFile)
                    assertEquals(Uri.fromFile(coverFile).toString(), refreshed.thumbnailUrl)
                    val coverBytes = checkNotNull(observedCoverBytes)
                    val expectedLabel = if (declaredCoverImage) "declared EPUB cover-image" else "first EPUB page"
                    assertArrayEquals("Generated cover bytes must match $expectedLabel", expectedCoverBytes, coverBytes)
                    val pixel = checkNotNull(observedCoverPixel) { "Coil must load generated local EPUB cover" }
                    assertColorNear("Decoded cover pixel must match $expectedLabel", expectedCoverColor, pixel)
                    report.put("coverVerified", true)
                }.exceptionOrNull()
                if (coverFailure is CancellationException) throw coverFailure

                val monitor = instrumentation.addMonitor(ReaderActivity::class.java.name, null, false)
                var reader: ReaderActivity? = null
                try {
                    waitFor("chapter row '$chapterTitle' clicked on local manga detail") {
                        clickChapterRow(chapterTitle, publicationDay?.toString())
                    }
                    if (publicationDay != null) report.put("displayedChapterDay", publicationDay.toString())
                    reader = monitor.waitForActivityWithTimeout(15_000) as? ReaderActivity
                    report.put("readerLaunchedFromDetail", reader != null)
                    val activity = checkNotNull(reader) { "Clicking chapter row must open ReaderActivity" }
                    readerFailure = runCatching {
                        verifyReaderPages(activity, discoveredChapter.id, page1Bytes, page2Bytes, epubMap, report)
                        report.put("readerPagesVerified", true)
                    }.exceptionOrNull()
                    if (readerFailure is CancellationException) throw readerFailure
                } finally {
                    reader?.let { opened ->
                        instrumentation.runOnMainSync { if (!opened.isFinishing) opened.finish() }
                        waitFor("reader activity destroyed", timeout = 10_000) { opened.isDestroyed }
                    }
                    instrumentation.removeMonitor(monitor)
                }
            }

            waitFor("EPUB archive mapping released") { epubMap.count() == 0 }
            report.put("epubMappingReleased", true)
            assertArrayEquals("EPUB fixture bytes must remain unchanged", epubBytes, epubFile.readBytes())
            report.put("epubBytesUnchanged", true)

            coverFailure?.let { first ->
                readerFailure?.let(first::addSuppressed)
                throw first
            }
            readerFailure?.let { throw it }
            assertIdle()
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            withContext(NonCancellable) {
                suspend fun cleanup(label: String, block: suspend () -> Unit) {
                    try {
                        withTimeout(15_000) { block() }
                        report.put(label, true)
                    } catch (caught: Throwable) {
                        cleanupFailures += AssertionError(label, caught)
                        report.put(label, false)
                    }
                }
                cleanup("fixtureWorkStopped") {
                    waitFor("idle after EPUB fixture", timeout = 10_000) { TranslationBusy.active.value == 0 }
                    assertIdle()
                }
                cleanup("fixtureChaptersRemoved") {
                    mangaId?.let { id ->
                        val ids = chapters.getChapterByMangaId(id).map { it.id }
                        if (ids.isNotEmpty()) chapters.removeChaptersWithIds(ids)
                        assertTrue(chapters.getChapterByMangaId(id).isEmpty())
                    }
                }
                cleanup("fixtureMangaRemoved") {
                    mangaId?.let { id ->
                        val created = mangas.getMangaById(id)
                        assertEquals(LocalSource.ID, created.source)
                        assertEquals(title, created.url)
                        val driver = Injekt.get<SqlDriver>()
                        val removed = driver.execute(
                            null,
                            "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?",
                            3,
                        ) {
                            bindLong(0, id)
                            bindLong(1, LocalSource.ID)
                            bindString(2, title)
                        }.await()
                        assertEquals(1L, removed)
                        driver.notifyListeners("mangas", "chapters", "history")
                    }
                }
                cleanup("settingsRestoredIncludingPresence") { settings?.close() }
                cleanup("effectiveStorageRestored") {
                    ownedBase?.let { temporary ->
                        var observed: Any? = null
                        instrumentation.runOnMainSync {
                            observed = storageBase.get(storage)
                            if (observed === temporary) storageBase.set(storage, originalBase)
                        }
                        assertSame(temporary, observed)
                    }
                    assertSame(originalBase, storageBase.get(storage))
                }
                cleanup("fixtureFilesRemoved") {
                    assertEquals(context.filesDir.canonicalFile, root.canonicalFile.parentFile)
                    assertTrue(!root.exists() || root.deleteRecursively())
                    assertFalse(root.exists())
                }
                report.put("cleanupFailureCount", cleanupFailures.size)
                    .put("passed", failure == null && cleanupFailures.isEmpty())
                failure?.let { report.put("failureType", it.javaClass.simpleName) }
                emitOnlineReaderFlow("localEpubEncodedHrefEvidence", report)
            }
        }
        failure?.let { caught ->
            cleanupFailures.forEach(caught::addSuppressed)
            throw caught
        }
        if (cleanupFailures.isNotEmpty()) {
            throw AssertionError("Local EPUB encoded href cleanup failed").apply {
                cleanupFailures.forEach(::addSuppressed)
            }
        }
    }

    private suspend fun verifyReaderPages(
        activity: ReaderActivity,
        chapterId: Long,
        page1Bytes: ByteArray,
        page2Bytes: ByteArray,
        epubMap: ArchiveFixtureMapping,
        report: JSONObject,
    ) {
        var chapterError: Throwable? = null
        waitFor("EpubPageLoader displays first encoded EPUB page") {
            var ready = false
            instrumentation.runOnMainSync {
                if (activity.isFinishing || activity.isDestroyed) {
                    chapterError = IllegalStateException("ReaderActivity closed while loading EPUB chapter")
                    return@runOnMainSync
                }
                val state = activity.viewModel.state.value
                val curr = state.viewerChapters?.currChapter
                val err = curr?.state as? ReaderChapter.State.Error
                if (err != null) {
                    chapterError = err.error
                    return@runOnMainSync
                }
                val pages = curr?.pages
                if (curr?.chapter?.id == chapterId && curr.pageLoader is EpubPageLoader && pages?.size == 2 &&
                    pages.all { it.status == Page.State.Ready } && state.currentPage == 1 &&
                    visiblePagerImage(activity, pages[0]) != null
                ) {
                    ready = true
                }
            }
            chapterError != null || ready
        }
        chapterError?.let { err ->
            report.put("readerLoaderError", err.javaClass.simpleName)
            throw AssertionError("EPUB chapter failed to load in ReaderActivity", err)
        }

        instrumentation.runOnMainSync { activity.hideMenu() }
        waitFor("reader menu hidden") {
            var hidden = false
            instrumentation.runOnMainSync { hidden = !activity.viewModel.state.value.menuVisible }
            hidden
        }

        verifyDisplayedPage(activity, 0, page1Bytes, PAGE1_COLOR, epubMap, report, "page1", decoyBytes = page2Bytes)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        verifyDisplayedPage(activity, 1, page2Bytes, PAGE2_COLOR, epubMap, report, "page2")
    }

    private suspend fun verifyDisplayedPage(
        activity: ReaderActivity,
        index: Int,
        expectedBytes: ByteArray,
        expectedColor: Int,
        epubMap: ArchiveFixtureMapping,
        report: JSONObject,
        prefix: String,
        decoyBytes: ByteArray? = null,
    ) {
        var page: ReaderPage? = null
        var sampleRect: Rect? = null
        var width = 0
        var height = 0
        waitFor("encoded EPUB page ${index + 1} visible and decoded") {
            instrumentation.runOnMainSync {
                val state = activity.viewModel.state.value
                val curr = state.viewerChapters?.currChapter ?: return@runOnMainSync
                if (state.currentPage != index + 1) return@runOnMainSync
                val candidate = curr.pages?.getOrNull(index) ?: return@runOnMainSync
                val image = visiblePagerImage(activity, candidate) ?: return@runOnMainSync
                val pos = IntArray(2).also(image::getLocationInWindow)
                val cx = pos[0] + image.width / 2
                val cy = pos[1] + image.height / 2
                page = candidate
                width = image.sWidth
                height = image.sHeight
                sampleRect = Rect(cx, cy, cx + 1, cy + 1)
            }
            sampleRect != null
        }
        epubMap.requireMapped("Active EPUB reader must hold its archive mapping")
        val displayed = checkNotNull(page)
        val actualBytes = checkNotNull(displayed.displayStream)().use { it.readBytes() }
        val pixel = windowPixel(activity.window, checkNotNull(sampleRect))
        report.put("${prefix}StreamMatchesExpected", actualBytes.contentEquals(expectedBytes))
            .put("${prefix}PixelArgb", pixel)
            .put("${prefix}Dimensions", "${width}x$height")
        decoyBytes?.let { report.put("${prefix}StreamMatchesSecondPage", actualBytes.contentEquals(it)) }
        assertArrayEquals(
            "Displayed stream for page ${index + 1} must match EPUB image bytes",
            expectedBytes,
            actualBytes,
        )
        assertEquals(PAGE_WIDTH, width)
        assertEquals(PAGE_HEIGHT, height)
        assertColorNear("Rendered pixel for page ${index + 1} must match EPUB image", expectedColor, pixel)
    }

    private fun visiblePagerImage(activity: ReaderActivity, page: ReaderPage): SubsamplingScaleImageView? {
        val viewer = activity.viewModel.state.value.viewer as? L2RPagerViewer ?: return null
        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return null
        if (adapter.items.getOrNull(viewer.pager.currentItem) !== page) return null
        val holder = viewer.pager.children.filterIsInstance<PagerPageHolder>()
            .firstOrNull { it.page === page } ?: return null
        val image = holder.children.filterIsInstance<SubsamplingScaleImageView>().singleOrNull() ?: return null
        val viewport = Rect()
        val bounds = Rect()
        return image.takeIf {
            it.isReady && it.isImageLoaded && viewer.pager.getGlobalVisibleRect(viewport) &&
                it.getGlobalVisibleRect(bounds) && bounds == viewport
        }
    }

    private fun clickChapterRow(title: String, expectedDate: String?): Boolean {
        fun click(node: AccessibilityNodeInfo, parentClickable: AccessibilityNodeInfo? = null): Boolean {
            val target = node.takeIf { it.isVisibleToUser && it.isEnabled && it.isClickable } ?: parentClickable
            if (target != null && node.isVisibleToUser && node.isEnabled &&
                node.text?.toString()?.contains(title) == true
            ) {
                if (expectedDate != null) {
                    val dateNode = findVisibleNode(target) { it.text?.contains(expectedDate) == true } ?: return false
                    dateNode.recycle()
                }
                return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return (0 until node.childCount).any { idx ->
                val child = node.getChild(idx) ?: return@any false
                try {
                    click(child, target)
                } finally {
                    child.recycle()
                }
            }
        }
        val roots = accessibilityRoots(instrumentation.uiAutomation)
        return try {
            roots.any { root -> root.packageName?.toString() == context.packageName && click(root) }
        } finally {
            roots.forEach(AccessibilityNodeInfo::recycle)
        }
    }

    private suspend fun loadCoverBitmap(manga: Manga): Bitmap {
        val result = context.imageLoader.execute(
            ImageRequest.Builder(context)
                .data(manga)
                .size(Size.ORIGINAL)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build(),
        )
        assertTrue("Coil must load generated local EPUB cover", result is SuccessResult)
        return checkNotNull((result as SuccessResult).image.asDrawable(context.resources).getBitmapOrNull())
    }

    private fun configurePreferences(settings: OnlineReaderSettings) {
        val base = Injekt.get<BasePreferences>()
        val library = Injekt.get<LibraryPreferences>()
        val translation = Injekt.get<TranslationPreferences>()
        val reader = Injekt.get<ReaderPreferences>()
        val ui = Injekt.get<UiPreferences>()
        settings.set(base.shownOnboardingFlow, true)
        settings.set(base.incognitoMode, false)
        settings.set(base.downloadedOnly, false)
        settings.set(library.autoClearChapterCache, false)
        settings.set(translation.translationMasterEnabled, false)
        settings.set(translation.translationEnabled, false)
        settings.set(translation.liveTranslate, false)
        settings.set(translation.nightReadEnabled, false)
        settings.set(ui.coverBasedTheme, false)
        settings.set(reader.nightReadMode, false)
        settings.set(reader.defaultOrientationType, ReaderOrientation.LOCKED_PORTRAIT.flagValue)
        settings.set(reader.defaultReadingMode, ReadingMode.LEFT_TO_RIGHT.flagValue)
        settings.set(reader.pageTransitions, false)
        settings.set(reader.cropBorders, false)
        settings.set(reader.dualPageSplitPaged, false)
        settings.set(reader.dualPageRotateToFit, false)
        settings.set(reader.showNavigationOverlayNewUser, false)
        settings.set(reader.showNavigationOverlayOnStart, false)
    }

    private fun writeEncodedEpub(
        file: File,
        uuid: String,
        chapterTitle: String,
        page1Png: ByteArray,
        page2Png: ByteArray,
        declaredCoverPng: ByteArray?,
        markup: PageMarkup,
        publicationDay: LocalDate?,
        prefixedPackage: Boolean,
        manifestFallback: Boolean,
    ) {
        val mimetype = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        val packagePath = if (prefixedPackage) "OEBPS/publication.opf" else "OEBPS/content.opf"
        val containerXml = if (prefixedPackage) {
            """
            <c:container xmlns:c="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
              <c:rootfiles><c:rootfile full-path="$packagePath" media-type="application/oebps-package+xml"/></c:rootfiles>
            </c:container>
            """
        } else {
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
            """
        }.trimIndent().toByteArray(Charsets.UTF_8)
        val coverManifestItem = if (declaredCoverPng != null) {
            "\n                <item id=\"cover-img\" href=\"$COVER_MANIFEST_HREF\" " +
                "media-type=\"image/png\" properties=\"cover-image\"/>"
        } else {
            ""
        }
        val firstMediaType = if (markup.firstPageIsSvg) "image/svg+xml" else "application/xhtml+xml"
        val pageProperties = if (markup == PageMarkup.INLINE_SVG ||
            markup == PageMarkup.PREFIXED_XHTML || markup == PageMarkup.SVG_USE
        ) {
            " properties=\"svg\""
        } else {
            ""
        }
        val firstPageProperties = if (markup.firstPageIsSvg) "" else pageProperties
        val fallbackItems = if (manifestFallback) {
            """
            <item id="data" href="table.csv" media-type="text/csv" fallback="plain"/>
            <item id="plain" href="table.txt" media-type="text/plain" fallback="p1"/>
            """.trimIndent()
        } else {
            ""
        }
        val opfXml = if (prefixedPackage) {
            """
            <p:package xmlns:p="http://www.idpf.org/2007/opf" xmlns:book="http://purl.org/dc/elements/1.1/"
              version="3.0" unique-identifier="uid">
              <p:metadata>
                <book:identifier id="uid">urn:uuid:$uuid</book:identifier>
                <book:title>$chapterTitle</book:title><book:language>en</book:language>
                <p:meta property="dcterms:modified">2026-01-01T00:00:00Z</p:meta>
              </p:metadata>
              <p:manifest>
                <p:item id="toc" href="toc.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <p:item id="p2" href="$XHTML2_MANIFEST_HREF" media-type="application/xhtml+xml"/>
                <p:item id="front" href="$COVER_MANIFEST_HREF" media-type="image/png" properties="cover-image"/>
                <p:item id="p1" href="${markup.firstPageHref}" media-type="application/xhtml+xml"/>
                <p:item id="i1" href="$IMAGE1_MANIFEST_HREF" media-type="image/png"/>
                <p:item id="i2" href="$IMAGE2_MANIFEST_HREF" media-type="image/png"/>
              </p:manifest>
              <p:spine><p:itemref idref="p1"/><p:itemref idref="p2"/></p:spine>
            </p:package>
            """
        } else {
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:$uuid</dc:identifier>
                <dc:title>$chapterTitle</dc:title>
                <dc:language>en</dc:language>
                ${publicationDay?.let { "<dc:date>$it</dc:date>" }.orEmpty()}
                <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>
              </metadata>
              <manifest>
                <item id="toc" href="toc.xhtml" media-type="application/xhtml+xml" properties="nav"/>$coverManifestItem
                $fallbackItems
                <item id="p1" href="${markup.firstPageHref}" media-type="$firstMediaType"$firstPageProperties/>
                <item id="p2" href="$XHTML2_MANIFEST_HREF" media-type="application/xhtml+xml"$pageProperties/>
                <item id="i1" href="$IMAGE1_MANIFEST_HREF" media-type="image/png"/>
                <item id="i2" href="$IMAGE2_MANIFEST_HREF" media-type="image/png"/>
              </manifest>
              <spine>
                <itemref idref="${if (manifestFallback) "data" else "p1"}"/>
                <itemref idref="p2"/>
              </spine>
            </package>
            """
        }.trimIndent().toByteArray(Charsets.UTF_8)
        val navigation = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="en">
              <head><title>Contents</title></head>
              <body><nav epub:type="toc"><h1>Contents</h1><ol>
                <li><a href="${markup.firstPageHref}">Page 1</a></li>
                <li><a href="$XHTML2_MANIFEST_HREF">Page 2</a></li>
              </ol></nav></body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        fun pageDocument(title: String, src: String, first: Boolean = false): ByteArray {
            if (markup == PageMarkup.PREFIXED_XHTML) {
                val image = if (first) {
                    """<s:svg xmlns:s="http://www.w3.org/2000/svg" xmlns:link="http://www.w3.org/1999/xlink"
                        width="$PAGE_WIDTH" height="$PAGE_HEIGHT">
                        <s:image width="$PAGE_WIDTH" height="$PAGE_HEIGHT" link:href="$src"/></s:svg>"""
                } else {
                    """<h:img src="$src" alt="$title"/>"""
                }
                return """
                    <h:html xmlns:h="http://www.w3.org/1999/xhtml">
                      <h:head><h:title>$title</h:title></h:head>
                      <h:body><img xmlns="urn:example:metadata" src="$IMAGE2_RELATIVE_HREF"/>$image</h:body>
                    </h:html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
            }
            val standalone = first && markup.firstPageIsSvg
            val body = if (markup == PageMarkup.SVG_USE) {
                val use = if (first) """<use href="#sheet"/>""" else """<use xlink:href="#sheet"/>"""
                val unused = if (first) IMAGE2_RELATIVE_HREF else IMAGE1_RELATIVE_HREF
                """
                    <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"
                         width="$PAGE_WIDTH" height="$PAGE_HEIGHT">
                      <defs>
                        <image id="ink" width="$PAGE_WIDTH" height="$PAGE_HEIGHT" href="$src"/>
                        <image id="unused" width="$PAGE_WIDTH" height="$PAGE_HEIGHT" href="$unused"/>
                        <symbol id="sheet"><use href="#ink"/></symbol>
                      </defs>
                      $use
                    </svg>
                """.trimIndent()
            } else if (standalone || markup == PageMarkup.INLINE_SVG) {
                val legacyXlinkDecoy = if (first) IMAGE2_RELATIVE_HREF else null
                val xlinkNs = if (legacyXlinkDecoy != null) " xmlns:xlink=\"http://www.w3.org/1999/xlink\"" else ""
                val xlinkAttr = if (legacyXlinkDecoy != null) " xlink:href=\"$legacyXlinkDecoy\"" else ""
                "<svg xmlns=\"http://www.w3.org/2000/svg\"$xlinkNs width=\"$PAGE_WIDTH\" " +
                    "height=\"$PAGE_HEIGHT\" viewBox=\"0 0 $PAGE_WIDTH $PAGE_HEIGHT\">" +
                    "<image width=\"$PAGE_WIDTH\" height=\"$PAGE_HEIGHT\" href=\"$src\"$xlinkAttr/></svg>"
            } else {
                "<img src=\"$src\" alt=\"$title\"/>"
            }
            if (standalone) return body.toByteArray(Charsets.UTF_8)
            return """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><title>$title</title></head>
                  <body>$body</body>
                </html>
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }

        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                compressedSize = mimetype.size.toLong()
                crc = CRC32().apply { update(mimetype) }.value
            }
            zip.putNextEntry(mimeEntry)
            zip.write(mimetype)
            zip.closeEntry()

            val entries = buildList {
                add("META-INF/container.xml" to containerXml)
                add(packagePath to opfXml)
                if (manifestFallback) {
                    add("OEBPS/table.csv" to "one,two".toByteArray())
                    add("OEBPS/table.txt" to "one two".toByteArray())
                }
                add("OEBPS/toc.xhtml" to navigation)
                add(markup.firstPageEntry to pageDocument("Page 1", IMAGE1_RELATIVE_HREF, first = true))
                add(XHTML2_ZIP_ENTRY to pageDocument("Page 2", IMAGE2_RELATIVE_HREF))
                add(IMAGE1_ZIP_ENTRY to page1Png)
                add(IMAGE2_ZIP_ENTRY to page2Png)
                if (declaredCoverPng != null) add(COVER_ZIP_ENTRY to declaredCoverPng)
            }
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun solidPng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(PAGE_WIDTH, PAGE_HEIGHT, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun windowPixel(window: Window, region: Rect): Int {
        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val result = CompletableDeferred<Result<Int>>()
        try {
            PixelCopy.request(window, region, sample, { status ->
                result.complete(
                    runCatching {
                        try {
                            check(status == PixelCopy.SUCCESS) { "PixelCopy failed ($status)" }
                            sample.getPixel(0, 0)
                        } finally {
                            sample.recycle()
                        }
                    },
                )
            }, Handler(Looper.getMainLooper()))
        } catch (error: Throwable) {
            sample.recycle()
            throw error
        }
        return withTimeout(5_000) { result.await().getOrThrow() }
    }

    private fun assertColorNear(message: String, expected: Int, actual: Int) {
        assertTrue(
            "$message (expected=${Integer.toHexString(expected)}, actual=${Integer.toHexString(actual)})",
            Color.alpha(actual) == 255 &&
                abs(Color.red(actual) - Color.red(expected)) <= 12 &&
                abs(Color.green(actual) - Color.green(expected)) <= 12 &&
                abs(Color.blue(actual) - Color.blue(expected)) <= 12,
        )
    }

    private fun assertIdle() {
        assertTrue("Translation queue must be empty", Injekt.get<TranslationManager>().queueState.value.isEmpty())
        assertTrue("Download queue must be empty", Injekt.get<DownloadManager>().queueState.value.isEmpty())
        assertEquals("Translation work must be idle", 0, TranslationBusy.active.value)
    }

    private suspend fun waitFor(label: String, timeout: Long = 20_000, predicate: suspend () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            currentCoroutineContext().ensureActive()
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for: $label" }
            delay(50)
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val PAGE_WIDTH = 600
        const val PAGE_HEIGHT = 900
        val PAGE1_COLOR = Color.rgb(20, 180, 90)
        val PAGE2_COLOR = Color.rgb(40, 120, 220)
        val COVER_COLOR = Color.rgb(220, 90, 30)

        const val XHTML1_MANIFEST_HREF = "text/page%201.xhtml"
        const val XHTML2_MANIFEST_HREF = "text/page%202.xhtml"
        const val COVER_MANIFEST_HREF = "images/cover%200%20%230+c.png"
        const val IMAGE1_MANIFEST_HREF = "images/page%201%20%231+a.png"
        const val IMAGE2_MANIFEST_HREF = "images/page%202%20%232+b.png"
        const val IMAGE1_RELATIVE_HREF = "../$IMAGE1_MANIFEST_HREF"
        const val IMAGE2_RELATIVE_HREF = "../$IMAGE2_MANIFEST_HREF"

        const val XHTML1_ZIP_ENTRY = "OEBPS/text/page 1.xhtml"
        const val XHTML2_ZIP_ENTRY = "OEBPS/text/page 2.xhtml"
        const val COVER_ZIP_ENTRY = "OEBPS/images/cover 0 #0+c.png"
        const val IMAGE1_ZIP_ENTRY = "OEBPS/images/page 1 #1+a.png"
        const val IMAGE2_ZIP_ENTRY = "OEBPS/images/page 2 #2+b.png"
    }
}

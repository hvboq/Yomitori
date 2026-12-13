package mihon.translation

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.db.SqlDriver
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.ui.capture.CAPTURE_META_FILE
import eu.kanade.tachiyomi.ui.capture.MANGA_META_FILE
import eu.kanade.tachiyomi.ui.capture.MANGA_META_FILE_LEGACY
import eu.kanade.tachiyomi.ui.capture.readMeta
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.data.Database
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Real MainActivity manga-detail and capture UI regression driven through Android UiAutomation
 * accessibility on the real UI scheduler (no Compose test dispatcher override). Uses only a
 * UUID-owned cache storage root, neutral HTML served on device loopback, and isolated preferences.
 */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class LocalRecaptureBadgeTest {
    private lateinit var pages: OnlineReaderFixtureServer
    private val neutralPage get() = pages.baseUrl + "/book"

    private var preexistingCacheJobs = emptySet<Job>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 120_000)
    fun typingAnImportedChapterNameAppendsToItsExactFolder() = checkImportedChapterAppend(
        "typingAnImportedChapterNameAppendsToItsExactFolder",
        suffix = ".",
        selectFromList = false,
    )

    @Test(timeout = 120_000)
    fun pickingAChapterWithATrailingSpacePreservesItsFolderName() = checkImportedChapterAppend(
        "pickingAChapterWithATrailingSpacePreservesItsFolderName",
        suffix = " ",
        selectFromList = true,
    )

    @Test(timeout = 120_000)
    fun typingANewChapterNameCreatesItsFirstPageInTheNormalizedFolder() = withFixture(
        testName = "typingANewChapterNameCreatesItsFirstPageInTheNormalizedFolder",
        enqueueInSession = false,
    ) { fixture, _ ->
        val book = checkNotNull(fixture.chapterDir.parentFile)
        val fresh = File(book, "New_chapter")
        val input = "New:chapter"
        check(!fresh.exists() && !File(book, input).exists())
        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            startChapterCapture(activity, input)
            waitUntil("First page was not saved in the new chapter", 25_000) { File(fresh, "001.png").length() > 0L }
            stopCaptureAndReview("001.png")
            assertEquals(neutralPage, readMeta(checkNotNull(UniFile.fromFile(fresh)))["001"])
            assertFalse(File(book, input).exists())
            assertEquals(listOf("001.png"), fixture.pngNames())
            assertTrue(File(fixture.chapterDir, "001.png").readBytes().contentEquals(fixture.oldDisplay))
        }
    }

    private fun checkImportedChapterAppend(testName: String, suffix: String, selectFromList: Boolean) = withFixture(
        testName = testName,
        enqueueInSession = false,
    ) { fixture, _ ->
        val imported = File(fixture.chapterDir.parentFile, fixture.chapterName + suffix).apply { check(mkdir()) }
        File(imported, "001.png").writeBytes(fixture.oldSource)
        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            enterCaptureAndAppendPage(activity, imported.name, imported, fixture.chapterDir, selectFromList)
            assertEquals(listOf("001.png"), fixture.pngNames())
            assertTrue(File(fixture.chapterDir, "001.png").readBytes().contentEquals(fixture.oldDisplay))
            assertTrue(File(imported, "001.png").readBytes().contentEquals(fixture.oldSource))
            assertEquals(neutralPage, readMeta(checkNotNull(UniFile.fromFile(imported)))["002"])
        }
    }

    @Test(timeout = 120_000)
    fun continueCaptureAppendsToImportedBookWithCollidingFolderName() = withFixture(
        testName = "continueCaptureAppendsToImportedBookWithCollidingFolderName",
        enqueueInSession = false,
        importedBook = true,
    ) { fixture, _ ->
        val book = checkNotNull(fixture.chapterDir.parentFile)
        val sibling = File(book.parentFile, book.name.removeSuffix("."))
        val siblingChapter = File(sibling, fixture.chapterName).apply { check(mkdirs()) }
        val siblingPage = File(siblingChapter, "001.png").apply { writeBytes(fixture.oldSource) }
        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir, siblingChapter)
            assertEquals(listOf("001.png", "002.png"), fixture.pngNames())
            assertEquals(listOf("001.png"), siblingChapter.list()?.toList())
            assertTrue(siblingPage.readBytes().contentEquals(fixture.oldSource))
            assertEquals(neutralPage, readMeta(fixture.chapterUniDir())["002"])
            clickNode("Save reviewed chapter") { it.text?.toString() == context.stringResource(MR.strings.action_save) }
            waitUntil("The original manga detail did not reopen", 20_000) {
                hasNode { it.text?.toString() == fixture.manga.title } &&
                    hasNode { it.contentDescription?.toString() == context.stringResource(MR.strings.action_translate) }
            }
        }
    }

    @Test(timeout = 120_000)
    fun refreshDiscoversSeriesInNewArchiveAfterAnEarlierMetadataMiss() = withFixture(
        testName = "refreshDiscoversSeriesInNewArchiveAfterAnEarlierMetadataMiss",
        enqueueInSession = false,
    ) { fixture, _ ->
        val book = checkNotNull(fixture.chapterDir.parentFile)
        check(File(book, ".noxml").createNewFile())
        val rootXml = File(book, "ComicInfo.xml")
        check(!rootXml.exists())
        val series = "New local archive series"
        val title = "New local archive chapter"
        val xml = "<ComicInfo><Series>$series</Series><Title>$title</Title></ComicInfo>".toByteArray()
        val cbz = File(book, "Additional chapter.cbz")
        ZipOutputStream(cbz.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("ComicInfo.xml"))
            zip.write(xml)
            zip.closeEntry()
        }
        val originalArchive = cbz.readBytes()
        val menu = context.stringResource(MR.strings.action_menu_overflow_description)
        val refresh = context.stringResource(MR.strings.action_webview_refresh)
        fixture.launchManga().use {
            clickNode("Manga toolbar overflow") { it.contentDescription?.toString() == menu }
            clickNode("Manga overflow refresh") { it.text?.toString() == refresh }
            waitUntil("New archive chapter was not imported", 20_000) {
                runBlocking {
                    Injekt.get<ChapterRepository>().getChapterByMangaId(fixture.manga.id).any { it.name == title }
                }
            }
            check(rootXml.isFile && rootXml.readBytes().contentEquals(xml)) {
                "Chapter was imported but its series ComicInfo was not copied after an earlier metadata miss"
            }
            waitUntil("Series title did not refresh", 15_000) { hasNode { it.text?.toString() == series } }
            check(cbz.readBytes().contentEquals(originalArchive))
        }
    }

    @Test(timeout = 120_000)
    fun refreshingLocalMangaPreservesUnrelatedJson() = withFixture(
        testName = "refreshingLocalMangaPreservesUnrelatedJson",
        enqueueInSession = false,
    ) { fixture, _ ->
        val book = checkNotNull(fixture.chapterDir.parentFile)
        val bookmarks = File(book, "bookmarks.json")
        val original = """{"bookmarks":[2,7],"sort":"recent"}""".toByteArray()
        bookmarks.writeBytes(original)
        val xml = File(book, "ComicInfo.xml")
        val noXml = File(book, ".noxml")
        check(!xml.exists() && !noXml.exists())
        val menu = context.stringResource(MR.strings.action_menu_overflow_description)
        val refresh = context.stringResource(MR.strings.action_webview_refresh)

        fixture.launchManga().use {
            clickNode("Manga toolbar overflow") { it.contentDescription?.toString() == menu }
            clickNode("Manga overflow refresh") { it.text?.toString() == refresh }
            waitUntil("Local metadata scan did not finish", 15_000) {
                noXml.isFile ||
                    (xml.isFile && !bookmarks.exists())
            }
            check(bookmarks.isFile && bookmarks.readBytes().contentEquals(original)) {
                "Refreshing local manga must preserve bookmarks.json byte for byte"
            }
            check(!xml.exists() && noXml.isFile)
        }
    }

    @Test(timeout = 180_000)
    fun legacyMangaJsonOnlyRefreshStillOpensLegacyHomepageInContinueCapture() = withFixture(
        testName = "legacyMangaJsonOnlyRefreshStillOpensLegacyHomepageInContinueCapture",
        enqueueInSession = false,
    ) { fixture, evidence ->
        val legacyTitle = LEGACY_TITLE
        val legacyHomepageUrl = pages.baseUrl + "/legacy-book"
        check(legacyHomepageUrl != neutralPage)

        val bookDir = checkNotNull(fixture.chapterDir.parentFile)
        val modernMetaFile = File(bookDir, MANGA_META_FILE)
        val legacyMetaFile = File(bookDir, MANGA_META_FILE_LEGACY)
        val comicInfoFile = File(bookDir, "ComicInfo.xml")
        val noXmlFile = File(bookDir, ".noxml")
        check(modernMetaFile.delete() && !modernMetaFile.exists())
        legacyMetaFile.writeText(JSONObject().put("url", legacyHomepageUrl).toString(), Charsets.UTF_8)
        check(legacyMetaFile.isFile && !modernMetaFile.exists() && !comicInfoFile.exists() && !noXmlFile.exists())

        val overflowLabel = context.stringResource(MR.strings.action_menu_overflow_description)
        val refreshLabel = context.stringResource(MR.strings.action_webview_refresh)
        val continueCaptureLabel = context.stringResource(MR.strings.capture_continue)
        val browseLabel = context.stringResource(MR.strings.capture_browse)
        val closeLabel = context.stringResource(MR.strings.action_close)

        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }

            waitUntil("Manga detail screen did not render", 20_000) {
                hasActionableNode { it.contentDescription?.toString() == overflowLabel } &&
                    hasActionableNode { it.text?.toString() == continueCaptureLabel }
            }
            clickNode("Manga toolbar overflow") { it.contentDescription?.toString() == overflowLabel }
            clickNode("Manga overflow refresh") { it.text?.toString() == refreshLabel }
            waitUntil("Local manga refresh did not finish", 15_000) {
                !hasNode { it.text?.toString() == refreshLabel } && (
                    (comicInfoFile.isFile && comicInfoFile.length() > 0L && !legacyMetaFile.exists()) ||
                        noXmlFile.isFile ||
                        modernMetaFile.isFile
                    )
            }

            val refreshCreatedComicInfoXml = comicInfoFile.isFile
            val refreshCreatedNoXml = noXmlFile.isFile
            val legacyMetaSurvivedRefresh = legacyMetaFile.isFile
            val modernMetaAfterRefresh = modernMetaFile.isFile

            clickNode("Continue-capture action", scroll = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                it.text?.toString() == continueCaptureLabel
            }
            waitUntil("CaptureScreen did not open after Continue Capture", 20_000) {
                hasActionableNode { it.contentDescription?.toString() == browseLabel } &&
                    hasActionableNode { it.contentDescription?.toString() == closeLabel } &&
                    onMain { findWebView(activity.window.decorView) != null }
            }

            val (observedUrl, observedTitle, observedReady) = observePage(activity, legacyHomepageUrl, legacyTitle)

            val modernMetaAfterContinueCapture = modernMetaFile.isFile
            val urlMatchesLegacyHomepage = observedUrl == legacyHomepageUrl
            val titleMatchesLegacyHomepage = observedTitle == legacyTitle
            val urlWasEmptyOrBlank = observedUrl.isNullOrBlank() || observedUrl == "about:blank"
            val urlDiffersFromNeutralPage = observedUrl != neutralPage
            val engineCold = !fixture.service.warm.value && !fixture.service.loading.value

            emitOnlineReaderFlow(
                "legacyMangaMetaRefreshContinueCapture",
                evidence.put("route", "legacy_manga_json_only->manga_overflow_refresh->continue_capture->webview")
                    .put("refreshCreatedComicInfoXml", refreshCreatedComicInfoXml)
                    .put("refreshCreatedNoXml", refreshCreatedNoXml)
                    .put("legacyMetaSurvivedRefresh", legacyMetaSurvivedRefresh)
                    .put("modernMetaAfterRefresh", modernMetaAfterRefresh)
                    .put("modernMetaAfterContinueCapture", modernMetaAfterContinueCapture)
                    .put("captureScreenEntered", true)
                    .put("webViewReady", observedReady)
                    .put("urlMatchesLegacyHomepage", urlMatchesLegacyHomepage)
                    .put("titleMatchesLegacyHomepage", titleMatchesLegacyHomepage)
                    .put("urlWasEmptyOrBlank", urlWasEmptyOrBlank)
                    .put("urlDiffersFromNeutralPage", urlDiffersFromNeutralPage)
                    .put("observedLoopbackRequest", "/legacy-book" in pages.requests)
                    .put("engineRemainedCold", engineCold),
            )

            assertEquals(
                "Continue Capture WebView must load legacy homepage URL after local refresh",
                legacyHomepageUrl,
                observedUrl,
            )
            assertEquals(
                "Continue Capture WebView must load legacy homepage title after local refresh",
                legacyTitle,
                observedTitle,
            )
            assertFalse(
                "Local refresh must not consume .yakuyomi_manga.json into ComicInfo.xml",
                refreshCreatedComicInfoXml,
            )
            assertTrue(
                "Legacy manga metadata must survive local refresh",
                legacyMetaSurvivedRefresh || modernMetaAfterRefresh,
            )
            assertTrue("Continue Capture WebView must finish loading legacy homepage", observedReady)
            assertTrue("Continue Capture WebView must not load initial neutral page", urlDiffersFromNeutralPage)
            assertTrue("Native engine must remain cold", engineCold)
        }
    }

    @Test(timeout = 180_000)
    fun truncatedCaptureMetaRecoversPage001UrlOnAppendAndLoadsInRecaptureWebView() = withFixture(
        testName = "truncatedCaptureMetaRecoversPage001UrlOnAppendAndLoadsInRecaptureWebView",
        enqueueInSession = false,
    ) { fixture, evidence ->
        val recoveredTitle = RECOVERED_TITLE
        val recoveredPage001Url = pages.baseUrl + "/page-001"
        check(recoveredPage001Url != neutralPage)

        val backupJson = JSONObject().put(
            "pages",
            JSONObject().put("001", JSONObject().put("url", recoveredPage001Url)),
        ).toString()
        val backupMetaFile = File(fixture.chapterDir, "$CAPTURE_META_FILE.previous")
        val primaryMetaFile = File(fixture.chapterDir, CAPTURE_META_FILE)
        backupMetaFile.writeText(backupJson, Charsets.UTF_8)
        primaryMetaFile.writeText("""{"pages":{"001":{"url":""", Charsets.UTF_8)

        val recapturePage1 = context.stringResource(MR.strings.capture_recapture_action, 1)
        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }

            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir)
            val metaAfterAppend = readMeta(fixture.chapterUniDir())
            val backupExistsAfterAppend = backupMetaFile.exists()

            clickNode("Review page 1 recapture") { it.contentDescription?.toString() == recapturePage1 }
            waitUntil("Single-shot recapture control did not become ready", 15_000) {
                hasNode { it.text?.toString() == recapturePage1 } && webViewReady(activity)
            }

            val (observedUrl, observedTitle) = observePage(activity, recoveredPage001Url, recoveredTitle)

            val urlMatchesRecovered = observedUrl == recoveredPage001Url
            val titleMatchesRecovered = observedTitle == recoveredTitle
            val stayedOnInitialBookPage = observedUrl == neutralPage
            val metaRetainedPage001 = metaAfterAppend["001"] == recoveredPage001Url
            val metaRecordedPage002 = metaAfterAppend["002"] == neutralPage
            val engineCold = !fixture.service.warm.value && !fixture.service.loading.value

            emitOnlineReaderFlow(
                "captureMetaRecoveryRecapture",
                evidence.put("route", "truncated_meta+previous->append->review->recapture_001_webview")
                    .put("urlMatchesRecovered", urlMatchesRecovered)
                    .put("titleMatchesRecovered", titleMatchesRecovered)
                    .put("stayedOnInitialBookPage", stayedOnInitialBookPage)
                    .put("metaRetainedPage001", metaRetainedPage001)
                    .put("metaRecordedPage002", metaRecordedPage002)
                    .put("backupExistsAfterAppend", backupExistsAfterAppend)
                    .put("observedLoopbackRequest", "/page-001" in pages.requests)
                    .put("engineRemainedCold", engineCold),
            )

            assertEquals("Recapture WebView must load recovered page 001 URL", recoveredPage001Url, observedUrl)
            assertEquals("Recapture WebView must load recovered page 001 title", recoveredTitle, observedTitle)
            assertFalse("Recapture WebView must not remain on initial book URL", stayedOnInitialBookPage)
            assertEquals(
                "Append must recover page 001 URL into chapter meta",
                recoveredPage001Url,
                metaAfterAppend["001"],
            )
            assertEquals("Append must record page 002 URL as initial book page", neutralPage, metaAfterAppend["002"])
            assertFalse("Backup meta file must be retired after verified rewrite", backupExistsAfterAppend)
            assertTrue("Native engine must remain cold", engineCold)
        }
    }

    @Test(timeout = 180_000)
    fun deleteFirstPageThenSaveAndRestoreKeepsSurvivingSource() = withFixture(
        testName = "deleteFirstPageThenSaveAndRestoreKeepsSurvivingSource",
        enqueueInSession = false,
    ) { fixture, evidence ->
        val survivingSource = failureEncoded(Color.YELLOW)
        check(!survivingSource.contentEquals(fixture.oldSource))
        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir)
            File(fixture.materialsDir, OriginalMaterial.exactName("002.png")).writeBytes(survivingSource)
            File(fixture.chapterDir, CompletionManifestCodec.PRIMARY)
                .writeBytes(CompletionManifestCodec.encode(setOf("001.png", "002.png")))
            clickNode("Select first page") { it.contentDescription?.toString() == "001.png" }
            val delete = context.stringResource(MR.strings.capture_review_delete_selected, 1)
            clickNode("Delete selected page") { it.text?.toString() == delete }
            clickNode("Confirm delete") { it.text?.toString() == context.stringResource(MR.strings.action_ok) }
            waitUntil("The first page was not removed") {
                !File(fixture.chapterDir, "001.png").exists() &&
                    !hasNode { it.contentDescription?.toString() == "001.png" }
            }
            clickNode("Save remaining chapter") {
                it.text?.toString() == context.stringResource(MR.strings.action_save)
            }
            waitUntil("Chapter list did not reopen", 20_000) {
                hasNode { it.contentDescription?.toString() == context.stringResource(MR.strings.action_translate) }
            }
            val remaining = File(fixture.chapterDir, fixture.pngNames().single())
            val restored = runBlocking {
                PageTranslator(context).reRenderChapter(fixture.chapterUniDir(), PageTranslator.ORIGINAL_METHOD)
            }
            val bytes = remaining.readBytes()
            val correct = bytes.contentEquals(survivingSource)
            val deleted = bytes.contentEquals(fixture.oldSource)
            emitOnlineReaderFlow(
                "captureReviewDeleteRestore",
                evidence.put("remainingPages", 1).put("restored", restored)
                    .put("survivingSourceRestored", correct).put("deletedSourceRestored", deleted),
            )
            assertEquals(1, restored)
            assertTrue("Restore must use the surviving page's source", correct)
            assertFalse("The deleted page must not replace the surviving page", deleted)
        }
    }

    @Test(timeout = 180_000)
    fun insertBeforeTranslatedPagePreservesOrderMarkerAndRestore() = withFixture(
        testName = "insertBeforeTranslatedPagePreservesOrderMarkerAndRestore",
        enqueueInSession = false,
    ) { fixture, evidence ->
        val reviewTitle = context.stringResource(MR.strings.capture_review_title)
        val insertBeforeLabel = context.stringResource(MR.strings.capture_insert_before)
        val insertPage1 = context.stringResource(MR.strings.capture_insert_action, 1)

        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }

            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir)
            val appendedBytes = File(fixture.chapterDir, "002.png").readBytes()
            longClickNode("Long press translated page 001.png") { it.contentDescription?.toString() == "001.png" }
            clickNode("Insert before page 1") { it.text?.toString() == insertBeforeLabel }
            waitUntil("Single-shot insert control did not become ready", 15_000) {
                hasNode { it.text?.toString() == insertPage1 } && webViewReady(activity)
            }
            clickNode("Single-shot insert action") { it.text?.toString() == insertPage1 }

            var insertedName: String? = null
            waitUntil("Inserted page did not persist and return to Review", 25_000) {
                val candidate = fixture.allPngNames()
                    .filter { it != "001.png" && it != "002.png" }
                    .singleOrNull()
                val ready = candidate != null && File(fixture.chapterDir, candidate).length() > 0L &&
                    hasNode { it.text?.toString() == reviewTitle } &&
                    hasNode { it.contentDescription?.toString() == candidate } &&
                    hasNode { it.contentDescription?.toString() == "001.png" } &&
                    hasNode { it.contentDescription?.toString() == "002.png" }
                if (ready) insertedName = candidate
                ready
            }
            val newPageName = checkNotNull(insertedName)
            val insertedBytes = File(fixture.chapterDir, newPageName).readBytes()
            val chapterUni = fixture.chapterUniDir()
            val translator = PageTranslator(context)

            val readerBeforeRestore = runBlocking { DirectoryPageLoader(chapterUni).getPages() }
            val readerNames = readerBeforeRestore.map { page ->
                requireNotNull(UniFile.fromUri(context, requireNotNull(page.uri))).name
            }
            val readerBytesBefore = readerBeforeRestore.map { page ->
                requireNotNull(page.stream).invoke().use { it.readBytes() }
            }
            val page1MarkedBefore = translator.isPageTranslated(chapterUni, "001.png")
            val newPageMarkedBefore = translator.isPageTranslated(chapterUni, newPageName)
            val page2MarkedBefore = translator.isPageTranslated(chapterUni, "002.png")
            val chapterDoneBefore = translator.isChapterTranslated(chapterUni)

            val restored = runBlocking { translator.reRenderChapter(chapterUni, PageTranslator.ORIGINAL_METHOD) }
            val readerAfterRestore = runBlocking { DirectoryPageLoader(chapterUni).getPages() }
            val readerBytesAfter = readerAfterRestore.map { page ->
                requireNotNull(page.stream).invoke().use { it.readBytes() }
            }
            val page1RestoredToOldSource = File(fixture.chapterDir, "001.png").readBytes()
                .contentEquals(fixture.oldSource)
            val insertedPreservedAfterRestore = File(fixture.chapterDir, newPageName).readBytes()
                .contentEquals(insertedBytes)
            val page1MarkedAfter = translator.isPageTranslated(chapterUni, "001.png")
            val newPageMarkedAfter = translator.isPageTranslated(chapterUni, newPageName)

            emitOnlineReaderFlow(
                "captureReviewInsertBefore",
                evidence.put("insertedPageName", newPageName)
                    .put("readerOrder", JSONArray(readerNames))
                    .put("page1MarkedBefore", page1MarkedBefore)
                    .put("newPageMarkedBefore", newPageMarkedBefore)
                    .put("restoredCount", restored)
                    .put("page1RestoredToOldSource", page1RestoredToOldSource)
                    .put("insertedPreservedAfterRestore", insertedPreservedAfterRestore),
            )

            assertEquals(
                "Reader order must place inserted page before 001.png and 002.png",
                listOf(newPageName, "001.png", "002.png"),
                readerNames,
            )
            assertTrue(
                "Reader index 0 must deliver newly captured bytes",
                readerBytesBefore[0].contentEquals(insertedBytes),
            )
            assertTrue(
                "Reader index 1 must keep old translated display",
                readerBytesBefore[1].contentEquals(fixture.oldDisplay),
            )
            assertTrue(
                "Reader index 2 must keep appended page bytes",
                readerBytesBefore[2].contentEquals(appendedBytes),
            )
            assertFalse("Inserted page must differ from old display", insertedBytes.contentEquals(fixture.oldDisplay))
            assertFalse("Inserted page must differ from old original", insertedBytes.contentEquals(fixture.oldSource))
            assertTrue("Translated 001.png must retain its marker", page1MarkedBefore)
            assertFalse("Inserted page must not inherit translation marker", newPageMarkedBefore)
            assertFalse("Appended page must not be marked translated", page2MarkedBefore)
            assertFalse("Chapter with new untranslated pages must not be complete", chapterDoneBefore)
            assertEquals("Restore must touch only translated page 001.png", 1, restored)
            assertTrue("Restore must write 001.orig.png bytes back to 001.png", page1RestoredToOldSource)
            assertTrue("Restore must leave inserted page untouched", insertedPreservedAfterRestore)
            assertTrue(
                "Reader index 0 after restore must stay inserted page",
                readerBytesAfter[0].contentEquals(insertedBytes),
            )
            assertTrue(
                "Reader index 1 after restore must be old original",
                readerBytesAfter[1].contentEquals(fixture.oldSource),
            )
            assertTrue(
                "Reader index 2 after restore must stay appended page",
                readerBytesAfter[2].contentEquals(appendedBytes),
            )
            assertTrue("Translated 001.png marker must remain on 001.png after restore", page1MarkedAfter)
            assertFalse("Inserted page must remain unmarked after restore", newPageMarkedAfter)
        }
    }

    @Test(timeout = 180_000)
    fun enqueuedLocalChapterCaptureAppendInvalidatesBadgeAndSessionIds(): Unit = withFixture(
        testName = "enqueuedLocalChapterCaptureAppendInvalidatesBadgeAndSessionIds",
        enqueueInSession = true,
    ) { fixture, evidence ->
        val translatedLabel = context.stringResource(MR.strings.action_filter_translated)
        val notTranslatedLabel = context.stringResource(MR.strings.translation_status_not_translated)
        val saveLabel = context.stringResource(MR.strings.action_save)
        val reviewTitle = context.stringResource(MR.strings.capture_review_title)
        val translateLabel = context.stringResource(MR.strings.action_translate)

        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }

            val beforeBadge = observeChapterBadge(expectedState = translatedLabel, timeoutMs = 15_000)
            val cacheCountBefore = readLibraryCacheCount(fixture.cache, fixture.manga)
            val cacheChangesBefore = fixture.cache.changes.value
            evidence.put("beforeBadgeState", beforeBadge ?: JSONObject.NULL)
                .put("libraryCacheCountBefore", cacheCountBefore)
                .put("libraryCacheChangesBefore", cacheChangesBefore)
            assertEquals("Seeded completed local chapter must show translated badge", translatedLabel, beforeBadge)

            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir)
            clickNode("Capture review Save") { it.text?.toString() == saveLabel }
            waitUntil("Reopened MangaScreen did not appear after Review Save", 20_000) {
                !hasNode { it.text?.toString() == reviewTitle } &&
                    hasNode { it.contentDescription?.toString() == translateLabel }
            }

            val afterBadge = observeChapterBadge(expectedState = notTranslatedLabel, timeoutMs = 4_000)
            val cacheCountAfter = readLibraryCacheCount(fixture.cache, fixture.manga)
            val cacheChangesAfter = fixture.cache.changes.value
            val pageFiles = fixture.pngNames()
            val diskInfo = fixture.manager.chapterDiskInfo(fixture.manga, fixture.chapter)
            val translatorDone = PageTranslator(context).isChapterTranslated(fixture.chapterUniDir())
            val inTranslatedIdsAfter = fixture.chapter.id in fixture.manager.translatedIds.value
            val engineCold = !fixture.service.warm.value && !fixture.service.loading.value

            recordEvidence(
                evidence = evidence,
                route = "capture_continue->continuous_append->review_save",
                pageFiles = pageFiles,
                diskTranslatedAfter = diskInfo.translated,
                inTranslatedIdsAfter = inTranslatedIdsAfter,
                afterBadge = afterBadge,
                notTranslatedLabel = notTranslatedLabel,
                translatedLabel = translatedLabel,
                engineCold = engineCold,
                cacheCountAfter = cacheCountAfter,
                cacheChangesAfter = cacheChangesAfter,
            ).put("translatorChapterDoneAfter", translatorDone)
            emitOnlineReaderFlow("localRecaptureBadge", evidence)

            assertEquals(
                "Appended offline capture must exist alongside page 001",
                listOf("001.png", "002.png"),
                pageFiles,
            )
            assertFalse("Disk completion must become false after appending a page", diskInfo.translated)
            assertFalse("PageTranslator disk check must reflect incomplete chapter", translatorDone)
            assertTrue("Native engine must remain cold", engineCold)
            assertFalse("Session translatedIds must forget the mutated local chapter", inTranslatedIdsAfter)
            assertEquals("Reopened MangaScreen badge must reflect incomplete", notTranslatedLabel, afterBadge)
            assertEquals(
                "Library TranslationCache must count completed local chapter before capture",
                1,
                cacheCountBefore,
            )
            assertEquals(
                "Library TranslationCache must drop to 0 after capture without manual invalidation",
                0,
                cacheCountAfter,
            )
        }
    }

    @Test(timeout = 180_000)
    fun previousSessionDiskOnlyRecapturePopUpdatesLiveBackstackBadge(): Unit = withFixture(
        testName = "previousSessionDiskOnlyRecapturePopUpdatesLiveBackstackBadge",
        enqueueInSession = false,
    ) { fixture, evidence ->
        val translatedLabel = context.stringResource(MR.strings.action_filter_translated)
        val notTranslatedLabel = context.stringResource(MR.strings.translation_status_not_translated)
        val reviewTitle = context.stringResource(MR.strings.capture_review_title)
        val recapturePage1 = context.stringResource(MR.strings.capture_recapture_action, 1)
        val discardLabel = context.stringResource(MR.strings.capture_review_discard)
        val okLabel = context.stringResource(MR.strings.action_ok)
        val browseLabel = context.stringResource(MR.strings.capture_browse)
        val closeLabel = context.stringResource(MR.strings.action_close)
        val translateLabel = context.stringResource(MR.strings.action_translate)

        fixture.launchManga().use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }

            val beforeBadge = observeChapterBadge(expectedState = translatedLabel, timeoutMs = 15_000)
            val cacheCountBefore = readLibraryCacheCount(fixture.cache, fixture.manga)
            val cacheChangesBefore = fixture.cache.changes.value
            evidence.put("beforeBadgeState", beforeBadge ?: JSONObject.NULL)
                .put("libraryCacheCountBefore", cacheCountBefore)
                .put("libraryCacheChangesBefore", cacheChangesBefore)
            assertEquals("Previous-session disk-only chapter must show translated badge", translatedLabel, beforeBadge)

            enterCaptureAndAppendPage(activity, fixture.chapterName, fixture.chapterDir)
            clickNode("Review page 1 recapture") { it.contentDescription?.toString() == recapturePage1 }
            waitUntil("Single-shot recapture control did not become ready", 15_000) {
                hasNode { it.text?.toString() == recapturePage1 } && webViewReady(activity)
            }
            clickNode("Single-shot recapture action") { it.text?.toString() == recapturePage1 }
            waitUntil("Recapture did not replace 001.png and return to Review", 25_000) {
                val page1 = File(fixture.chapterDir, "001.png")
                page1.isFile && failureSha(page1.readBytes()) != fixture.oldDisplaySha &&
                    hasNode { it.text?.toString() == reviewTitle }
            }

            // Discard temporary appended 002.png so only recaptured 001.png remains, then pop back
            // to the original live MangaScreen instance on the backstack.
            clickNode("Review discard session") { it.text?.toString() == discardLabel }
            clickNode("Discard confirmation OK") { it.text?.toString() == okLabel }
            waitUntil("Discarding session page did not return to capture toolbar", 15_000) {
                !File(fixture.chapterDir, "002.png").exists() &&
                    !hasNode { it.text?.toString() == reviewTitle } &&
                    hasNode { it.contentDescription?.toString() == browseLabel }
            }
            clickNode("Capture close (pop)") { it.contentDescription?.toString() == closeLabel }
            waitUntil("Live backstack MangaScreen did not reappear after pop", 20_000) {
                !hasNode { it.contentDescription?.toString() == browseLabel } &&
                    hasNode { it.contentDescription?.toString() == translateLabel }
            }

            val afterBadge = observeChapterBadge(expectedState = notTranslatedLabel, timeoutMs = 4_000)
            val cacheCountAfter = readLibraryCacheCount(fixture.cache, fixture.manga)
            val cacheChangesAfter = fixture.cache.changes.value
            val pageFiles = fixture.pngNames()
            val recapturedChanged = failureSha(File(fixture.chapterDir, "001.png").readBytes()) != fixture.oldDisplaySha
            val historyFiles = fixture.materialsDir.walkTopDown()
                .filter { it.isFile && it.name != "001.orig.png" }
                .toList()
            val retainedPreviousDisplay = historyFiles.any { it.readBytes().contentEquals(fixture.oldDisplay) }
            val retainedPreviousOriginal = historyFiles.any { it.readBytes().contentEquals(fixture.oldSource) }
            val diskInfo = fixture.manager.chapterDiskInfo(fixture.manga, fixture.chapter)
            val translatorPageDone = PageTranslator(context).isPageTranslated(fixture.chapterUniDir(), "001.png")
            val inTranslatedIdsAfter = fixture.chapter.id in fixture.manager.translatedIds.value
            val engineCold = !fixture.service.warm.value && !fixture.service.loading.value

            recordEvidence(
                evidence = evidence,
                route = "capture_continue->review_recapture_001->discard_002->pop_live_manga",
                pageFiles = pageFiles,
                diskTranslatedAfter = diskInfo.translated,
                inTranslatedIdsAfter = inTranslatedIdsAfter,
                afterBadge = afterBadge,
                notTranslatedLabel = notTranslatedLabel,
                translatedLabel = translatedLabel,
                engineCold = engineCold,
                cacheCountAfter = cacheCountAfter,
                cacheChangesAfter = cacheChangesAfter,
            )
                .put("previousSessionDiskOnlyControl", true)
                .put("recapturedPage001Changed", recapturedChanged)
                .put("retainedPreviousDisplayInHistory", retainedPreviousDisplay)
                .put("retainedPreviousOriginalInHistory", retainedPreviousOriginal)
                .put("translatorPage001DoneAfter", translatorPageDone)
            emitOnlineReaderFlow("localRecaptureBadge", evidence)

            assertEquals(
                "Only recaptured page 001 must remain after discarding session page",
                listOf("001.png"),
                pageFiles,
            )
            assertTrue("Recapture must update 001.png bytes", recapturedChanged)
            assertTrue("Recapture must retain previous display in .yakuyomi history", retainedPreviousDisplay)
            assertTrue("Recapture must retain previous original in .yakuyomi history", retainedPreviousOriginal)
            assertFalse("Disk completion must become false after recapturing page 001", diskInfo.translated)
            assertFalse("Recaptured page 001 must no longer be marked translated", translatorPageDone)
            assertFalse("Previous-session chapter must not enter session translatedIds", inTranslatedIdsAfter)
            assertTrue("Native engine must remain cold", engineCold)
            assertEquals(
                "Live backstack MangaScreen badge must update to incomplete on pop",
                notTranslatedLabel,
                afterBadge,
            )
            assertEquals(
                "Library TranslationCache must count completed local chapter before recapture",
                1,
                cacheCountBefore,
            )
            assertEquals(
                "Library TranslationCache must drop to 0 after recapture without manual invalidation",
                0,
                cacheCountAfter,
            )
        }
    }

    private fun recordEvidence(
        evidence: JSONObject,
        route: String,
        pageFiles: List<String>,
        diskTranslatedAfter: Boolean,
        inTranslatedIdsAfter: Boolean,
        afterBadge: String?,
        notTranslatedLabel: String,
        translatedLabel: String,
        engineCold: Boolean,
        cacheCountAfter: Int,
        cacheChangesAfter: Int,
    ): JSONObject = evidence
        .put("route", route)
        .put("pageFilesAfter", JSONArray(pageFiles))
        .put("diskTranslatedAfter", diskTranslatedAfter)
        .put("inTranslatedIdsAfter", inTranslatedIdsAfter)
        .put("afterBadgeState", afterBadge ?: JSONObject.NULL)
        .put("afterBadgeMatchesNotTranslated", afterBadge == notTranslatedLabel)
        .put("afterBadgeStillTranslated", afterBadge == translatedLabel)
        .put("libraryCacheCountAfter", cacheCountAfter)
        .put("libraryCacheChangesAfter", cacheChangesAfter)
        .put("engineRemainedCold", engineCold)

    private fun readLibraryCacheCount(cache: TranslationCache, manga: Manga): Int = runBlocking {
        cache.getTranslatedCount(manga)
        awaitCacheScopeChildren(cache)
        cache.getTranslatedCount(manga)
    }

    private suspend fun awaitCacheScopeChildren(cache: TranslationCache) {
        withTimeout(10_000) {
            cacheJobs(cache).filterNot { it in preexistingCacheJobs }.forEach { it.join() }
        }
    }

    private fun cacheJobs(cache: TranslationCache): List<Job> {
        val scope = failureField(cache, "scope").get(cache) as CoroutineScope
        return requireNotNull(scope.coroutineContext[Job]).children.toList()
    }

    private fun enterCaptureAndAppendPage(
        activity: MainActivity,
        chapterName: String,
        chapterDir: File,
        siblingChapter: File? = null,
        selectFromList: Boolean = false,
    ) {
        startChapterCapture(activity, chapterName, selectFromList)
        waitUntil("Offline synthetic page 002.png was not persisted", 25_000) {
            check(siblingChapter == null || !File(siblingChapter, "002.png").exists()) {
                "Continue capture appended page 002 to a different chapter directory"
            }
            File(chapterDir, "002.png").let { it.isFile && it.length() > 0L }
        }
        stopCaptureAndReview("001.png", "002.png")
    }

    private fun startChapterCapture(activity: MainActivity, chapterName: String, selectFromList: Boolean = false) {
        val continueCaptureLabel = context.stringResource(MR.strings.capture_continue)
        val newChapterLabel = context.stringResource(MR.strings.capture_new_chapter)
        val chapterNameField = context.stringResource(MR.strings.capture_chapter_name)
        val okLabel = context.stringResource(MR.strings.action_ok)
        val startLabel = context.stringResource(MR.strings.capture_continuous_start)

        clickNode("Continue-capture action", scroll = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            it.text?.toString() == continueCaptureLabel
        }
        waitUntil("Neutral offline WebView did not finish layout in CaptureScreen", 20_000) {
            webViewReady(activity) && hasActionableNode { it.contentDescription?.toString() == newChapterLabel }
        }
        clickNode("Capture chapter button") { it.contentDescription?.toString() == newChapterLabel }
        waitUntil("Chapter name panel did not open", 10_000) {
            hasNode {
                it.text?.toString() == chapterNameField ||
                    it.hintText?.toString() == chapterNameField ||
                    it.contentDescription?.toString() == chapterNameField
            } && hasNode { it.isEditable && it.isEnabled }
        }
        if (selectFromList) {
            clickNode("Choose existing chapter") { it.text?.toString() == chapterName }
        } else {
            setEditableText(chapterName)
        }
        clickNode("Chapter name OK") { it.text?.toString() == okLabel }
        clickNode("Continuous capture Start") { it.contentDescription?.toString() == startLabel }
    }

    private fun stopCaptureAndReview(vararg pages: String) {
        val stopLabel = context.stringResource(MR.strings.capture_continuous_stop)
        val reviewTitle = context.stringResource(MR.strings.capture_review_title)
        clickNode("Continuous capture Stop") { it.contentDescription?.toString() == stopLabel }
        waitUntil("Capture review did not load the expected pages", 15_000) {
            hasNode { it.text?.toString() == reviewTitle } &&
                pages.all { page -> hasNode { it.contentDescription?.toString() == page } }
        }
    }

    private fun observeChapterBadge(expectedState: String? = null, timeoutMs: Long = 10_000): String? {
        val translateLabel = context.stringResource(MR.strings.action_translate)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var nextScroll = 0L
        var lastState: String? = null
        while (true) {
            val found = findNode { it.contentDescription?.toString() == translateLabel }
            if (found != null) {
                val button = clickableAncestor(found)
                try {
                    if (button != null) {
                        lastState = button.stateDescription?.toString()
                        if (expectedState == null || lastState == expectedState) return lastState
                    }
                } finally {
                    button?.recycle()
                }
            } else if (SystemClock.elapsedRealtime() >= nextScroll) {
                performScroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                nextScroll = SystemClock.elapsedRealtime() + 700
            }
            if (SystemClock.elapsedRealtime() >= deadline) return lastState
            SystemClock.sleep(100)
        }
    }

    private fun clickNode(
        description: String,
        timeoutMs: Long = 15_000,
        scroll: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var nextScroll = 0L
        while (true) {
            val found = findNode(predicate)
            if (found != null) {
                val button = clickableAncestor(found)
                try {
                    if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                } finally {
                    button?.recycle()
                }
            } else if (scroll != 0 && SystemClock.elapsedRealtime() >= nextScroll) {
                performScroll(scroll)
                nextScroll = SystemClock.elapsedRealtime() + 700
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Accessibility control not clickable: $description" }
            SystemClock.sleep(100)
        }
    }

    private fun longClickNode(
        description: String,
        timeoutMs: Long = 15_000,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val found = findNode(predicate)
            if (found != null) {
                val target = longClickableAncestor(found)
                try {
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return
                } finally {
                    target?.recycle()
                }
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Accessibility control not long-clickable: $description" }
            SystemClock.sleep(100)
        }
    }

    private fun setEditableText(text: String, timeoutMs: Long = 10_000) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        while (true) {
            val editable = findNode { it.isEditable && it.isEnabled }
            if (editable != null) {
                try {
                    editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    if (editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return
                } finally {
                    editable.recycle()
                }
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Editable chapter input did not accept text" }
            SystemClock.sleep(100)
        }
    }

    private fun hasActionableNode(predicate: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val found = findNode(predicate) ?: return false
        val button = clickableAncestor(found)
        return try {
            button != null
        } finally {
            button?.recycle()
        }
    }

    private fun hasNode(predicate: (AccessibilityNodeInfo) -> Boolean): Boolean =
        findNode(predicate)?.also { it.recycle() } != null

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val roots = accessibilityRoots(instrumentation.uiAutomation)
        try {
            for (root in roots) {
                if (root.packageName?.toString() != context.packageName) continue
                findVisibleNode(root, predicate)?.let { return it }
            }
            return null
        } finally {
            roots.forEach(AccessibilityNodeInfo::recycle)
        }
    }

    private fun clickableAncestor(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = start
        while (current != null) {
            if (current.isClickable) {
                if (current.isEnabled && current.isVisibleToUser) return current
                current.recycle()
                return null
            }
            val parent = current.parent
            current.recycle()
            current = parent
        }
        return null
    }

    private fun longClickableAncestor(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = start
        while (current != null) {
            if (current.isLongClickable) {
                if (current.isEnabled && current.isVisibleToUser) return current
                current.recycle()
                return null
            }
            val parent = current.parent
            current.recycle()
            current = parent
        }
        return null
    }

    private fun performScroll(action: Int) {
        val scrollable = findNode { it.isScrollable && it.isEnabled } ?: return
        try {
            scrollable.performAction(action)
        } finally {
            scrollable.recycle()
        }
    }

    private fun webViewReady(activity: MainActivity): Boolean = onMain {
        findWebView(activity.window.decorView)?.hasLoadedPage() == true
    }

    private fun WebView.hasLoadedPage(): Boolean =
        width > 0 && height > 0 && progress == 100 && contentHeight * scale > height + 10

    private fun observePage(activity: MainActivity, url: String, title: String): Triple<String?, String?, Boolean> {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (true) {
            val observed = onMain {
                val view = findWebView(activity.window.decorView)
                Triple(view?.url, view?.title, view?.hasLoadedPage() == true)
            }
            if (observed == Triple(url, title, true) || SystemClock.elapsedRealtime() >= deadline) return observed
            SystemClock.sleep(100)
        }
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findWebView(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun waitUntil(message: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { message }
            SystemClock.sleep(100)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private inner class Fixture(
        val chapterName: String,
        val chapterDir: File,
        val materialsDir: File,
        val oldSource: ByteArray,
        val oldDisplay: ByteArray,
        val oldDisplaySha: String,
        val manga: Manga,
        val chapter: Chapter,
        val manager: TranslationManager,
        val cache: TranslationCache,
        val service: TranslationEngineService,
    ) {
        fun chapterUniDir(): UniFile = checkNotNull(UniFile.fromFile(chapterDir))

        fun pngNames(): List<String> = chapterDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(Regex("[0-9]{3}\\.png")) }
            .map { it.name }
            .sorted()

        fun allPngNames(): List<String> = chapterDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".png", ignoreCase = true) }
            .map { it.name }
            .sorted()

        fun launchManga(): ActivityScenario<MainActivity> {
            val intent = Intent(context, MainActivity::class.java)
                .setAction(Constants.SHORTCUT_MANGA)
                .putExtra(Constants.MANGA_EXTRA, manga.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            return ActivityScenario.launch(intent)
        }
    }

    private fun withFixture(
        testName: String,
        enqueueInSession: Boolean,
        importedBook: Boolean = false,
        block: (Fixture, JSONObject) -> Unit,
    ) {
        val arguments = InstrumentationRegistry.getArguments()
        check(context.packageName == AUDIT_PACKAGE) { "ISOLATED_AUDIT_REQUIRED" }
        check(arguments.getString("localRecaptureStateAudit") == "true") { "EXPLICIT_OPT_IN_REQUIRED" }
        val suppliedRunId = arguments.getString("localRecaptureStateRunId")
        val runId = if (suppliedRunId.isNullOrBlank()) {
            UUID.randomUUID().toString()
        } else {
            check(
                suppliedRunId.matches(Regex(UUID_PATTERN)) &&
                    UUID.fromString(suppliedRunId).toString() == suppliedRunId,
            ) { "CANONICAL_RUN_UUID_REQUIRED" }
            suppliedRunId
        }

        val uuid = UUID.randomUUID()
        val prefix = "local-recapture-badge-$uuid"
        val manager = Injekt.get<TranslationManager>()
        val cache = Injekt.get<TranslationCache>()
        // The singleton observes preference and storage changes for the lifetime of the process.
        preexistingCacheJobs = cacheJobs(cache).toSet()
        val downloads = Injekt.get<DownloadManager>()
        val service = Injekt.get<TranslationEngineService>()
        val storageManager = Injekt.get<StorageManager>()
        val storagePreferences = Injekt.get<StoragePreferences>()
        val translationPreferences = Injekt.get<TranslationPreferences>()
        val basePreferences = Injekt.get<BasePreferences>()
        val libraryPreferences = Injekt.get<LibraryPreferences>()
        val uiPreferences = Injekt.get<UiPreferences>()
        val notifications = context.getSystemService(NotificationManager::class.java)
        val work = WorkManager.getInstance(context)
        val automation = instrumentation.uiAutomation
        val previousFlags = automation.serviceInfo.flags

        val settings = OnlineReaderSettings(context)
        val privatePreferences = ConcurrentHashMap.newKeySet<String>()
        var root: File? = null
        var originalStore: Any? = null
        var unpausedTranslate = false
        var originalBaseDirUri: Uri? = null
        var beforeWork: Map<String, Set<UUID>>? = null
        var beforeNotifications: Set<Pair<String?, Int>>? = null
        var beforeMangas: List<tachiyomi.data.Mangas>? = null
        var ownedManga: Manga? = null
        var ownedChapter: Chapter? = null
        var failure: Throwable? = null
        var cleanupPassed = false

        val evidence = JSONObject()
            .put("runId", runId)
            .put("sessionUuid", uuid.toString())
            .put("test", testName)
            .put("locale", context.resources.configuration.locales[0].toLanguageTag())
            .put("enqueuedInSessionBefore", enqueueInSession)

        pages = OnlineReaderFixtureServer(
            emptyList(),
            htmlPages = mapOf(
                "/book" to NEUTRAL_HTML,
                "/legacy-book" to titledHtml(LEGACY_TITLE),
                "/page-001" to titledHtml(RECOVERED_TITLE),
            ),
        )
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            val fixture = runBlocking {
                withTimeout(10_000) { manager.ensureRestored() }
                // Wait boundedly for any prior owned work from an earlier method without disturbing unrelated work.
                if (ownedWorkIds.isNotEmpty()) {
                    failureAwait {
                        FAILURE_TAGS.all { tag ->
                            work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                                .filter { it.id in ownedWorkIds }
                                .all { it.state.isFinished }
                        }
                    }
                }
                check(manager.queueState.value.isEmpty()) { "EXISTING_TRANSLATION_QUEUE_MUST_BE_IDLE" }
                check(downloads.queueState.value.isEmpty() && !downloads.isRunning) {
                    "EXISTING_DOWNLOADS_MUST_BE_IDLE"
                }
                check(TranslationBusy.active.value == 0) { "EXISTING_TRANSLATION_MUST_BE_IDLE" }
                check(!service.warm.value && !service.loading.value) { "NATIVE_ENGINE_MUST_START_COLD" }
                awaitBackground()

                beforeWork = FAILURE_TAGS.associateWith { tag ->
                    work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS).also { rows ->
                        check(rows.all { it.state.isFinished }) { "EXISTING_TRANSLATION_WORK_MUST_BE_FINISHED" }
                    }.mapTo(HashSet()) { it.id }
                }
                beforeNotifications = notifications.activeNotifications.map { it.tag to it.id }.toSet()
                originalBaseDirUri = (failureField(storageManager, "baseDir").get(storageManager) as? UniFile)?.uri
                beforeMangas = Injekt.get<Database>().mangasQueries.getAllManga().awaitAsList()

                val createdRoot = File(context.cacheDir.canonicalFile, prefix).apply {
                    check(!exists() && parentFile == context.cacheDir.canonicalFile && mkdir())
                }.also { root = it }
                val storageRoot = File(createdRoot, "storage").apply { check(mkdir()) }

                val privateContext = object : ContextWrapper(context) {
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                        val ownedName = "$prefix-$name"
                        privatePreferences += ownedName
                        return context.getSharedPreferences(ownedName, mode)
                    }
                }
                val storeField = failureField(manager, "translationStore")
                originalStore = storeField.get(manager)
                storeField.set(manager, TranslationStore(privateContext))

                settings.set(basePreferences.shownOnboardingFlow, true)
                settings.set(basePreferences.incognitoMode, basePreferences.incognitoMode.get())
                settings.set(libraryPreferences.autoClearChapterCache, false)
                settings.set(libraryPreferences.autoRefreshMangaOnOpen, false)
                settings.set(translationPreferences.translationMasterEnabled, true)
                settings.set(translationPreferences.translationEnabled, false)
                settings.set(translationPreferences.liveTranslate, false)
                settings.set(translationPreferences.nightReadEnabled, false)
                settings.set(translationPreferences.quickstartShown, true)
                settings.set(translationPreferences.privacyAcknowledged, true)
                settings.set(translationPreferences.translationSourcesExclude, emptySet())
                settings.set(uiPreferences.captureUrlHistory, uiPreferences.captureUrlHistory.get())
                settings.set(uiPreferences.captureSiteSettings, uiPreferences.captureSiteSettings.get())
                settings.set(storagePreferences.baseStorageDirectory, Uri.fromFile(storageRoot).toString())

                val expectedLocalUri = Uri.fromFile(File(storageRoot, "local"))
                failureAwait { storageManager.getLocalSourceDirectory()?.uri == expectedLocalUri }
                withTimeout(10_000) { Injekt.get<SourceManager>().isInitialized.first { it } }

                val safeBook = if (importedBook) "neutral-recapture-$uuid." else "neutral-recapture-$uuid"
                val safeChapter = "chapter-1"
                val bookDir = File(storageRoot, "local/$safeBook").apply { check(mkdirs()) }
                val chapterDir = File(bookDir, safeChapter).apply { check(mkdir()) }
                val materialsDir = File(chapterDir, ".yakuyomi").apply { check(mkdir()) }
                val oldSource = failureEncoded(Color.WHITE)
                val oldDisplay = failureEncoded(Color.BLACK)
                val oldDisplaySha = failureSha(oldDisplay)
                File(chapterDir, "001.png").writeBytes(oldDisplay)
                File(materialsDir, "001.orig.png").writeBytes(oldSource)
                File(chapterDir, CompletionManifestCodec.PRIMARY)
                    .writeBytes(CompletionManifestCodec.encode(setOf("001.png")))
                File(bookDir, MANGA_META_FILE).writeText(JSONObject().put("url", neutralPage).toString())

                val manga = Injekt.get<MangaRepository>().insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = LocalSource.ID,
                            url = safeBook,
                            title = if (importedBook) "Imported book display title" else safeBook,
                            initialized = true,
                        ),
                    ),
                ).single().also { ownedManga = it }
                val chapter = Injekt.get<ChapterRepository>().addAll(
                    listOf(
                        Chapter.create().copy(
                            mangaId = manga.id,
                            url = "$safeBook/$safeChapter",
                            name = safeChapter,
                            chapterNumber = 1.0,
                        ),
                    ),
                ).single().also { ownedChapter = it }

                if (enqueueInSession) {
                    if (manager.isTranslatePaused.value) {
                        manager.resume(false)
                        unpausedTranslate = true
                    }
                    manager.translate(manga, listOf(chapter), method = "boxfill")
                    failureAwait { chapter.id in manager.translatedIds.value && manager.queueState.value.isEmpty() }
                    joinDrain(manager)
                    trackAndAwaitOwnedWork(work, checkNotNull(beforeWork), cancelUnfinished = false)
                    check(!service.warm.value && !service.loading.value) { "SEED_QUEUE_MUST_NOT_WARM_ENGINE" }
                }
                check((chapter.id in manager.translatedIds.value) == enqueueInSession)
                val diskBefore = manager.chapterDiskInfo(manga, chapter).translated
                check(diskBefore) { "SEEDED_LOCAL_CHAPTER_MUST_BE_COMPLETE_ON_DISK" }
                evidence.put("diskTranslatedBefore", diskBefore)

                Fixture(
                    chapterName = safeChapter,
                    chapterDir = chapterDir,
                    materialsDir = materialsDir,
                    oldSource = oldSource,
                    oldDisplay = oldDisplay,
                    oldDisplaySha = oldDisplaySha,
                    manga = manga,
                    chapter = chapter,
                    manager = manager,
                    cache = cache,
                    service = service,
                )
            }
            block(fixture, evidence)
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            var cleanupFailed = false
            suspend fun attempt(step: suspend () -> Unit) {
                try {
                    step()
                } catch (caught: Throwable) {
                    cleanupFailed = true
                    if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                }
            }
            runBlocking {
                withContext(NonCancellable) {
                    attempt { awaitBackground() }
                    attempt { pages.close() }
                    attempt {
                        beforeWork?.let { baseline ->
                            trackAndAwaitOwnedWork(work, baseline, cancelUnfinished = true)
                        }
                    }
                    attempt { ownedChapter?.let { manager.forgetChapterOutputs(listOf(it.id)) } }
                    attempt {
                        ownedManga?.let { cache.invalidate(it.id) }
                        awaitCacheScopeChildren(cache)
                    }
                    attempt { if (unpausedTranslate) manager.pause(false) }
                    attempt { joinDrain(manager) }
                    attempt { service.shutdown() }
                    attempt { originalStore?.let { failureField(manager, "translationStore").set(manager, it) } }
                    attempt {
                        ownedChapter?.let { Injekt.get<ChapterRepository>().removeChaptersWithIds(listOf(it.id)) }
                        ownedManga?.let { manga ->
                            val driver = Injekt.get<SqlDriver>()
                            check(
                                driver.execute(
                                    null,
                                    "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?",
                                    3,
                                ) {
                                    bindLong(0, manga.id)
                                    bindLong(1, LocalSource.ID)
                                    bindString(2, manga.url)
                                }.await() == 1L,
                            )
                            driver.notifyListeners("mangas", "chapters", "history")
                        }
                        beforeMangas?.let { expected ->
                            val current = Injekt.get<Database>().mangasQueries.getAllManga().awaitAsList()
                            check(current == expected) { "NONFIXTURE_MANGA_ROWS_CHANGED" }
                        }
                    }
                    attempt { settings.close() }
                    attempt {
                        automation.serviceInfo = automation.serviceInfo.apply { flags = previousFlags }
                    }
                    attempt {
                        failureAwait {
                            (failureField(storageManager, "baseDir").get(storageManager) as? UniFile)?.uri ==
                                originalBaseDirUri
                        }
                    }
                    attempt {
                        for (name in privatePreferences) {
                            check(name.startsWith("$prefix-"))
                            check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                            check(context.deleteSharedPreferences(name))
                        }
                    }
                    attempt {
                        beforeNotifications?.let { before ->
                            val current = notifications.activeNotifications.map { it.tag to it.id }.toSet()
                            (current - before).forEach { (tag, id) -> notifications.cancel(tag, id) }
                            assertFalse(
                                notifications.activeNotifications.any {
                                    it.id == Notifications.ID_TRANSLATION_PROGRESS
                                },
                            )
                        }
                    }
                    attempt {
                        root?.let { owned ->
                            check(
                                owned.canonicalFile.parentFile == context.cacheDir.canonicalFile &&
                                    owned.name == prefix,
                            )
                            check(owned.deleteRecursively() && !owned.exists())
                        }
                    }
                    attempt {
                        check(TranslationBusy.active.value == 0)
                        check(!service.warm.value && !service.loading.value)
                        check(manager.queueState.value.isEmpty())
                        check(downloads.queueState.value.isEmpty() && !downloads.isRunning)
                    }
                }
            }
            cleanupPassed = !cleanupFailed
            emitOnlineReaderFlow(
                "localRecaptureBadgeCleanup",
                JSONObject().put("runId", runId).put("sessionUuid", uuid.toString()).put("test", testName)
                    .put("passed", failure == null).put("cleanupPassed", cleanupPassed)
                    .put("failureClass", failure?.javaClass?.simpleName ?: JSONObject.NULL),
            )
        }
        failure?.let { throw it }
    }

    private suspend fun joinDrain(manager: TranslationManager) {
        withTimeout(15_000) { (failureField(manager, "drainMutex").get(manager) as Mutex).withLock { Unit } }
    }

    private suspend fun trackAndAwaitOwnedWork(
        work: WorkManager,
        baseline: Map<String, Set<UUID>>,
        cancelUnfinished: Boolean,
    ) {
        for (tag in FAILURE_TAGS) {
            work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                .filter { it.id !in baseline.getValue(tag) }
                .forEach { info ->
                    ownedWorkIds += info.id
                    if (cancelUnfinished && !info.state.isFinished) {
                        work.cancelWorkById(info.id).result.get(5, TimeUnit.SECONDS)
                    }
                }
        }
        failureAwait {
            FAILURE_TAGS.all { tag ->
                work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                    .filter { it.id !in baseline.getValue(tag) }
                    .onEach { ownedWorkIds += it.id }
                    .all { it.state.isFinished }
            }
        }
    }

    private suspend fun awaitBackground() {
        withTimeout(10_000) {
            withContext(Dispatchers.Main.immediate) {
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first {
                    !it.isAtLeast(Lifecycle.State.STARTED)
                }
            }
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val UUID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"
        val ownedWorkIds = ConcurrentHashMap.newKeySet<UUID>()

        const val LEGACY_TITLE = "Legacy Manga Homepage Fixture"
        const val RECOVERED_TITLE = "Recovered Page 001"

        fun titledHtml(title: String): String =
            "<!doctype html><html><head><link rel='icon' href='data:,'><title>$title</title>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>html,body{margin:0;padding:0}section{height:100vh;width:100%;" +
                "background:linear-gradient(90deg,#103050 0 50%,#d8e8f8 50% 100%)}" +
                "section+section{background:linear-gradient(90deg,#d8e8f8 0 50%,#103050 50% 100%)}</style>" +
                "</head><body><section></section><section></section></body></html>"

        const val NEUTRAL_HTML =
            "<!doctype html><html><head><link rel='icon' href='data:,'>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>html,body{margin:0;padding:0}section{height:100vh;width:100%;" +
                "background:linear-gradient(90deg,#181818 0 50%,#e8e8e8 50% 100%)}" +
                "section+section{background:linear-gradient(90deg,#e8e8e8 0 50%,#181818 50% 100%)}</style>" +
                "</head><body><section></section><section></section></body></html>"
    }
}

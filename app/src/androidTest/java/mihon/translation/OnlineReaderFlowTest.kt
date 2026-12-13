package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.PageMaterials
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.LlmProviders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Real reader, downloader and native OCR over a synthetic HTTP manga source.
 * onlineReaderFlow uses the configured translation server. downloadedCbzReader uses a loopback translation fixture.
 */
@RunWith(AndroidJUnit4::class)
class OnlineReaderFlowTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 900_000)
    fun onlinePagesDownloadTranslateAndReopenInTheSameReader() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(args.getString("onlineReaderFlow") == "true") { "ONLINE_READER_EXPLICIT_OPT_IN_REQUIRED" }
        check(
            args.getString("liveTranslationBase").isNullOrBlank() &&
                args.getString("liveTranslationModel").isNullOrBlank(),
        ) {
            "PROTECTED_FLOW_USES_CONFIGURED_SERVER_ONLY"
        }
        val scope = OnlineReaderFlowScope(context)
        val onlineCache = OnlineCacheGuard(File(context.cacheDir.canonicalFile, "online-reader-pages-v1"))
        val stages = JSONArray()
        val report = JSONObject().put("source", "complete two-page synthetic HTTP chapter; not Hitomi")
            .put("translation", "configured real server and native OCR")
            .put("sessionUuid", scope.uuid.toString()).put("stages", stages).put("success", false)
        val started = SystemClock.elapsedRealtime()
        var currentStage = "private_guard"
        var failure: Throwable? = null
        fun saveReport() {
            report.put("elapsedMs", SystemClock.elapsedRealtime() - started)
            scope.saveReport(report)
        }
        fun stage(name: String, block: () -> Unit) {
            currentStage = name
            val step = JSONObject().put("name", name).put("success", false)
            stages.put(step)
            val start = SystemClock.elapsedRealtime()
            try {
                block()
                step.put("success", true)
            } finally {
                step.put("elapsedMs", SystemClock.elapsedRealtime() - start)
                saveReport()
            }
        }
        val originals = listOf(sample(1), sample(2))
        try {
            scope.prepare()
            val downloads = scope.downloads
            val translations = scope.translations
            val prefs = scope.preferences
            val sources = scope.sources
            val output = scope.output
            val settings = scope
            run {
                configure(settings)
                val provider = LlmProviders.byId(prefs.provider.get())
                val endpoint = LlmProviders.chatUrlOf(provider, prefs.apiBase.get()).toHttpUrlOrNull()
                report.put("temporaryApiOverride", false)
                    .put("modelSha256", digest(prefs.model.get().ifBlank { provider.defaultModel }.toByteArray()))
                    .put("endpointSha256", digest(checkNotNull(endpoint).toString().toByteArray()))
                assertTrue(
                    "Configure the real server and install native models first",
                    scope.engine.isReady(),
                )
                val root = scope.storageRoot
                stage("isolated_empty_storage") {
                    val expected = File(root, "downloads").canonicalFile
                    waitFor(10000) {
                        Injekt.get<StorageManager>().getDownloadsDirectory()?.uri?.let {
                            it.scheme == "file" && it.path?.let { path -> File(path).canonicalFile == expected } == true
                        } == true
                    }
                    // StorageManager creates its own .nomedia sentinel when switching roots.
                    assertTrue(expected.listFiles().orEmpty().all { it.isFile && it.name == ".nomedia" })
                }
                run {
                    val server = scope.openServer(originals)
                    run {
                        val (manga, chapter) = registerChapter(scope, server)
                        val cache = Injekt.get<TranslationCache>()
                        val provider = Injekt.get<DownloadProvider>()
                        val translator = PageTranslator(context)
                        fun chapterDir() = provider.findChapterDir(
                            chapter.name,
                            chapter.scanlator,
                            chapter.url,
                            manga.title,
                            server.source,
                        )
                        fun checkBackgroundFailure() {
                            server.failure?.let {
                                report.put("fixtureServerFailure", onlineReaderFlowFailure(it))
                                error("FIXTURE_HTTP_SERVER_FAILED")
                            }
                            translations.queueState.value.firstOrNull {
                                it.chapter.id == chapter.id && it.status == TranslationItem.Status.ERROR
                            }?.let {
                                report.put(
                                    "ownedQueueFailure",
                                    JSONObject().put("status", it.status.name)
                                        .put("failureCode", it.failureCode?.wireValue ?: "absent")
                                        .put("done", it.done).put("total", it.total)
                                        .put("kind", it.kind.name).put("paused", it.paused),
                                )
                                error("OWNED_TRANSLATION_QUEUE_FAILED")
                            }
                        }
                        try {
                            assertEquals(0, cache.getTranslatedCount(manga))
                            assertTrue(chapterDir() == null)
                            val intent = ReaderActivity.newIntent(context, manga.id, chapter.id)
                            lateinit var downloadedDir: UniFile
                            var completedHashes = emptyMap<String, String>()
                            scope.launchReader(intent).use { scenario ->
                                lateinit var activity: ReaderActivity
                                scenario.onActivity { activity = it }
                                stage("http_reader_two_original_pages") {
                                    waitFor(60000) {
                                        val current = activity.viewModel.state.value.viewerChapters?.currChapter
                                        // Register before observing a background error: the first page
                                        // can be captured while a later fixture image fails to load.
                                        current?.pages?.takeIf { pages -> pages.size == originals.size }?.let { pages ->
                                            onlineCache.own(manga, chapter, pages, originals)
                                        }
                                        checkBackgroundFailure()
                                        current?.let {
                                            it.pageLoader is OnlineTranslatedPageLoader && it.pages?.size == 2 &&
                                                it.pages!!.all { page -> page.status == Page.State.Ready }
                                        } == true
                                    }
                                    val pages = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!
                                    pages.forEachIndexed { index, page ->
                                        assertArrayEquals(
                                            originals[index],
                                            page.displayStream!!().use { it.readBytes() },
                                        )
                                    }
                                    scenario.onActivity { it.viewModel.state.value.viewer!!.moveToPage(pages[1]) }
                                    waitFor(10000) { activity.viewModel.state.value.currentPage == 2 }
                                    assertTrue(chapterDir() == null)
                                    assertTrue(
                                        server.requests.containsAll(listOf("/chapter", "/image/1.png", "/image/2.png")),
                                    )
                                    screenshot(output, "01-online-page2.png")
                                }
                                stage("real_downloader_queued_from_reader") {
                                    server.holdImages = true
                                    clickChapterAction(scenario, activity, output)
                                    report.put("realReaderMenuStartClicked", true)
                                    settings.set(prefs.liveTranslate, true)
                                    waitFor(30000) {
                                        checkBackgroundFailure()
                                        server.heldImageRequest.count == 0L &&
                                            downloads.getQueuedDownloadOrNull(chapter.id) != null
                                    }
                                    assertEquals(2, activity.viewModel.state.value.currentPage)
                                    val loader = activity.viewModel.state.value.viewerChapters!!.currChapter.pageLoader
                                    assertTrue(loader is OnlineTranslatedPageLoader)
                                    screenshot(output, "02-downloading-page2.png")
                                    server.releaseDownload()
                                }
                                stage("same_activity_reloads_downloaded_pages_at_page2") {
                                    waitFor(120000) {
                                        checkBackgroundFailure()
                                        val loader = activity.viewModel.state.value.viewerChapters
                                            ?.currChapter?.pageLoader
                                        loader is DownloadPageLoader
                                    }
                                    scenario.onActivity { assertTrue("Reader must not be recreated", it === activity) }
                                    waitFor(10000) { activity.viewModel.state.value.currentPage == 2 }
                                    downloadedDir = checkNotNull(chapterDir())
                                    assertTrue(downloadedDir.isDirectory)
                                    screenshot(output, "03-downloaded-reader-page2.png")
                                }
                                stage("native_ocr_real_translation_complete_and_badge_one") {
                                    waitFor(420000) {
                                        checkBackgroundFailure()
                                        translator.isChapterTranslated(downloadedDir) &&
                                            translations.queueState.value.none { it.chapter.id == chapter.id } &&
                                            downloads.getQueuedDownloadOrNull(chapter.id) == null &&
                                            TranslationBusy.active.value == 0 &&
                                            activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!
                                                .all { it.status == Page.State.Ready }
                                    }
                                    waitFor(20000) { cache.getTranslatedCount(manga) == 1 }
                                    assertEquals(2, activity.viewModel.state.value.currentPage)
                                    val pageFiles = downloadedDir.listFiles().orEmpty().filter {
                                        it.isFile && it.name.orEmpty().endsWith(".png")
                                    }.sortedBy { it.name }
                                    assertEquals(2, pageFiles.size)
                                    val materialsDir = checkNotNull(downloadedDir.findFile(".yakuyomi"))
                                    val regionsReport = JSONArray()
                                    pageFiles.forEachIndexed { index, file ->
                                        val stem = checkNotNull(file.name).substringBeforeLast('.')
                                        val original = checkNotNull(materialsDir.findFile("$stem.orig.png"))
                                        assertArrayEquals(
                                            originals[index],
                                            original.openInputStream().use { it.readBytes() },
                                        )
                                        val rendered = file.openInputStream().use { it.readBytes() }
                                        assertFalse(originals[index].contentEquals(rendered))
                                        val json = Json { ignoreUnknownKeys = true }
                                        val materials = json.decodeFromString<PageMaterials>(
                                            checkNotNull(materialsDir.findFile("$stem.json")).openInputStream()
                                                .bufferedReader().use { it.readText() },
                                        )
                                        val regions = materials.regions.filterNot { it.preserveOriginal }
                                        assertTrue(
                                            "Native OCR must find Japanese fixture text",
                                            regions.any { it.source.contains("こんにちは") },
                                        )
                                        assertTrue(
                                            "Real server must return Korean",
                                            regions.isNotEmpty() && regions.all {
                                                Regex("[가-힣]").containsMatchIn(it.target)
                                            },
                                        )
                                        regions.forEach {
                                            regionsReport.put(
                                                JSONObject().put("sourceSha256", digest(it.source.toByteArray()))
                                                    .put("targetSha256", digest(it.target.toByteArray()))
                                                    .put("koreanTarget", Regex("[가-힣]").containsMatchIn(it.target)),
                                            )
                                        }
                                    }
                                    report.put("regions", regionsReport).put("translatedChapters", 1)
                                    screenshot(output, "04-translated-page2.png")
                                }
                                stage("original_preview_and_translation_preserve_disk") {
                                    completedHashes = treeHashes(downloadedDir)
                                    val page = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!![1]
                                    val rendered = page.displayStream!!().use { it.readBytes() }
                                    scenario.onActivity {
                                        it.viewModel.openPageDialog(page)
                                        it.viewModel.toggleOriginalPreview()
                                    }
                                    waitFor(10000) { page.isOriginalPreview }
                                    assertArrayEquals(originals[1], page.displayStream!!().use { it.readBytes() })
                                    screenshot(output, "05-original-preview-page2.png")
                                    scenario.onActivity {
                                        it.viewModel.openPageDialog(page)
                                        it.viewModel.toggleOriginalPreview()
                                        it.viewModel.closeDialog()
                                    }
                                    waitFor(10000) { !page.isOriginalPreview }
                                    assertArrayEquals(rendered, page.displayStream!!().use { it.readBytes() })
                                    assertEquals(completedHashes, treeHashes(downloadedDir))
                                }
                            }
                            val requestsBeforeReopen = server.requests.size
                            stage("reopen_without_http_or_file_changes") {
                                scope.launchReader(intent).use { scenario ->
                                    lateinit var reopened: ReaderActivity
                                    scenario.onActivity { reopened = it }
                                    waitFor(30000) {
                                        reopened.viewModel.state.value.viewerChapters?.currChapter?.pages?.let {
                                            it.size == 2 && it.all { page -> page.status == Page.State.Ready }
                                        } == true
                                    }
                                    // Let activation and any erroneously queued translation become observable.
                                    SystemClock.sleep(1500)
                                    val loader = reopened.viewModel.state.value.viewerChapters!!.currChapter.pageLoader
                                    assertFalse(loader is HttpPageLoader)
                                    assertFalse(loader is OnlineTranslatedPageLoader)
                                    assertTrue(translations.queueState.value.none { it.chapter.id == chapter.id })
                                    assertEquals(0, TranslationBusy.active.value)
                                    assertEquals(1, cache.getTranslatedCount(manga))
                                    assertEquals(completedHashes, treeHashes(downloadedDir))
                                    assertEquals(requestsBeforeReopen, server.requests.size)
                                    screenshot(output, "06-reopened.png")
                                }
                            }
                            report.put("httpRequests", JSONArray(server.requests))
                                .put("files", JSONObject(completedHashes))
                        } finally {
                            server.releaseDownload()
                            // Dependency/file/DB cleanup belongs to the outer scope,
                            // after all Activity callbacks settle.
                        }
                    }
                    assertTrue(
                        "Fixture source remains owned until callbacks settle",
                        sources.get(server.source.id) === server.source,
                    )
                }
            }
            report.put("functionalStagesPassed", true)
        } catch (error: Throwable) {
            // Structural exception frames only; no messages, endpoint values, API keys or response text.
            report.put("failureType", error.javaClass.name).put("failureStage", currentStage)
                .put("failureStructure", onlineReaderFlowFailure(error))
            error.stackTrace.firstOrNull {
                it.fileName in setOf("OnlineReaderFlowTest.kt", "OnlineReaderFlowScope.kt")
            }?.let {
                report.put(
                    "failureFrame",
                    JSONObject().put("class", it.className).put("method", it.methodName)
                        .put("file", it.fileName).put("line", it.lineNumber),
                )
            }
            failure = AssertionError("ONLINE_READER_FUNCTIONAL_FAILURE")
        } finally {
            runCatching { saveReport() }.onFailure {
                report.put("reportFailureType", it.javaClass.name)
                failure = failure ?: AssertionError("ONLINE_READER_REPORT_FAILURE")
            }
            report.put(
                "onlinePageCacheCleanup",
                JSONObject().put("passed", false).put("retainedForFailedRun", true),
            )
            withContext(NonCancellable) {
                try {
                    report.put("cleanup", scope.close())
                    // Scope closes Activity/VM, native/client and loader owners before touching
                    // their cache. A failed run keeps its exact private source/output evidence.
                    report.put("onlinePageCacheCleanup", onlineCache.close(delete = failure == null))
                } catch (cleanup: Throwable) {
                    report.put("cleanupFailureType", cleanup.javaClass.name)
                        .put("cleanupFailureStructure", onlineReaderFlowFailure(cleanup))
                    failure = failure ?: AssertionError("ONLINE_READER_CLEANUP_FAILURE")
                }
            }
        }
        report.put("success", failure == null).put("elapsedMs", SystemClock.elapsedRealtime() - started)
        emitOnlineReaderFlow("onlineReaderFlowEvidence", report)
        failure?.let { throw it }
    }

    private suspend fun registerChapter(
        scope: OnlineReaderFlowScope,
        server: OnlineReaderFixtureServer,
    ): Pair<Manga, Chapter> {
        val mangaRepository = Injekt.get<MangaRepository>()
        val chapterRepository = Injekt.get<ChapterRepository>()
        val manga = mangaRepository.insertNetworkManga(
            listOf(
                Manga.create().copy(
                    source = server.source.id,
                    url = "/fixture/${scope.uuid}",
                    title = "Online reader synthetic ${scope.uuid}",
                    initialized = true,
                ),
            ),
        ).single()
        scope.recordManga(manga)
        val chapter = chapterRepository.addAll(
            listOf(
                Chapter.create().copy(
                    mangaId = manga.id,
                    url = "/chapter",
                    name = "Fixture",
                    chapterNumber = 1.0,
                ),
            ),
        ).single()
        scope.recordOwned(manga, chapter)
        mangaRepository.update(MangaUpdate(manga.id, viewerFlags = ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()))
        return manga to chapter
    }

    @Test(timeout = 360_000)
    fun downloadedCbzShowsOriginalAndTranslationOnTheSelectedPage() = verifyDownloadedArchive(
        masterOffDuringDownload = false,
    )

    @Test(timeout = 360_000)
    fun downloadedCbzOpensOnTheSelectedPageWithTranslationSwitchedOff() = verifyDownloadedArchive(
        masterOffDuringDownload = true,
    )

    private fun verifyDownloadedArchive(masterOffDuringDownload: Boolean) = runBlocking<Unit> {
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(InstrumentationRegistry.getArguments().getString("downloadedCbzReader") == "true")
        val scope = OnlineReaderFlowScope(context)
        val cache = OnlineCacheGuard(File(context.cacheDir.canonicalFile, "online-reader-pages-v1"))
        val originals = listOf(sample(1), sample(2))
        var failure: Throwable? = null
        FixtureTranslationServer().use { llm ->
            try {
                scope.prepare()
                NativeSelectedPageReaderTest().configure(scope, llm.base, "fixture-model", "boxfill")
                scope.set(scope.downloadPreferences.saveChaptersAsCBZ, true)
                scope.set(scope.basePreferences.shownOnboardingFlow, true)
                scope.set(scope.preferences.quickstartShown, true)
                val source = scope.openServer(originals)
                val (manga, chapter) = registerChapter(scope, source)
                val intent = ReaderActivity.newIntent(context, manga.id, chapter.id)
                fun display(page: ReaderPage) = checkNotNull(page.displayStream).invoke().use { it.readBytes() }
                scope.launchReader(intent).use { scenario ->
                    lateinit var activity: ReaderActivity
                    scenario.onActivity { activity = it }
                    fun current() = activity.viewModel.state.value.viewerChapters?.currChapter
                    waitFor(60_000) {
                        val loaded = current()?.pages?.takeIf { it.size == originals.size } ?: return@waitFor false
                        cache.own(manga, chapter, loaded, originals)
                        current()?.pageLoader is OnlineTranslatedPageLoader &&
                            loaded.all { it.status == Page.State.Ready }
                    }
                    val online = checkNotNull(current()?.pages)[1]
                    showReaderPage(scenario, online)
                    assertArrayEquals(originals[1], display(online))
                    val reference = stableTextPixels(scenario)
                    source.holdImages = masterOffDuringDownload
                    openPageActions(scenario, online)
                    checkOnlineReaderAction(
                        context.packageName,
                        context.stringResource(MR.strings.reader_download_translate_chapter),
                        context.stringResource(MR.strings.reader_stop_chapter_translate),
                        click = true,
                    )
                    if (masterOffDuringDownload) {
                        waitFor(10_000) { source.heldImageRequest.count == 0L }
                        scope.set(scope.preferences.translationMasterEnabled, false)
                        scope.translations.onMasterEnabledChanged(false)
                        source.releaseDownload()
                        waitFor(30_000) {
                            scope.translations.queueState.value.singleOrNull()?.let {
                                it.chapter.id == chapter.id && it.status == TranslationItem.Status.QUEUE
                            } == true && scope.downloads.queueState.value.isEmpty()
                        }
                        val downloaded = scope.provider.findReadableDownloadedChapterDir(
                            chapter.name,
                            null,
                            chapter.url,
                            manga.title,
                            source.source,
                        )
                        check(downloaded?.isFile == true && downloaded.name.orEmpty().endsWith(".cbz"))
                        check(!scope.preferences.translationMasterEnabled.get() && llm.receipts.get() == 0)
                        val beforeOfflineRead = source.requests.toList()
                        source.unavailablePaths.addAll(beforeOfflineRead)
                        emitOnlineReaderFlow(
                            "cbzPublishedWhileOff",
                            JSONObject().put("queued", true)
                                .put(
                                    "translationRequests",
                                    llm.receipts.get(),
                                ).put("selectedPage", activity.viewModel.state.value.currentPage),
                        )
                        waitFor(12_000) { (current()?.pageLoader as? DownloadPageLoader)?.isArchive == true }
                        val savedPage = checkNotNull(current()?.pages)[1]
                        waitForVisibleReaderPage(scenario, savedPage)
                        assertArrayEquals(originals[1], display(savedPage))
                        waitFor(10_000) { readerTextPixels(scenario) == reference }
                        check(!scope.preferences.translationMasterEnabled.get() && llm.receipts.get() == 0)
                        assertEquals(beforeOfflineRead, source.requests.toList())
                        scope.set(scope.preferences.translationMasterEnabled, true)
                        scope.translations.onMasterEnabledChanged(true)
                    }
                    waitFor(120_000) {
                        check(source.failure == null && llm.failure == null)
                        check(scope.translations.queueState.value.none { it.status == TranslationItem.Status.ERROR })
                        (current()?.pageLoader as? DownloadPageLoader)?.isArchive == true &&
                            current()?.pages?.getOrNull(1) is ArchivePageLoader.PageWithOriginal &&
                            scope.translations.queueState.value.isEmpty() && TranslationBusy.active.value == 0
                    }
                    val archive =
                        checkNotNull(
                            scope.provider.findChapterDir(chapter.name, null, chapter.url, manga.title, source.source),
                        )
                    check(archive.isFile && archive.name.orEmpty().endsWith(".cbz"))
                    val cbz = archive.openInputStream().use { digest(it.readBytes()) }
                    val page = checkNotNull(current()?.pages)[1]
                    waitForVisibleReaderPage(scenario, page)
                    assertEquals(2, activity.viewModel.state.value.currentPage)
                    val translated = display(page)
                    assertFalse(originals[1].contentEquals(translated))
                    val rendered = stableTextPixels(scenario, previous = reference)
                    val requests = source.requests.toList()
                    assertEquals(2, llm.receipts.get())
                    fun toggle(label: StringResource) {
                        openPageActions(scenario, page)
                        checkOnlineReaderAction(
                            context.packageName,
                            context.stringResource(label),
                            context.stringResource(MR.strings.reader_translate_this_page),
                            click = true,
                        )
                    }
                    toggle(MR.strings.reader_show_original)
                    waitFor(10_000) { page.isOriginalPreview && readerTextPixels(scenario) == reference }
                    assertArrayEquals(originals[1], display(page))
                    toggle(MR.strings.reader_show_translation)
                    waitFor(10_000) { !page.isOriginalPreview && readerTextPixels(scenario) == rendered }
                    assertArrayEquals(translated, display(page))
                    assertEquals(cbz, archive.openInputStream().use { digest(it.readBytes()) })
                    assertEquals(requests, source.requests.toList())
                    assertEquals(2, llm.receipts.get())
                    check(scope.translations.isTranslated(manga, chapter) && scope.downloads.queueState.value.isEmpty())
                    emitOnlineReaderFlow(
                        "downloadedCbzComparison",
                        JSONObject().put("selectedPage", 2)
                            .put("sourceRequests", JSONArray(requests)).put("translationRequests", llm.receipts.get())
                            .put("originalBytes", digest(originals[1])).put("translatedBytes", digest(translated))
                            .put("originalScreen", reference).put("translatedScreen", rendered).put("archive", cbz),
                    )
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    scope.closeVerified(failure)
                } finally {
                    cache.close(delete = true)
                }
            }
        }
    }

    private fun stableTextPixels(scenario: ActivityScenario<ReaderActivity>, previous: String? = null): String {
        var last: String? = null
        waitFor(10_000) {
            val frame = readerTextPixels(scenario)
            val stable = frame != null && frame != previous && frame == last
            last = frame
            stable
        }
        return checkNotNull(last)
    }

    // Sample the same central text area in display space before download and after both menu actions.
    private fun readerTextPixels(scenario: ActivityScenario<ReaderActivity>): String? {
        val rect = Rect()
        scenario.onActivity {
            val view = checkNotNull(it.viewModel.state.value.viewer).getView()
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            rect.set(view.width / 8, view.height * 2 / 5, view.width * 7 / 8, view.height * 3 / 5)
            rect.offset(origin[0], origin[1])
        }
        val screen = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val pixels = IntArray(rect.width() * rect.height())
            screen.getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
            if (Color.BLACK !in pixels || Color.WHITE !in pixels) return null
            val bytes = ByteBuffer.allocate(pixels.size * Int.SIZE_BYTES)
            bytes.asIntBuffer().put(pixels)
            return digest(bytes.array())
        } finally {
            screen.recycle()
        }
    }

    private fun clickChapterAction(
        scenario: ActivityScenario<ReaderActivity>,
        activity: ReaderActivity,
        output: File,
    ) {
        lateinit var startLabel: String
        lateinit var stopLabel: String
        scenario.onActivity {
            startLabel = it.stringResource(MR.strings.reader_download_translate_chapter)
            stopLabel = it.stringResource(MR.strings.reader_stop_chapter_translate)
            it.viewModel.openPageDialog(it.viewModel.state.value.viewerChapters!!.currChapter.pages!![1])
        }
        checkOnlineReaderAction(
            packageName = context.packageName,
            expectedLabel = startLabel,
            forbiddenLabel = stopLabel,
            click = true,
            beforeClick = { screenshot(output, "chapter-start-action.png") },
        )
        waitFor(10000) { activity.viewModel.state.value.dialog == null }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Only this source's new exact capture authorities may be removed after all owners drain. */
    internal class OnlineCacheGuard(private val root: File) {
        private val beforeNames: Set<String>
        private val before: Map<String, String>
        private val ownedSources = mutableMapOf<String, Pair<String, Long>>()

        init {
            check(root.parentFile?.name == "cache" && root.canonicalFile == root)
            check(!root.exists() || root.isDirectory)
            beforeNames = root.listFiles().orEmpty().map { it.name }.toSet()
            check(beforeNames.size <= 16) { "AUDIT_ONLINE_CACHE_REQUIRES_HEADROOM" }
            var count = 0
            var bytes = 0L
            // Validate boundaries and headroom BEFORE reading any existing file's content hash.
            if (root.exists()) {
                root.walkTopDown().onEnter { entry ->
                    check(entry.canonicalFile == entry && entry.toPath().startsWith(root.toPath()))
                    true
                }.forEach { entry ->
                    check(++count <= 4096 && entry.canonicalFile == entry)
                    check(entry.isFile || entry.isDirectory)
                    if (entry.isFile) bytes += entry.length()
                    check(bytes < 16L * 1024 * 1024) { "AUDIT_ONLINE_CACHE_REQUIRES_HEADROOM" }
                }
            }
            check(bytes < 16L * 1024 * 1024) {
                "AUDIT_ONLINE_CACHE_REQUIRES_HEADROOM"
            }
            before = hashes(root)
        }

        fun own(manga: Manga, chapter: Chapter, pages: List<ReaderPage>, originals: List<ByteArray>) {
            check(pages.size == originals.size)
            pages.forEach { page ->
                val identity = sha(
                    listOf(
                        "online-reader-v1",
                        manga.source.toString(),
                        manga.url,
                        chapter.url,
                        page.index.toString(),
                        page.url,
                    ).joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8),
                )
                val expected = sha(originals[page.index]) to originals[page.index].size.toLong()
                check(ownedSources.put(identity, expected)?.let { it == expected } != false)
            }
        }

        fun close(delete: Boolean): JSONObject {
            check(!root.exists() || (root.isDirectory && root.canonicalFile == root))
            val current = hashes(root)
            check(before.all { (path, hash) -> current[path] == hash }) { "Existing online cache bytes changed" }
            val children = root.listFiles().orEmpty()
            check(children.map { it.name }.toSet().containsAll(beforeNames)) { "Existing cache entry disappeared" }
            val created = children.filter { it.name !in beforeNames }
            // Validate EVERY candidate before deleting any; unknown/torn entries retain evidence.
            val evidence = created.map { directory ->
                check(directory.isDirectory && directory.canonicalFile == directory && directory.parentFile == root)
                check(Regex("[a-f0-9]{64}").matches(directory.name))
                val metadata = File(directory, "origin.json")
                check(metadata.isFile && metadata.canonicalFile == metadata && metadata.length() in 1..4096)
                val value = JSONObject(metadata.readText(Charsets.UTF_8))
                val identity = value.getString("identity")
                val expected = checkNotNull(ownedSources[identity]) { "Unowned online cache authority" }
                check(value.getInt("version") == 1 && value.getString("sourceSha256") == expected.first)
                check(value.getLong("sourceBytes") == expected.second && value.getString("page") == "page.png")
                check(directory.name == sha("online-page-v1\n$identity\n${expected.first}".toByteArray()))
                val source = File(directory, "source.bin")
                check(source.isFile && source.canonicalFile == source && source.length() == expected.second)
                check(hash(source) == expected.first)
                JSONObject().put("partitionName", directory.name).put("identitySha256", identity)
                    .put("sourceSha256", expected.first).put("sourceBytes", expected.second)
            }
            if (delete) {
                created.forEach { directory ->
                    directory.walkBottomUp().forEach { entry ->
                        check(entry.canonicalFile == entry && entry.toPath().startsWith(directory.toPath()))
                        check(entry.delete())
                    }
                }
                assertEquals("Existing online cache must be unchanged", before, hashes(root))
            }
            return JSONObject().put("passed", delete).put("retainedForFailedRun", !delete)
                .put("existingCacheFilesPreserved", true).put("newOwnedPartitions", JSONArray(evidence))
                .put("removedOwnedPartitionCount", if (delete) created.size else 0)
        }

        private fun hashes(directory: File): Map<String, String> {
            var count = 0
            return directory.walkTopDown().onEnter { entry ->
                check(entry.canonicalFile == entry && entry.toPath().startsWith(directory.toPath()))
                true
            }.filter { entry ->
                check(++count <= 4096 && entry.canonicalFile == entry)
                entry.isFile
            }.associate { it.relativeTo(directory).invariantSeparatorsPath to hash(it) }
        }

        private fun hash(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun configure(settings: OnlineReaderFlowScope) {
        val prefs = settings.preferences
        settings.set(prefs.translationMasterEnabled, true)
        settings.set(prefs.translationEnabled, false)
        settings.set(prefs.liveTranslate, false)
        settings.set(prefs.keepMaterials, true)
        settings.set(prefs.privacyAcknowledged, true)
        settings.set(prefs.nightReadEnabled, false)
        settings.set(prefs.sourceLangName, "Japanese")
        settings.set(prefs.targetLangName, "Korean")
        settings.set(prefs.orientation, "horizontal")
        settings.set(prefs.liveTranslateCategories, emptySet())
        settings.set(prefs.liveTranslateCategoriesExclude, emptySet())
        val download = settings.downloadPreferences
        settings.set(download.downloadOnlyOverWifi, false)
        settings.set(download.saveChaptersAsCBZ, false)
        settings.set(download.splitTallImages, false)
        settings.set(download.autoDownloadWhileReading, 0)
        settings.set(download.removeAfterReadSlots, -1)
        settings.set(download.removeAfterMarkedAsRead, false)
        val reader = settings.readerPreferences
        settings.set(reader.fullscreen, false)
        settings.set(reader.landscapeZoom, false)
        settings.set(reader.showNavigationOverlayNewUser, false)
        settings.set(reader.showNavigationOverlayOnStart, false)
    }

    private fun sample(number: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(if (number == 1) Color.LTGRAY else Color.rgb(220, 230, 240))
                val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
                drawRoundRect(50f, 100f, 1150f, 800f, 100f, 100f, ink)
                ink.color = Color.BLACK
                ink.textSize = 72f
                drawText("こんにちは。", 170f, 350f, ink)
                drawText(if (number == 1) "今日もよろしくお願いします。" else "少し待ってください。", 100f, 490f, ink)
            }
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun waitFor(timeout: Long, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < until) { "Online reader stage timed out after ${timeout}ms" }
            SystemClock.sleep(100)
        }
    }

    private fun screenshot(output: File, name: String) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()).let { bitmap ->
            try {
                File(output, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun treeHashes(root: UniFile): Map<String, String> = buildMap {
        fun visit(directory: UniFile, prefix: String) {
            directory.listFiles().orEmpty().forEach { file ->
                val path = prefix + checkNotNull(file.name)
                if (file.isDirectory) {
                    visit(file, "$path/")
                } else {
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.openInputStream().use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                        }
                    }
                    put(path, digest.digest().joinToString("") { "%02x".format(it) })
                }
            }
        }
        visit(root, "")
    }
}

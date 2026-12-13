package eu.kanade.tachiyomi

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.translation.EngineDiagnosticAvailability
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.isMockKMock
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.EngineRuntimeSnapshot
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class AppWave2ConcurrencyAndErrorSafetyTest {

    @Test
    fun `ReaderViewModel onlineTranslationLock serializes selectedOnlinePage on navigation and exit`(): Unit =
        runBlocking<Unit> {
            val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
            val mainDispatcher = mainExecutor.asCoroutineDispatcher()
            Dispatchers.setMain(mainDispatcher)
            val vm = newReaderViewModel()
            try {
                val controller = newOnlineControllerMock()
                val chapter = ReaderChapter(Chapter.create().copy(id = 100L, mangaId = 1L, url = "/ch/1")).apply {
                    pageLoader = controller
                }
                val page0 = ReaderPage(0).apply { this.chapter = chapter }
                val page1 = ReaderPage(1).apply { this.chapter = chapter }
                chapter.state = ReaderChapter.State.Loaded(listOf(page0, page1))
                val viewerChapters = ViewerChapters(chapter, null, null).also { it.ref() }
                setReaderMutableState(vm, vm.state.value.copy(viewerChapters = viewerChapters, currentPage = 1))

                val lock = readerField("onlineTranslationLock").get(vm)!!

                @Suppress("UNCHECKED_CAST")
                val selectedOnlinePage = readerField("selectedOnlinePage").get(vm) as MutableStateFlow<Any?>

                withContext(mainDispatcher) { vm.onPageSelected(page0) }
                selectedPageOf(selectedOnlinePage.value) shouldBe page0

                // 1. onPageSelected(page1) waits for onlineTranslationLock and wins over in-flight refresh of page0.
                run {
                    val lockHeld = CountDownLatch(1)
                    val mainStarted = CountDownLatch(1)
                    val mainFinished = CountDownLatch(1)
                    val blockedWhileHeld = AtomicReference<Boolean>()
                    val worker = thread(name = "io-rerender-finally") {
                        synchronized(lock) {
                            lockHeld.countDown()
                            mainStarted.await(5, TimeUnit.SECONDS)
                            blockedWhileHeld.set(!mainFinished.await(60, TimeUnit.MILLISECONDS))
                            selectedOnlinePage.value = newOnlinePageSelection(page0, 0L, 1L)
                        }
                    }
                    lockHeld.await(5, TimeUnit.SECONDS) shouldBe true
                    val mainJob = launch(mainDispatcher) {
                        mainStarted.countDown()
                        vm.onPageSelected(page1)
                        mainFinished.countDown()
                    }
                    worker.join(5_000)
                    withTimeout(5_000) { mainJob.join() }
                    blockedWhileHeld.get() shouldBe true
                    selectedPageOf(selectedOnlinePage.value) shouldBe page1
                }

                // 2. onActivityFinish() waits for onlineTranslationLock and clears selection without resurrection.
                run {
                    val lockHeld = CountDownLatch(1)
                    val mainStarted = CountDownLatch(1)
                    val mainFinished = CountDownLatch(1)
                    val blockedWhileHeld = AtomicReference<Boolean>()
                    val worker = thread(name = "io-start-chapter") {
                        synchronized(lock) {
                            lockHeld.countDown()
                            mainStarted.await(5, TimeUnit.SECONDS)
                            blockedWhileHeld.set(!mainFinished.await(60, TimeUnit.MILLISECONDS))
                            selectedOnlinePage.value = newOnlinePageSelection(page1, 0L, 2L)
                        }
                    }
                    lockHeld.await(5, TimeUnit.SECONDS) shouldBe true
                    val mainJob = launch(mainDispatcher) {
                        mainStarted.countDown()
                        vm.onActivityFinish()
                        mainFinished.countDown()
                    }
                    worker.join(5_000)
                    withTimeout(5_000) { mainJob.join() }
                    blockedWhileHeld.get() shouldBe true
                    selectedOnlinePage.value shouldBe null
                }

                // 3. onCleared() waits for onlineTranslationLock and clears selection without resurrection.
                withContext(mainDispatcher) { vm.onPageSelected(page1) }
                selectedPageOf(selectedOnlinePage.value) shouldBe page1
                run {
                    val onClearedMethod = ReaderViewModel::class.java.getDeclaredMethod("onCleared").apply {
                        isAccessible = true
                    }
                    val lockHeld = CountDownLatch(1)
                    val mainStarted = CountDownLatch(1)
                    val mainFinished = CountDownLatch(1)
                    val blockedWhileHeld = AtomicReference<Boolean>()
                    val worker = thread(name = "io-rerender-clear") {
                        synchronized(lock) {
                            lockHeld.countDown()
                            mainStarted.await(5, TimeUnit.SECONDS)
                            blockedWhileHeld.set(!mainFinished.await(60, TimeUnit.MILLISECONDS))
                            selectedOnlinePage.value = newOnlinePageSelection(page1, 0L, 3L)
                        }
                    }
                    lockHeld.await(5, TimeUnit.SECONDS) shouldBe true
                    val mainJob = launch(mainDispatcher) {
                        mainStarted.countDown()
                        onClearedMethod.invoke(vm)
                        mainFinished.countDown()
                    }
                    worker.join(5_000)
                    withTimeout(5_000) { mainJob.join() }
                    blockedWhileHeld.get() shouldBe true
                    selectedOnlinePage.value shouldBe null
                }
            } finally {
                vm.viewModelScope.cancel()
                Dispatchers.resetMain()
                mainDispatcher.close()
                mainExecutor.shutdownNow()
            }
        }

    @Test
    fun `observeOnlinePageTranslation publishes provider banner on Main without clobbering newer page`(): Unit =
        runBlocking<Unit> {
            val previousPrefs = runCatching { Injekt.get<TranslationPreferences>() }.getOrNull()
            val prefs = TranslationPreferences(ReactivePreferenceStore()).also {
                Injekt.addFactory { it }
            }
            prefs.provider.set("custom")
            prefs.apiBase.set("")
            prefs.translationMasterEnabled.set(true)
            prefs.liveTranslate.set(false)

            val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
            val mainDispatcher = mainExecutor.asCoroutineDispatcher()
            Dispatchers.setMain(mainDispatcher)
            val vm = newReaderViewModel()
            try {
                val selectHook = AtomicReference<((ReaderPage, Boolean, Long) -> Unit)?>(null)
                val controller = newOnlineControllerMock { page, translate, retryVersion ->
                    selectHook.get()?.invoke(page, translate, retryVersion)
                }
                val chapter = ReaderChapter(Chapter.create().copy(id = 200L, mangaId = 2L, url = "/ch/2")).apply {
                    pageLoader = controller
                }
                val page0 = ReaderPage(0).apply { this.chapter = chapter }
                val page1 = ReaderPage(1).apply { this.chapter = chapter }
                chapter.state = ReaderChapter.State.Loaded(listOf(page0, page1))
                val viewerChapters = ViewerChapters(chapter, null, null).also { it.ref() }
                setReaderMutableState(vm, vm.state.value.copy(viewerChapters = viewerChapters, currentPage = 1))

                @Suppress("UNCHECKED_CAST")
                val pageFailureBanner =
                    readerField("pageFailureBanner").get(vm) as MutableStateFlow<ReaderViewModel.ReaderFailureBanner?>
                val translatePageInternal = ReaderViewModel::class.java.getDeclaredMethod(
                    "translatePageInternal",
                    ReaderPage::class.java,
                ).apply { isAccessible = true }

                // 1. Manual translation with missing provider base publishes PROVIDER_CONFIGURATION on Main thread.
                withContext(mainDispatcher) { vm.onPageSelected(page0) }
                val bannerPublishThread = CompletableDeferred<String>()
                val bannerCollector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    pageFailureBanner.drop(1).collect { banner ->
                        if (banner != null) bannerPublishThread.complete(Thread.currentThread().name)
                    }
                }
                try {
                    withContext(mainDispatcher) { translatePageInternal.invoke(vm, page0) }
                    withTimeout(5_000) { bannerPublishThread.await() }.startsWith("test-main") shouldBe true
                    pageFailureBanner.value?.failureCode shouldBe TranslationFailureCode.PROVIDER_CONFIGURATION
                } finally {
                    bannerCollector.cancel()
                }

                // 2. Navigating to Page 2 and setting page2Banner while Page 1 banner is queued preserves page2Banner.
                val page2Banner = ReaderViewModel.ReaderFailureBanner(
                    failureCode = TranslationFailureCode.SERVER_HTTP,
                    failureHttpCode = 502,
                    retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page1, controller),
                )
                val mainBlocked = CountDownLatch(1)
                val releaseMain = CountDownLatch(1)
                val page0SelectedForMissingBase = CountDownLatch(1)
                val page1Selected = CompletableDeferred<Unit>()
                selectHook.set { selectedPage, translate, retryVersion ->
                    if (selectedPage === page0 && !translate && retryVersion == 2L) {
                        // Occupy Main thread before withUIContext runs, then navigate Page 1 -> Page 2 on Main.
                        mainExecutor.execute {
                            mainBlocked.countDown()
                            releaseMain.await(5, TimeUnit.SECONDS)
                            vm.onPageSelected(page1)
                            pageFailureBanner.value = page2Banner
                        }
                        mainBlocked.await(5, TimeUnit.SECONDS)
                        page0SelectedForMissingBase.countDown()
                    } else if (selectedPage === page1) {
                        page1Selected.complete(Unit)
                    }
                }
                withContext(mainDispatcher) { translatePageInternal.invoke(vm, page0) }
                page0SelectedForMissingBase.await(5, TimeUnit.SECONDS) shouldBe true
                // Let IO reach withUIContext while Main is blocked on releaseMain, then release Main.
                Thread.sleep(30)
                releaseMain.countDown()
                withTimeout(5_000) { page1Selected.await() }
                // Drain Main queue to ensure any queued UI work has completed.
                withContext(mainDispatcher) {}
                vm.state.value.currentPage shouldBe 2
                pageFailureBanner.value shouldBe page2Banner
            } finally {
                vm.viewModelScope.cancel()
                Dispatchers.resetMain()
                mainDispatcher.close()
                mainExecutor.shutdownNow()
                if (previousPrefs != null) Injekt.addFactory { previousPrefs }
            }
        }

    @Test
    @OptIn(EngineRuntimeDiagnosticsApi::class)
    fun `TranslationEngineService captureRuntimeDiagnostics returns NO_OWNED_ENGINE when invalidated`(): Unit =
        runBlocking<Unit> {
            val prefs = TranslationPreferences(InMemoryPreferenceStore())
            val service = TranslationEngineService(mockk<Context>(relaxed = true))
            val serviceScope = engineServiceField("scope").get(service) as CoroutineScope
            val mutex = engineServiceField("mutex").get(service) as Mutex
            engineServiceField("translationPreferences").set(service, prefs)

            val getterCalls = AtomicInteger(0)
            val fakeEngine = object : TranslationEngine {
                override fun runtimeDiagnostics(): EngineRuntimeSnapshot? {
                    getterCalls.incrementAndGet()
                    return null
                }

                override suspend fun translatePage(page: Bitmap): PageResult =
                    PageResult.Skipped("fake", PageStats(0, 0, 0, 0, 0, 0, 0, 0))

                override fun warmUp() {
                    throw AssertionError("fatal-warmup-invalidation")
                }

                override fun close() = Unit
            }

            try {
                val signature = TranslationEngineService::class.java.getDeclaredMethod(
                    "configSignature",
                    String::class.java,
                    TranslationPreferences::class.java,
                ).apply { isAccessible = true }.invoke(service, "boxfill", prefs.snapshot()) as String

                mutex.withLock {
                    engineServiceField("engine").set(service, fakeEngine)
                    engineServiceField("builtSignature").set(service, signature)
                    engineServiceField("builtSafTree").set(service, null)
                    engineServiceField("warmedUp").setBoolean(service, false)
                    engineServiceField("engineInvalidated").setBoolean(service, false)
                }

                // Control: valid engine is observed via runtimeDiagnostics().
                val beforeInvalidation = service.captureRuntimeDiagnostics()
                beforeInvalidation.availability shouldBe EngineDiagnosticAvailability.UNSUPPORTED
                beforeInvalidation.snapshot shouldBe null
                getterCalls.get() shouldBe 1

                // Fatal Error in warmUp() marks engineInvalidated = true while engine remains attached.
                val thrown = shouldThrow<AssertionError> { service.warmUp("boxfill") }
                thrown.message shouldBe "fatal-warmup-invalidation"
                (engineServiceField("engine").get(service) === fakeEngine) shouldBe true
                engineServiceField("engineInvalidated").getBoolean(service) shouldBe true

                // captureRuntimeDiagnostics() must return NO_OWNED_ENGINE without calling runtimeDiagnostics().
                val afterInvalidation = service.captureRuntimeDiagnostics()
                afterInvalidation.availability shouldBe EngineDiagnosticAvailability.NO_OWNED_ENGINE
                afterInvalidation.snapshot shouldBe null
                getterCalls.get() shouldBe 1
            } finally {
                service.shutdown()
                serviceScope.cancel()
            }
        }

    @Test
    fun `PageTranslator translateQueuedChapter and queries propagate fatal AssertionError`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking<Unit> {
        val root = tempDir.toFile()
        val chapterFile = File(root, "chapter").apply { mkdirs() }
        File(chapterFile, "001.png").writeBytes("page-bytes".toByteArray())
        File(chapterFile, ".yakuyomi_translated").writeText("001.png\n")
        val matFile = File(chapterFile, ".yakuyomi").apply { mkdirs() }

        val engine = mockk<TranslationEngineService>(relaxed = true) {
            coEvery { ensureModelsResolvable(any()) } returns true
        }
        val translator = createPageTranslator(engine)

        val chapterUni = fileUniFile(chapterFile)
        val matUni = fileUniFile(matFile, parent = chapterUni)
        every { matUni.listFiles() } answers {
            if (Thread.currentThread().stackTrace.any { it.methodName == "loadJournal" }) {
                throw AssertionError("fatal-journal")
            }
            emptyArray()
        }
        val originalFindFile = chapterUni.findFile("001.png")
        every { chapterUni.findFile(".yakuyomi") } returns matUni

        val thrown = shouldThrow<AssertionError> {
            translator.translateQueuedChapter(
                chapterDir = chapterUni,
                key = null,
                method = "boxfill",
                onProgress = { _, _ -> },
                shouldStop = { false },
                stopBeforeNextPage = { false },
            )
        }
        thrown.message shouldBe "fatal-journal"
        coVerify(exactly = 0) { engine.translateStoredPage(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { engine.translatePage(any(), any(), any()) }
        coVerify(exactly = 0) { engine.translatePage(any(), any()) }

        // Query methods propagate AssertionError while returning false on IOException.
        val failingDir = mockk<UniFile>(relaxed = true) {
            every { isDirectory } returns true
            every { filePath } returns null
            every { uri } returns mockk<Uri>(relaxed = true) {
                every { scheme } returns "content"
                every { authority } returns "com.example.saf"
            }
            every { findFile("001.png") } throws AssertionError("fatal-query")
        }
        shouldThrow<AssertionError> {
            translator.canDiscardOnlinePage(failingDir, "001.png", "a".repeat(64), 10L)
        }.message shouldBe "fatal-query"
        shouldThrow<AssertionError> {
            translator.isPageTranslated(failingDir, "001.png")
        }.message shouldBe "fatal-query"

        every { failingDir.findFile("001.png") } throws IOException("io-query")
        translator.canDiscardOnlinePage(failingDir, "001.png", "a".repeat(64), 10L) shouldBe false
        translator.isPageTranslated(failingDir, "001.png") shouldBe false
        (originalFindFile != null) shouldBe true
    }

    @Test
    fun `PageTranslator deleteNightFiles deletes existing artifacts in order and propagates post-delete Error`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile().canonicalFile
        val translator = createPageTranslator(mockk<TranslationEngineService>(relaxed = true))
        val deleteMethod = PageTranslator::class.java.getDeclaredMethod(
            "deleteNightFiles",
            UniFile::class.java,
            List::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        fun invokeDelete(matDir: UniFile, names: List<String>, stopOnFailure: Boolean): Boolean = try {
            deleteMethod.invoke(translator, matDir, names, stopOnFailure) as Boolean
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

        // 1. Deletes multiple existing night artifacts and skips missing entries with stopOnFailure=true.
        val matDir1 = File(root, "mat-1").apply { mkdirs() }
        val done1 = File(matDir1, "001.png.night.done").apply { writeBytes(byteArrayOf(1)) }
        val std1 = File(matDir1, "001.png.night.std.webp").apply { writeBytes(byteArrayOf(2)) }
        val more1 = File(matDir1, "001.png.night.more.webp").apply { writeBytes(byteArrayOf(3)) }
        val matUni1 = fileUniFile(matDir1)
        val names1 = listOf(done1.name, std1.name, more1.name, "001.png.night.absent")
        invokeDelete(matUni1, names1, true) shouldBe true
        done1.exists() shouldBe false
        std1.exists() shouldBe false
        more1.exists() shouldBe false

        // 2. Post-delete findFile IOException stops cleanly before later files when stopOnFailure=true.
        val matDir2 = File(root, "mat-2").apply { mkdirs() }
        val done2 = File(matDir2, "002.png.night.done").apply { writeBytes(byteArrayOf(4)) }
        val std2 = File(matDir2, "002.png.night.std.webp").apply { writeBytes(byteArrayOf(5)) }
        val matUni2 = fileUniFile(matDir2)
        val findCalls2 = AtomicInteger(0)
        every { matUni2.findFile(done2.name) } answers {
            if (findCalls2.incrementAndGet() == 1) {
                fileUniFile(done2, matUni2)
            } else {
                throw IOException("post-delete-io")
            }
        }
        invokeDelete(matUni2, listOf(done2.name, std2.name), true) shouldBe false
        done2.exists() shouldBe false
        std2.exists() shouldBe true

        // 3. Post-delete AssertionError and CancellationException propagate cleanly.
        val matDir3 = File(root, "mat-3").apply { mkdirs() }
        val done3 = File(matDir3, "003.png.night.done").apply { writeBytes(byteArrayOf(6)) }
        val matUni3 = fileUniFile(matDir3)
        val findCalls3 = AtomicInteger(0)
        every { matUni3.findFile(done3.name) } answers {
            if (findCalls3.incrementAndGet() == 1) {
                fileUniFile(done3, matUni3)
            } else {
                throw AssertionError("fatal-post-delete")
            }
        }
        shouldThrow<AssertionError> {
            invokeDelete(matUni3, listOf(done3.name), true)
        }.message shouldBe "fatal-post-delete"

        val matDir4 = File(root, "mat-4").apply { mkdirs() }
        val done4 = File(matDir4, "004.png.night.done").apply { writeBytes(byteArrayOf(7)) }
        val matUni4 = fileUniFile(matDir4)
        val findCalls4 = AtomicInteger(0)
        every { matUni4.findFile(done4.name) } answers {
            if (findCalls4.incrementAndGet() == 1) {
                fileUniFile(done4, matUni4)
            } else {
                throw CancellationException("cancel-post-delete")
            }
        }
        shouldThrow<CancellationException> {
            invokeDelete(matUni4, listOf(done4.name), true)
        }
    }

    private fun newReaderViewModel(): ReaderViewModel {
        val downloadManager = mockk<DownloadManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow<List<Download>>(emptyList())
        }
        val translationManager = mockk<TranslationManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow<List<TranslationItem>>(emptyList())
            every { isTranslatePaused } returns MutableStateFlow(false)
            every { isNightPaused } returns MutableStateFlow(false)
            every { pausedMangas } returns MutableStateFlow(emptySet())
            every { donePageEvents } returns MutableSharedFlow()
            every { nightChapterDone } returns MutableSharedFlow()
        }
        return ReaderViewModel(
            savedState = SavedStateHandle(),
            sourceManager = mockk<SourceManager>(relaxed = true),
            downloadManager = downloadManager,
            downloadProvider = mockk<DownloadProvider>(relaxed = true),
            imageSaver = mockk<ImageSaver>(relaxed = true),
            readerPreferences = ReaderPreferences(InMemoryPreferenceStore()),
            basePreferences = BasePreferences(mockk<Context>(relaxed = true), InMemoryPreferenceStore()),
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
            trackPreferences = TrackPreferences(InMemoryPreferenceStore()),
            trackChapter = mockk<TrackChapter>(relaxed = true),
            getManga = mockk<GetManga>(relaxed = true),
            getChaptersByMangaId = mockk<GetChaptersByMangaId>(relaxed = true),
            getNextChapters = mockk<GetNextChapters>(relaxed = true),
            upsertHistory = mockk<UpsertHistory>(relaxed = true),
            updateChapter = mockk<UpdateChapter>(relaxed = true),
            setMangaViewerFlags = mockk<SetMangaViewerFlags>(relaxed = true),
            getIncognitoState = mockk<GetIncognitoState>(relaxed = true),
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            translationManager = translationManager,
        )
    }

    private fun newOnlineControllerMock(
        onSelect: (ReaderPage, Boolean, Long) -> Unit = { _, _, _ -> },
    ): OnlineTranslatedPageLoader = mockk<OnlineTranslatedPageLoader>(relaxed = true) {
        every { owner } returns this@mockk
        every { progress } returns MutableStateFlow(null)
        every { isRecycled } returns false
        coEvery { stopAndJoin(any()) } returns 0L
        every { select(any(), any(), any(), any()) } answers {
            onSelect(firstArg(), secondArg(), arg(3))
        }
    }

    private fun setReaderMutableState(vm: ReaderViewModel, state: ReaderViewModel.State) {
        @Suppress("UNCHECKED_CAST")
        val mutableState = readerField("mutableState").get(vm) as MutableStateFlow<ReaderViewModel.State>
        mutableState.value = state
    }

    private fun newOnlinePageSelection(page: ReaderPage, retryVersion: Long, refreshVersion: Long): Any {
        val clazz = ReaderViewModel::class.java.declaredClasses.first { it.simpleName == "OnlinePageSelection" }
        val ctor = clazz.getDeclaredConstructor(
            ReaderPage::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return ctor.newInstance(page, retryVersion, refreshVersion)
    }

    private fun selectedPageOf(selection: Any?): ReaderPage? {
        if (selection == null) return null
        val field = selection.javaClass.getDeclaredField("page").apply { isAccessible = true }
        return field.get(selection) as ReaderPage
    }

    private fun readerField(name: String) = ReaderViewModel::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun engineServiceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun createPageTranslator(engine: TranslationEngineService): PageTranslator {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            provider.set("custom")
            apiBase.set("https://translation.example/v1/")
            model.set("neutral-model")
        }
        return PageTranslator(mockk<Context>(relaxed = true)).apply {
            PageTranslator::class.java.getDeclaredField("translationPreferences").apply { isAccessible = true }
                .set(this, preferences)
            PageTranslator::class.java.getDeclaredField("engineService").apply { isAccessible = true }
                .set(this, engine)
            PageTranslator::class.java.getDeclaredField("statsStore").apply { isAccessible = true }
                .set(this, mockk<TranslationStatsStore>(relaxed = true))
        }
    }

    private fun fileUniFile(file: File, parent: UniFile? = null): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "file"
            every { path } returns file.path
            every { authority } returns ""
            every { this@mockk.toString() } returns file.toURI().toString()
        }
        return mockk(relaxed = true) {
            every { name } returns file.name
            every { filePath } returns file.path
            every { uri } returns fakeUri
            every { parentFile } returns parent
            every { exists() } answers { file.exists() }
            every { isDirectory } answers { file.isDirectory }
            every { isFile } answers { file.isFile }
            every { length() } answers { file.length() }
            every { lastModified() } answers { file.lastModified() }
            every { openInputStream() } answers { file.inputStream() }
            every { openOutputStream() } answers { file.outputStream() }
            every { delete() } answers { file.delete() }
            every { listFiles() } answers {
                file.listFiles()?.map { fileUniFile(it, this@mockk) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.exists() }?.let { fileUniFile(it, this@mockk) }
            }
        }
    }

    private class ReactivePreferenceStore : PreferenceStore {
        private val flows = ConcurrentHashMap<String, MutableStateFlow<Any?>>()

        @Suppress("UNCHECKED_CAST")
        private fun <T> pref(key: String, defaultValue: T): Preference<T> {
            val state = flows.computeIfAbsent(key) { MutableStateFlow(null) } as MutableStateFlow<T?>
            return object : Preference<T> {
                override fun key(): String = key

                override fun get(): T = state.value ?: defaultValue

                override fun set(value: T) {
                    state.value = value
                }

                override fun isSet(): Boolean = state.value != null

                override fun delete() {
                    state.value = null
                }

                override fun defaultValue(): T = defaultValue

                override fun changes(): Flow<T> = state.map { it ?: defaultValue }

                override fun stateIn(scope: CoroutineScope): StateFlow<T> =
                    changes().stateIn(scope, SharingStarted.Eagerly, get())
            }
        }

        override fun getString(key: String, defaultValue: String): Preference<String> = pref(key, defaultValue)

        override fun getLong(key: String, defaultValue: Long): Preference<Long> = pref(key, defaultValue)

        override fun getInt(key: String, defaultValue: Int): Preference<Int> = pref(key, defaultValue)

        override fun getFloat(key: String, defaultValue: Float): Preference<Float> = pref(key, defaultValue)

        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> = pref(key, defaultValue)

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            pref(key, defaultValue)

        override fun <T> getObjectFromString(
            key: String,
            defaultValue: T,
            serializer: (T) -> String,
            deserializer: (String) -> T,
        ): Preference<T> = pref(key, defaultValue)

        override fun <T> getObjectFromInt(
            key: String,
            defaultValue: T,
            serializer: (T) -> Int,
            deserializer: (Int) -> T,
        ): Preference<T> = pref(key, defaultValue)

        override fun <T> getObjectSetFromStringSet(
            key: String,
            defaultValue: Set<T>,
            serializer: (T) -> String,
            deserializer: (String) -> T?,
        ): Preference<Set<T>> = pref(key, defaultValue)

        override fun getAll(): Map<String, *> = flows.mapValues { (_, v) -> v.value }
    }

    companion object {
        @BeforeAll
        @JvmStatic
        fun registerInjektDefaults() {
            if (runCatching { Injekt.get<Application>() }.isFailure) {
                Injekt.addSingleton(mockk<Application>(relaxed = true))
            }
            if (runCatching { Injekt.get<TranslationPreferences>() }.isFailure) {
                Injekt.addSingleton(TranslationPreferences(InMemoryPreferenceStore()))
            }
            if (runCatching { Injekt.get<TranslationEngineService>() }.isFailure) {
                Injekt.addSingleton(
                    mockk<TranslationEngineService>(relaxed = true) {
                        every { loading } returns MutableStateFlow(false)
                    },
                )
            } else {
                val existing = Injekt.get<TranslationEngineService>()
                if (isMockKMock(existing)) {
                    every { existing.loading } returns MutableStateFlow(false)
                }
            }
            if (runCatching { Injekt.get<TranslationStatsStore>() }.isFailure) {
                Injekt.addSingleton(mockk<TranslationStatsStore>(relaxed = true))
            }
        }
    }
}

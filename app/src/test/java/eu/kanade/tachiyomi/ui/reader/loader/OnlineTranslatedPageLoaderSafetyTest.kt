package eu.kanade.tachiyomi.ui.reader.loader

import android.app.Application
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class OnlineTranslatedPageLoaderSafetyTest {

    @Test
    fun `OnlineTranslatedPageLoader runCatchingNonFatal propagates fatal Error and CancellationException`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val root = tempDir.toFile()
            val entryDir = File(root, "a".repeat(64)).apply { mkdirs() }
            val pageFile = File(entryDir, "page.png").apply { writeBytes("neutral-page-bytes".toByteArray()) }
            val fakeUri = mockk<Uri>(relaxed = true)
            val fakeChapterDir = mockk<UniFile>(relaxed = true)
            val fakePageUni = mockk<UniFile>(relaxed = true) {
                every { name } returns "page.png"
            }
            val entry = mockk<OnlinePageCache.Entry>(relaxed = true) {
                every { directory } returns entryDir
                every { page } returns pageFile
                every { chapterDir } returns fakeChapterDir
                every { this@mockk.pageFile } returns fakePageUni
                every { uri } returns fakeUri
            }
            val lease = mockk<OnlinePageCache.Lease>(relaxed = true) {
                every { this@mockk.entry } returns entry
            }

            val readerChapter = ReaderChapter(Chapter.create().copy(id = 10L, mangaId = 1L, url = "/ch/1"))
            val manga = Manga.create().copy(id = 1L, source = 99L, url = "/m/1", title = "Book")
            val page = ReaderPage(0, url = "/p/0").apply {
                chapter = readerChapter
                status = Page.State.Ready
            }

            val delegateLoadEntered = CompletableDeferred<Unit>()
            val delegate = mockk<HttpPageLoader>(relaxed = true) {
                coEvery { getPages() } returns listOf(page)
                every { ensureCached(page) } returns true
                coEvery { loadPage(any()) } coAnswers {
                    delegateLoadEntered.complete(Unit)
                    awaitCancellation()
                }
            }
            val cache = mockk<OnlinePageCache>(relaxed = true) {
                every { exists(entry) } returns true
                coEvery { capture(any(), any()) } returns lease
                every { retain(entry, any()) } returns lease
                every { reserveProcessing(entry) } returns Closeable {}
                every { invalidateCompletion(entry) } just Runs
                every { recordCompletion(entry) } just Runs
                every { trim() } just Runs
            }

            val loader = OnlineTranslatedPageLoader(
                delegate = delegate,
                chapter = readerChapter,
                manga = manga,
                context = mockk<Context>(relaxed = true),
                cache = cache,
                translate = {
                    PageTranslator.SinglePageOutcome(
                        result = PageTranslator.SinglePageResult.TRANSLATED,
                        displayChanged = false,
                    )
                },
            )
            val scopeField = OnlineTranslatedPageLoader::class.java.getDeclaredField("scope").apply {
                isAccessible = true
            }
            val originalScope = scopeField.get(loader) as CoroutineScope
            val uncaught = AtomicReference<CompletableDeferred<Throwable>?>(null)
            val handler = CoroutineExceptionHandler { _, throwable ->
                uncaught.get()?.complete(throwable)
            }
            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            scopeField.set(loader, testScope)

            try {
                loader.getPages()
                loader.select(page, translate = false)
                withTimeout(5_000) {
                    while (loader.resolvePage(page) == null) delay(10)
                }
                loader.stopAndJoin(keepSelection = true)

                // Site 1 (loadPage) & Site 2 (retainPage): fatal Error propagates, delegate.loadPage is NOT called.
                every { cache.retain(entry, any()) } throws AssertionError("fatal-retain")
                shouldThrow<AssertionError> { loader.loadPage(page) }.message shouldBe "fatal-retain"
                shouldThrow<AssertionError> { loader.retainPage(page) }.message shouldBe "fatal-retain"
                coVerify(exactly = 0) { delegate.loadPage(any()) }

                // Site 1 & Site 2: CancellationException propagates, delegate.loadPage is NOT called.
                every { cache.retain(entry, any()) } throws CancellationException("cancel-retain")
                shouldThrow<CancellationException> { loader.loadPage(page) }
                shouldThrow<CancellationException> { loader.retainPage(page) }
                coVerify(exactly = 0) { delegate.loadPage(any()) }

                // Site 1 & Site 2 control: IllegalStateException (evicted) returns null / falls back to delegate.
                every { cache.retain(entry, any()) } throws IllegalStateException("evicted")
                loader.retainPage(page) shouldBe null
                val fallbackJob = launch { loader.loadPage(page) }
                withTimeout(5_000) { delegateLoadEntered.await() }
                fallbackJob.cancel()
                fallbackJob.join()
                coVerify(exactly = 1) { delegate.loadPage(page) }

                // Re-capture after loadPage evicted the expired entry.
                page.status = Page.State.Ready
                every { cache.retain(entry, any()) } returns lease
                loader.select(page, translate = false, explicitRetry = true)
                withTimeout(5_000) {
                    while (loader.resolvePage(page) == null) delay(10)
                }
                loader.stopAndJoin(keepSelection = true)

                // Site 3 (withPageOperation): recordCompletion fatal Error & CancellationException propagate.
                every { cache.recordCompletion(entry) } throws AssertionError("fatal-op-record")
                shouldThrow<AssertionError> { loader.withPageOperation(page) { true } }.message shouldBe
                    "fatal-op-record"

                every { cache.recordCompletion(entry) } throws CancellationException("cancel-op-record")
                shouldThrow<CancellationException> { loader.withPageOperation(page) { true } }

                // Site 3 control: non-fatal IllegalStateException is absorbed.
                every { cache.recordCompletion(entry) } throws IllegalStateException("non-fatal-record")
                loader.withPageOperation(page) { true } shouldBe true

                // Site 4 (processLocked recordCompletion): fatal AssertionError propagates to scope handler.
                val recordFailure = CompletableDeferred<Throwable>()
                uncaught.set(recordFailure)
                every { cache.recordCompletion(entry) } throws AssertionError("fatal-process-record")
                every { cache.trim() } just Runs
                loader.select(page, translate = true, explicitRetry = true, retryVersion = 1L)
                val recordThrown = withTimeout(5_000) { recordFailure.await() }
                (recordThrown is AssertionError) shouldBe true
                recordThrown.message shouldBe "fatal-process-record"
                loader.stopAndJoin(keepSelection = true)

                // Site 5 (processLocked finally trim): fatal AssertionError propagates to scope handler.
                val trimFailure = CompletableDeferred<Throwable>()
                uncaught.set(trimFailure)
                every { cache.recordCompletion(entry) } just Runs
                every { cache.trim() } throws AssertionError("fatal-process-trim")
                loader.select(page, translate = true, explicitRetry = true, retryVersion = 2L)
                val trimThrown = withTimeout(5_000) { trimFailure.await() }
                (trimThrown is AssertionError) shouldBe true
                trimThrown.message shouldBe "fatal-process-trim"
                loader.stopAndJoin(keepSelection = true)

                // Site 4 & 5 control: IllegalStateException recovers and reaches Stage.FINISHED.
                val controlFailure = CompletableDeferred<Throwable>()
                uncaught.set(controlFailure)
                every { cache.recordCompletion(entry) } throws IllegalStateException("non-fatal-record")
                every { cache.trim() } throws IllegalStateException("non-fatal-trim")
                loader.select(page, translate = true, explicitRetry = true, retryVersion = 3L)
                val finished = withTimeout(5_000) {
                    loader.progress.first {
                        it?.retryVersion == 3L && it.stage == OnlineTranslatedPageLoader.Stage.FINISHED
                    }
                }
                finished?.result shouldBe PageTranslator.SinglePageResult.TRANSLATED
                controlFailure.isCompleted shouldBe false
            } finally {
                loader.recycle()
                originalScope.cancel()
                testScope.cancel()
            }
        } finally {
            Dispatchers.resetMain()
            mainDispatcher.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun `InsertPage loadPage and retryPage mutate status and reload on Main thread`(): Unit = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val readerChapter = ReaderChapter(Chapter.create().copy(id = 20L, mangaId = 2L, url = "/ch/2"))
            val manga = Manga.create().copy(id = 2L, source = 99L, url = "/m/2", title = "SplitBook")
            val parent = ReaderPage(0, url = "/p/0").apply {
                chapter = readerChapter
                status = Page.State.LoadPage
            }
            val split = InsertPage(parent).apply {
                status = Page.State.Queue
            }

            val delegateLoadEntered = CompletableDeferred<Unit>()
            val delegateRetryEntered = CompletableDeferred<Unit>()
            val delegate = mockk<HttpPageLoader>(relaxed = true) {
                coEvery { loadPage(parent) } coAnswers {
                    delegateLoadEntered.complete(Unit)
                    awaitCancellation()
                }
                every { retryPage(parent) } answers {
                    delegateRetryEntered.complete(Unit)
                }
            }
            val cache = mockk<OnlinePageCache>(relaxed = true) {
                every { exists(any()) } returns false
            }
            val loader = OnlineTranslatedPageLoader(
                delegate = delegate,
                chapter = readerChapter,
                manga = manga,
                context = mockk<Context>(relaxed = true),
                cache = cache,
            )

            try {
                // 1. loadPage(split) invoked on Dispatchers.IO must update split.status & split.reload() on Main.
                val loadStatusThread = CompletableDeferred<String>()
                val loadReloadThread = CompletableDeferred<String>()
                val loadStatusCollector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    split.statusFlow.drop(1).collect { state ->
                        if (state == Page.State.Ready) loadStatusThread.complete(Thread.currentThread().name)
                    }
                }
                val loadReloadCollector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    split.reloadFlow.drop(1).collect {
                        loadReloadThread.complete(Thread.currentThread().name)
                    }
                }
                val loadJob = launch(Dispatchers.IO) { loader.loadPage(split) }
                try {
                    withTimeout(5_000) { delegateLoadEntered.await() }
                    withTimeout(5_000) {
                        while (split.status != Page.State.LoadPage) delay(10)
                    }
                    withContext(Dispatchers.IO) { parent.status = Page.State.Ready }
                    withTimeout(5_000) { loadStatusThread.await() }.startsWith("test-main") shouldBe true
                    withTimeout(5_000) { loadReloadThread.await() }.startsWith("test-main") shouldBe true
                } finally {
                    loadJob.cancel()
                    loadStatusCollector.cancel()
                    loadReloadCollector.cancel()
                }

                // 2. retryPage(split) cache-miss callback must update split.status & split.reload() on Main.
                val retryStatusThread = CompletableDeferred<String>()
                val retryReloadThread = CompletableDeferred<String>()
                val retryStatusCollector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    split.statusFlow.drop(1).collect { state ->
                        if (state == Page.State.Ready) retryStatusThread.complete(Thread.currentThread().name)
                    }
                }
                val retryReloadCollector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    split.reloadFlow.drop(1).collect {
                        retryReloadThread.complete(Thread.currentThread().name)
                    }
                }
                try {
                    withContext(mainDispatcher) { loader.retryPage(split) }
                    withTimeout(5_000) { delegateRetryEntered.await() }
                    withContext(Dispatchers.IO) { parent.status = Page.State.Ready }
                    withTimeout(5_000) { retryStatusThread.await() }.startsWith("test-main") shouldBe true
                    withTimeout(5_000) { retryReloadThread.await() }.startsWith("test-main") shouldBe true
                } finally {
                    retryStatusCollector.cancel()
                    retryReloadCollector.cancel()
                }
            } finally {
                loader.recycle()
            }
        } finally {
            Dispatchers.resetMain()
            mainDispatcher.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun `OnlinePageCache exists and canEvict propagate fatal Error and CancellationException`(
        @TempDir tempDir: Path,
    ) {
        val cacheDir = tempDir.toFile().canonicalFile
        val context = mockk<Context>(relaxed = true) {
            every { this@mockk.cacheDir } returns cacheDir
        }
        val cacheRoot = File(cacheDir, "online-reader-pages-v1")
        val mockTranslator = mockk<PageTranslator>(relaxed = true)
        val cache = spyk(OnlinePageCache(context), recordPrivateCalls = true)
        OnlinePageCache::class.java.getDeclaredField("translator\$delegate").apply {
            isAccessible = true
            set(cache, lazyOf(mockTranslator))
        }

        // 1. exists(): fatal AssertionError and CancellationException propagate; invalid path returns false.
        val errorEntry = mockk<OnlinePageCache.Entry>(relaxed = true) {
            every { directory } throws AssertionError("fatal-exists")
        }
        shouldThrow<AssertionError> { cache.exists(errorEntry) }.message shouldBe "fatal-exists"

        val cancelEntry = mockk<OnlinePageCache.Entry>(relaxed = true) {
            every { directory } throws CancellationException("cancel-exists")
        }
        shouldThrow<CancellationException> { cache.exists(cancelEntry) }

        val invalidEntry = mockk<OnlinePageCache.Entry>(relaxed = true) {
            every { directory } returns File(cacheRoot, "not-hex-name")
        }
        cache.exists(invalidEntry) shouldBe false

        // 2. canEvict(): invoke private method via reflection helper.
        val canEvictMethod = OnlinePageCache::class.java.getDeclaredMethod("canEvict", File::class.java).apply {
            isAccessible = true
        }
        fun invokeCanEvict(dir: File): Boolean = try {
            canEvictMethod.invoke(cache, dir) as Boolean
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

        val entryDir = File(cacheRoot, "b".repeat(64)).apply { mkdirs() }
        File(entryDir, ".yakuyomi").mkdirs()
        val pageFile = File(entryDir, "page.png").apply { writeBytes("sample-page".toByteArray()) }
        val fakeEntry = mockk<OnlinePageCache.Entry>(relaxed = true) {
            every { directory } returns entryDir
            every { page } returns pageFile
            every { chapterDir } returns mockk<UniFile>(relaxed = true)
            every { identity } returns "c".repeat(64)
            every { sourceSha256 } returns "d".repeat(64)
            every { sourceBytes } returns 11L
        }

        // Corrupt/missing origin.json control on unstubbed readEntry returns false.
        invokeCanEvict(entryDir) shouldBe false

        // Outer canEvict: AssertionError & CancellationException from translator.canDiscardOnlinePage propagate.
        every { cache["readEntry"](entryDir) } returns fakeEntry
        every {
            mockTranslator.canDiscardOnlinePage(any(), any(), any(), any(), any())
        } throws AssertionError("fatal-discard")
        shouldThrow<AssertionError> { invokeCanEvict(entryDir) }.message shouldBe "fatal-discard"

        every {
            mockTranslator.canDiscardOnlinePage(any(), any(), any(), any(), any())
        } throws CancellationException("cancel-discard")
        shouldThrow<CancellationException> { invokeCanEvict(entryDir) }

        // Inner completed.json proof block: AssertionError & CancellationException propagate; corrupt returns false.
        val proofFile = File(entryDir, "completed.json").apply { writeText("{corrupt-json") }
        every { cache["requireRegular"](proofFile) } throws AssertionError("fatal-proof")
        shouldThrow<AssertionError> { invokeCanEvict(entryDir) }.message shouldBe "fatal-proof"

        every { cache["requireRegular"](proofFile) } throws CancellationException("cancel-proof")
        shouldThrow<CancellationException> { invokeCanEvict(entryDir) }

        every { cache["requireRegular"](proofFile) } throws IllegalStateException("corrupt-proof")
        invokeCanEvict(entryDir) shouldBe false
    }

    @Test
    fun `TranslatingPageLoader donePageEvents recovers from IOException and propagates Error and Cancellation`(): Unit =
        runBlocking<Unit> {
            val chapter = Chapter.create().copy(id = 77L, mangaId = 11L, name = "Ch 1", url = "ch-1")
            val manga = Manga.create().copy(id = 11L, title = "Book")

            // 1. IOException recovers and subsequent event reloads; AssertionError propagates & stops observerJob.
            run {
                val readerChapter = ReaderChapter(chapter)
                val pageUri = mockk<Uri>(relaxed = true)
                val page = ReaderPage(0).apply {
                    this.chapter = readerChapter
                    uri = pageUri
                }
                val pageUni = mockk<UniFile>(relaxed = true) {
                    every { name } returns "001.jpg"
                    every { uri } returns pageUri
                    every { isFile } returns true
                }
                val findCalls = AtomicInteger(0)
                val chapterDir = mockk<UniFile>(relaxed = true) {
                    every { isDirectory } returns true
                    every { listFiles() } returns arrayOf(pageUni)
                    every { findFile("001.jpg") } answers {
                        when (findCalls.incrementAndGet()) {
                            1 -> throw IOException("transient-saf-error")
                            2 -> pageUni
                            else -> throw AssertionError("fatal-saf-error")
                        }
                    }
                }
                val doneEvents = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 8)
                val translationManager = mockk<TranslationManager>(relaxed = true) {
                    every { queueState } returns MutableStateFlow<List<TranslationItem>>(emptyList())
                    every { donePageEvents } returns doneEvents
                    every { liveInpaintMethod() } returns "auto_whole"
                }
                val downloadProvider = mockk<DownloadProvider>(relaxed = true) {
                    every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns chapterDir
                }
                val delegate = mockk<PageLoader>(relaxed = true) { every { isLocal } returns true }
                val loader = TranslatingPageLoader(
                    delegate = delegate,
                    chapter = readerChapter,
                    manga = manga,
                    source = mockk<Source>(relaxed = true),
                    downloadProvider = downloadProvider,
                    translationManager = translationManager,
                )
                val scopeField = TranslatingPageLoader::class.java.getDeclaredField("scope").apply {
                    isAccessible = true
                }
                val originalScope = scopeField.get(loader) as CoroutineScope
                val uncaught = CompletableDeferred<Throwable>()
                val testScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.complete(t) },
                )
                scopeField.set(loader, testScope)
                val mockTranslator = mockk<PageTranslator>(relaxed = true) {
                    every { pageDisplayState(any(), any()) } returns PageTranslator.PageDisplayState(
                        displayable = false,
                        complete = false,
                    )
                    every { isPageTranslated(any(), any()) } returns true
                }
                TranslatingPageLoader::class.java.getDeclaredField("pageTranslator").apply {
                    isAccessible = true
                    set(loader, mockTranslator)
                }

                try {
                    loader.loadPage(page)
                    withTimeout(5_000) { doneEvents.subscriptionCount.first { it > 0 } }
                    val trackedField = TranslatingPageLoader::class.java.getDeclaredField("tracked").apply {
                        isAccessible = true
                    }

                    @Suppress("UNCHECKED_CAST")
                    val tracked = trackedField.get(loader) as MutableMap<Int, ReaderPage>
                    withTimeout(5_000) {
                        while (synchronized(tracked) { 0 !in tracked }) delay(10)
                    }

                    val observerJobField = TranslatingPageLoader::class.java.getDeclaredField("observerJob").apply {
                        isAccessible = true
                    }
                    val observerJob = observerJobField.get(loader) as Job

                    // Call 1 throws IOException -> recovered, observer stays active, page not reloaded yet.
                    doneEvents.emit(77L to "001.jpg")
                    withTimeout(5_000) {
                        while (findCalls.get() < 1) delay(10)
                    }
                    observerJob.isActive shouldBe true
                    page.reloadFlow.value shouldBe 0

                    // Call 2 returns pageUni -> reloads tracked page cleanly.
                    doneEvents.emit(77L to "001.jpg")
                    withTimeout(5_000) { page.reloadFlow.first { it > 0 } }
                    observerJob.isActive shouldBe true

                    // Call 3 throws AssertionError -> propagates and terminates observerJob.
                    doneEvents.emit(77L to "001.jpg")
                    val thrown = withTimeout(5_000) { uncaught.await() }
                    (thrown is AssertionError) shouldBe true
                    thrown.message shouldBe "fatal-saf-error"
                    withTimeout(5_000) { observerJob.join() }
                    observerJob.isActive shouldBe false
                } finally {
                    loader.recycle()
                    originalScope.cancel()
                    testScope.cancel()
                }
            }

            // 2. CancellationException from dir.findFile cancels observerJob cleanly without looping.
            run {
                val readerChapter = ReaderChapter(chapter)
                val chapterDir = mockk<UniFile>(relaxed = true) {
                    every { isDirectory } returns true
                    every { findFile("001.jpg") } throws CancellationException("cancel-saf")
                }
                val doneEvents = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 4)
                val translationManager = mockk<TranslationManager>(relaxed = true) {
                    every { queueState } returns MutableStateFlow<List<TranslationItem>>(emptyList())
                    every { donePageEvents } returns doneEvents
                    every { liveInpaintMethod() } returns "auto_whole"
                }
                val downloadProvider = mockk<DownloadProvider>(relaxed = true) {
                    every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns chapterDir
                }
                val loader = TranslatingPageLoader(
                    delegate = mockk<PageLoader>(relaxed = true) { every { isLocal } returns true },
                    chapter = readerChapter,
                    manga = manga,
                    source = mockk<Source>(relaxed = true),
                    downloadProvider = downloadProvider,
                    translationManager = translationManager,
                )
                val scopeField = TranslatingPageLoader::class.java.getDeclaredField("scope").apply {
                    isAccessible = true
                }
                val originalScope = scopeField.get(loader) as CoroutineScope
                val uncaught = CompletableDeferred<Throwable>()
                val testScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.complete(t) },
                )
                scopeField.set(loader, testScope)
                try {
                    loader.onActivated()
                    withTimeout(5_000) { doneEvents.subscriptionCount.first { it > 0 } }
                    val observerJobField = TranslatingPageLoader::class.java.getDeclaredField("observerJob").apply {
                        isAccessible = true
                    }
                    val observerJob = observerJobField.get(loader) as Job

                    doneEvents.emit(77L to "001.jpg")
                    withTimeout(5_000) { observerJob.join() }
                    observerJob.isCancelled shouldBe true
                    uncaught.isCompleted shouldBe false
                } finally {
                    loader.recycle()
                    originalScope.cancel()
                    testScope.cancel()
                }
            }
        }

    @Test
    fun `OnlineTranslatedPageLoader caches and replays TOO_LARGE after TooManyPixels`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-too-large-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val root = tempDir.toFile()
            fun fakeEntry(tag: String): Triple<OnlinePageCache.Entry, OnlinePageCache.Lease, UniFile> {
                val dir = File(root, tag.repeat(64)).apply { mkdirs() }
                val pageFile = File(dir, "page.png").apply { writeBytes("neutral-page-$tag".toByteArray()) }
                val uri = mockk<Uri>(relaxed = true)
                val chapterDir = mockk<UniFile>(relaxed = true)
                val uniPage = mockk<UniFile>(relaxed = true) { every { name } returns "page.png" }
                val entry = mockk<OnlinePageCache.Entry>(relaxed = true) {
                    every { directory } returns dir
                    every { page } returns pageFile
                    every { this@mockk.chapterDir } returns chapterDir
                    every { this@mockk.pageFile } returns uniPage
                    every { this@mockk.uri } returns uri
                }
                val lease = mockk<OnlinePageCache.Lease>(relaxed = true) {
                    every { this@mockk.entry } returns entry
                }
                return Triple(entry, lease, uniPage)
            }

            val (entry0, lease0, uniPage0) = fakeEntry("a")
            val (entry1, lease1, _) = fakeEntry("b")

            val readerChapter = ReaderChapter(Chapter.create().copy(id = 11L, mangaId = 1L, url = "/ch/11"))
            val manga = Manga.create().copy(id = 1L, source = 99L, url = "/m/1", title = "Book")
            val page0 = ReaderPage(0, url = "/p/0").apply {
                chapter = readerChapter
                status = Page.State.Ready
            }
            val page1 = ReaderPage(1, url = "/p/1").apply {
                chapter = readerChapter
                status = Page.State.Ready
            }

            val delegate = mockk<HttpPageLoader>(relaxed = true) {
                coEvery { getPages() } returns listOf(page0, page1)
                every { ensureCached(any()) } returns true
            }
            val captureCount = AtomicInteger(0)
            val cache = mockk<OnlinePageCache>(relaxed = true) {
                every { exists(entry0) } returns true
                every { exists(entry1) } returns true
                coEvery { capture(any(), any()) } answers {
                    if (captureCount.getAndIncrement() == 0) lease0 else lease1
                }
                every { retain(entry0, any()) } returns lease0
                every { retain(entry1, any()) } returns lease1
                every { reserveProcessing(any()) } returns Closeable {}
                every { invalidateCompletion(any()) } just Runs
                every { recordCompletion(any()) } just Runs
                every { trim() } just Runs
            }

            val translateCalls = mutableListOf<Int>()
            val loader = OnlineTranslatedPageLoader(
                delegate = delegate,
                chapter = readerChapter,
                manga = manga,
                context = mockk<Context>(relaxed = true),
                cache = cache,
                translate = { stored ->
                    if (stored.pageFile === uniPage0) {
                        translateCalls += 0
                        throw OnlinePageCache.TooManyPixels()
                    } else {
                        translateCalls += 1
                        PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.SKIPPED, false)
                    }
                },
            )
            val scopeField = OnlineTranslatedPageLoader::class.java.getDeclaredField("scope").apply {
                isAccessible = true
            }
            val originalScope = scopeField.get(loader) as CoroutineScope
            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scopeField.set(loader, testScope)

            try {
                loader.getPages()
                loader.select(page0, translate = true, explicitRetry = true, retryVersion = 1L)
                val firstFailed = withTimeout(5_000) {
                    loader.progress.first {
                        it?.retryVersion == 1L && it.stage == OnlineTranslatedPageLoader.Stage.FAILED
                    }
                }
                firstFailed?.result shouldBe PageTranslator.SinglePageResult.TOO_LARGE
                firstFailed?.failureCode shouldBe null

                loader.select(page1, translate = true, explicitRetry = false, retryVersion = 0L)
                val neighbor = withTimeout(5_000) {
                    loader.progress.first {
                        it?.pageIndex == 1 && it.stage == OnlineTranslatedPageLoader.Stage.FINISHED
                    }
                }
                neighbor?.result shouldBe PageTranslator.SinglePageResult.SKIPPED

                loader.select(page0, translate = true, explicitRetry = false, retryVersion = 2L)
                val replayed = withTimeout(5_000) {
                    loader.progress.first {
                        it?.retryVersion == 2L && it.stage == OnlineTranslatedPageLoader.Stage.FAILED
                    }
                }
                replayed?.result shouldBe PageTranslator.SinglePageResult.TOO_LARGE
                replayed?.failureCode shouldBe null
                translateCalls shouldBe listOf(0, 1)
            } finally {
                loader.recycle()
                originalScope.cancel()
                testScope.cancel()
            }
        } finally {
            Dispatchers.resetMain()
            mainDispatcher.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun `OnlinePageCache concurrent constructors on fresh directory succeed`(@TempDir tempDir: Path) {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempDir.toFile()
        }
        val threadCount = 8
        val gate = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failures = CopyOnWriteArrayList<Throwable>()
        val workers = List(threadCount) {
            Thread {
                try {
                    gate.await()
                    OnlinePageCache(context)
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        }
        gate.countDown()
        done.await(10, TimeUnit.SECONDS) shouldBe true
        workers.forEach { it.join(1_000) }
        failures shouldBe emptyList()
        File(tempDir.toFile(), "online-reader-pages-v1").isDirectory shouldBe true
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
                Injekt.addSingleton(mockk<TranslationEngineService>(relaxed = true))
            }
            if (runCatching { Injekt.get<TranslationStatsStore>() }.isFailure) {
                Injekt.addSingleton(mockk<TranslationStatsStore>(relaxed = true))
            }
        }
    }
}

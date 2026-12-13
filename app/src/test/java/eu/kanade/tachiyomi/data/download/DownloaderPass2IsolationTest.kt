package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.model.DownloadFailure
import eu.kanade.tachiyomi.data.download.model.DownloadFailureCode
import eu.kanade.tachiyomi.data.translation.PendingTranslationDispatch
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
class DownloaderPass2IsolationTest {

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `parallel source failure before inner try isolates healthy sibling source`() = runBlocking {
        val sourceA = mockk<HttpSource>(relaxed = true) {
            every { id } returns 1L
            every { name } returns "Source A"
        }
        val sourceB = mockk<HttpSource>(relaxed = true) {
            every { id } returns 2L
            every { name } returns "Source B"
        }
        val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
        val mangaB = Manga.create().copy(id = 20L, source = 2L, title = "Manga B")
        val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
        val chB = Chapter.create().copy(id = 201L, mangaId = 20L, name = "Ch B", url = "/b/1")

        val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
        val mangaDirB = fakeUniFile("Manga B", "file:///dl/SourceB/MangaB")
        val tmpDirB = fakeUniFile("ChB_tmp", "file:///dl/SourceB/MangaB/ChB_tmp")
        every { mangaDirB.createDirectory("Ch B_tmp") } returns tmpDirB

        val sourceBDownloading = CountDownLatch(1)
        val releaseSourceB = CompletableDeferred<Unit>()
        val sourceBCancelled = AtomicBoolean(false)

        coEvery { sourceB.getPageList(any()) } returns listOf(Page(0, url = "/b/p0"))
        coEvery { sourceB.getImageUrl(any()) } coAnswers {
            sourceBDownloading.countDown()
            try {
                releaseSourceB.await()
            } catch (e: CancellationException) {
                sourceBCancelled.set(true)
                throw e
            }
            throw IOException("finish test cleanly")
        }

        val provider = mockProvider {
            every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
            every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
            every { getMangaDir("Manga B", sourceB) } returns Result.success(mangaDirB)
            every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
            every { getChapterDirName("Ch B", any(), any(), any()) } returns "Ch B"
        }

        val downloader = newDownloader(
            sources = mapOf(1L to sourceA, 2L to sourceB),
            provider = provider,
            parallelSourceLimit = MutableStateFlow(2),
            availableStorageSpace = { dir ->
                if (dir === mangaDirA) {
                    assertTrue(sourceBDownloading.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("storage probe exploded")
                }
                1_000_000_000L
            },
        )
        try {
            downloader.awaitInitialization()
            downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
            downloader.queueChapters(mangaB, listOf(chB), autoStart = false)
            val dlA = downloader.queueState.value.first { it.chapter.id == chA.id }
            val dlB = downloader.queueState.value.first { it.chapter.id == chB.id }

            assertTrue(downloader.start(retryErrors = true))
            awaitCondition { dlA.status == Download.State.ERROR }
            delay(50)

            assertNotNull(dlA.failure)
            assertFalse(sourceBCancelled.get())
            assertEquals(Download.State.DOWNLOADING, dlB.status)
            assertTrue(downloader.isRunning)

            releaseSourceB.complete(Unit)
            awaitCondition { !downloader.isRunning }
            assertFalse(sourceBCancelled.get())
        } finally {
            releaseSourceB.complete(Unit)
            downloader.stop()
        }
    }

    @Test
    fun `fatal Error in downloadChapter propagates to workerSession failures`() = runBlocking {
        val sourceA = mockk<HttpSource>(relaxed = true) {
            every { id } returns 1L
            every { name } returns "Source A"
        }
        val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
        val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
        val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
        val fatalError = AssertionError("simulated fatal jvm error")

        val provider = mockProvider {
            every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
            every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
            every { getChapterDirName("Ch A", any(), any(), any()) } throws fatalError
        }

        val downloader = newDownloader(
            sources = mapOf(1L to sourceA),
            provider = provider,
            parallelSourceLimit = MutableStateFlow(1),
        )
        val parentJob = Job()
        try {
            downloader.awaitInitialization()
            downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
            val session = requireNotNull(downloader.claimWorker(UUID.randomUUID(), 0, parentJob))
            assertTrue(downloader.startWorker(session, retryErrors = true) { null })
            downloader.awaitWorker(session)
            val thrown = assertThrows(AssertionError::class.java) {
                runBlocking { downloader.finishWorker(session) }
            }
            assertEquals(fatalError::class.java, thrown::class.java)
            assertEquals(fatalError.message, thrown.message)
        } finally {
            parentJob.cancel()
            downloader.stop()
        }
    }

    @Test
    fun `benign stop resets downloading chapter to QUEUE instead of ERROR`() = runBlocking {
        val sourceA = mockk<HttpSource>(relaxed = true) {
            every { id } returns 1L
            every { name } returns "Source A"
        }
        val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
        val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
        val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
        val tmpDirA = fakeUniFile("Ch A_tmp", "file:///dl/SourceA/MangaA/ChA_tmp")
        every { mangaDirA.createDirectory("Ch A_tmp") } returns tmpDirA

        val enteredDownload = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coEvery { sourceA.getPageList(any()) } returns listOf(Page(0, url = "/a/p0"))
        coEvery { sourceA.getImageUrl(any()) } coAnswers {
            enteredDownload.complete(Unit)
            gate.await()
            throw IOException("done")
        }

        val provider = mockProvider {
            every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
            every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
            every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
        }

        val downloader = newDownloader(
            sources = mapOf(1L to sourceA),
            provider = provider,
            parallelSourceLimit = MutableStateFlow(1),
        )
        try {
            downloader.awaitInitialization()
            downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
            val dlA = downloader.queueState.value.single()

            assertTrue(downloader.start(retryErrors = true))
            enteredDownload.await()
            awaitCondition { dlA.status == Download.State.DOWNLOADING }

            downloader.stop(reason = null)
            assertEquals(Download.State.QUEUE, dlA.status)
            assertNull(dlA.failure)
        } finally {
            gate.complete(Unit)
            downloader.stop()
        }
    }

    @Test
    fun `activeDownloadsFlow displacement resets displaced DOWNLOADING chapter to QUEUE`() = runBlocking {
        val sourceA = mockk<HttpSource>(relaxed = true) {
            every { id } returns 1L
            every { name } returns "Source A"
        }
        val sourceB = mockk<HttpSource>(relaxed = true) {
            every { id } returns 2L
            every { name } returns "Source B"
        }
        val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
        val mangaB = Manga.create().copy(id = 20L, source = 2L, title = "Manga B")
        val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
        val chB = Chapter.create().copy(id = 201L, mangaId = 20L, name = "Ch B", url = "/b/1")

        val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
        val tmpDirA = fakeUniFile("Ch A_tmp", "file:///dl/SourceA/MangaA/ChA_tmp")
        every { mangaDirA.createDirectory("Ch A_tmp") } returns tmpDirA
        val mangaDirB = fakeUniFile("Manga B", "file:///dl/SourceB/MangaB")
        val tmpDirB = fakeUniFile("Ch B_tmp", "file:///dl/SourceB/MangaB/ChB_tmp")
        every { mangaDirB.createDirectory("Ch B_tmp") } returns tmpDirB

        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        coEvery { sourceA.getPageList(any()) } returns listOf(Page(0, url = "/a/p0"))
        coEvery { sourceA.getImageUrl(any()) } coAnswers {
            gateA.await()
            throw IOException("done A")
        }
        coEvery { sourceB.getPageList(any()) } returns listOf(Page(0, url = "/b/p0"))
        coEvery { sourceB.getImageUrl(any()) } coAnswers {
            gateB.await()
            throw IOException("done B")
        }

        val provider = mockProvider {
            every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
            every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
            every { getMangaDir("Manga B", sourceB) } returns Result.success(mangaDirB)
            every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
            every { getChapterDirName("Ch B", any(), any(), any()) } returns "Ch B"
        }

        val parallelLimit = MutableStateFlow(2)
        val downloader = newDownloader(
            sources = mapOf(1L to sourceA, 2L to sourceB),
            provider = provider,
            parallelSourceLimit = parallelLimit,
        )
        try {
            downloader.awaitInitialization()
            downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
            downloader.queueChapters(mangaB, listOf(chB), autoStart = false)
            val dlA = downloader.queueState.value.first { it.chapter.id == chA.id }
            val dlB = downloader.queueState.value.first { it.chapter.id == chB.id }

            assertTrue(downloader.start(retryErrors = true))
            awaitCondition {
                dlA.status == Download.State.DOWNLOADING && dlB.status == Download.State.DOWNLOADING
            }

            parallelLimit.value = 1
            awaitCondition { dlB.status == Download.State.QUEUE }
            assertEquals(Download.State.DOWNLOADING, dlA.status)
            assertEquals(Download.State.QUEUE, dlB.status)
        } finally {
            gateA.complete(Unit)
            gateB.complete(Unit)
            downloader.stop()
        }
    }

    @Test
    fun `startDownloadNow on ERROR resets empty pages clears dispatch and paused flags and cancels notification`() =
        runBlocking {
            val sourceA = mockk<HttpSource>(relaxed = true) {
                every { id } returns 1L
                every { name } returns "Source A"
            }
            val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
            val ch1 = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch 1", url = "/a/1")
            val ch2 = Chapter.create().copy(id = 102L, mangaId = 10L, name = "Ch 2", url = "/a/2")
            val provider = mockProvider {
                every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
            }

            val downloader = newDownloader(
                sources = mapOf(1L to sourceA),
                provider = provider,
            )
            downloader.awaitInitialization()
            downloader.queueChapters(mangaA, listOf(ch1, ch2), autoStart = false)
            val dl1 = downloader.queueState.value.first { it.chapter.id == ch1.id }
            val dl2 = downloader.queueState.value.first { it.chapter.id == ch2.id }
            dl1.pages = emptyList()
            dl1.failWith(DownloadFailure(DownloadFailureCode.NO_PAGES))
            dl2.failWith(DownloadFailure(DownloadFailureCode.NETWORK))
            downloader.isPaused = true

            val dispatch = PendingTranslationDispatch(trackDownloadCancellation = true)
            dispatch.cancel(ch1.id, hasPending = { true }) {}

            val startedRetryFlags = mutableListOf<Boolean>()
            val errorNotifCancelled = AtomicInteger(0)
            val manager = newDownloadManager(
                downloader = downloader,
                provider = provider,
                startDownloadJob = { startedRetryFlags += it },
                cancelErrorNotification = { errorNotifCancelled.incrementAndGet() },
            )

            manager.startDownloadNow(ch1.id)

            assertEquals(Download.State.QUEUE, dl1.status)
            assertNull(dl1.pages)
            assertFalse(downloader.isPaused)
            assertEquals(
                PendingTranslationDispatch.Outcome.ENQUEUED,
                dispatch.onDownloadedOutcome(ch1.id) { true },
            )
            assertEquals(0, errorNotifCancelled.get())
            assertEquals(listOf(false), startedRetryFlags)

            manager.startDownloadNow(ch2.id)

            assertEquals(Download.State.QUEUE, dl2.status)
            assertEquals(1, errorNotifCancelled.get())
            assertEquals(listOf(false, false), startedRetryFlags)
        }

    @Test
    fun `cold-start retryAllFailedDownloads while initialization pending schedules retryErrors true`() = runBlocking {
        val isInitialized = MutableStateFlow(false)
        val provider = mockProvider()
        val downloader = newDownloader(
            sources = emptyMap(),
            provider = provider,
            isInitialized = isInitialized,
        )
        val startedRetryFlags = mutableListOf<Boolean>()
        val errorNotifCancelled = AtomicInteger(0)
        val manager = newDownloadManager(
            downloader = downloader,
            provider = provider,
            startDownloadJob = { startedRetryFlags += it },
            cancelErrorNotification = { errorNotifCancelled.incrementAndGet() },
        )

        assertTrue(downloader.isInitializationPending)
        manager.retryAllFailedDownloads()

        assertEquals(1, errorNotifCancelled.get())
        assertEquals(listOf(true), startedRetryFlags)

        isInitialized.value = true
        downloader.awaitInitialization()
        assertFalse(downloader.isInitializationPending)

        manager.retryAllFailedDownloads()
        assertEquals(2, errorNotifCancelled.get())
        assertEquals(listOf(true), startedRetryFlags)
    }

    @Test
    fun `source timeout retains index and resumes scan when initialized`(@TempDir tempDir: File) = runBlocking {
        val source = mockk<HttpSource> { every { id } returns 42L }
        val initialized = MutableStateFlow(true)
        val chapters = CopyOnWriteArrayList(listOf(fakeUniFile("ch1", "file:///dl/source/book/ch1")))
        val book = fakeUniFile("book", "file:///dl/source/book")
        every { book.listFiles() } answers { chapters.toTypedArray() }
        val directory = fakeUniFile("source", "file:///dl/source", children = listOf(book))
        val root = fakeUniFile("downloads", "file:///dl", children = listOf(directory))
        val scans = AtomicInteger()
        every { root.listFiles() } answers {
            scans.incrementAndGet()
            arrayOf(directory)
        }
        val sources = CopyOnWriteArrayList(listOf(source))
        val cache = newDownloadCache(
            tempDir,
            root,
            sources,
            mockProvider { every { getSourceDirName(source, any()) } returns "source" },
            initialized,
            initializationTimeout = 20.milliseconds,
        )
        awaitCondition { cache.getTotalDownloadCount() == 1 && !cache.isInitializingState.value }

        initialized.value = false
        chapters += fakeUniFile("ch2", "file:///dl/source/book/ch2")
        cache.invalidateCache()
        awaitCondition { initialized.subscriptionCount.value > 0 && !cache.isInitializingState.value }
        assertEquals(1, scans.get())
        assertEquals(1, cache.getTotalDownloadCount())

        initialized.value = true
        awaitCondition { scans.get() == 2 }
        awaitCondition { cache.getTotalDownloadCount() == 2 }

        sources.clear()
        cache.invalidateCache()
        awaitCondition { cache.getTotalDownloadCount() == 0 && !cache.isInitializingState.value }
    }

    @Test
    fun `DownloadCache resets isInitializing on scan exception`(@TempDir tempDir: File) = runBlocking {
        val scanAttempted = AtomicBoolean(false)
        val brokenRoot = fakeUniFile("downloads", "file:///broken-downloads")
        every { brokenRoot.listFiles() } answers {
            scanAttempted.set(true)
            throw RuntimeException("simulated filesystem scan failure")
        }

        val cache = newDownloadCache(
            cacheDir = tempDir,
            rootDir = brokenRoot,
            sources = emptyList(),
            provider = mockProvider(),
        )

        cache.invalidateCache()
        awaitCondition { scanAttempted.get() && !cache.isInitializingState.value }

        assertFalse(cache.isInitializingState.value)
    }

    @Test
    fun `DownloadCache renameManga never exposes torn zero-chapter count to concurrent readers`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val source = mockk<HttpSource>(relaxed = true) {
            every { id } returns 42L
            every { name } returns "TestSource"
        }
        val page1 = fakeUniFile("001.jpg", "file:///dl/TestSource/Old/ch1/001.jpg", isDir = false, length = 512L)
        val page2 = fakeUniFile("001.jpg", "file:///dl/TestSource/Old/ch2/001.jpg", isDir = false, length = 512L)
        val ch1Dir = fakeUniFile("ch1", "file:///dl/TestSource/Old/ch1", isDir = true, children = listOf(page1))
        val ch2Dir = fakeUniFile("ch2", "file:///dl/TestSource/Old/ch2", isDir = true, children = listOf(page2))
        val oldMangaDir = fakeUniFile(
            "Old Title",
            "file:///dl/TestSource/Old",
            isDir = true,
            children = listOf(ch1Dir, ch2Dir),
        )
        val newMangaDir = fakeUniFile(
            "New Title",
            "file:///dl/TestSource/New",
            isDir = true,
            children = listOf(ch1Dir, ch2Dir),
        )
        val sourceDir = fakeUniFile(
            "TestSource",
            "file:///dl/TestSource",
            isDir = true,
            children = listOf(oldMangaDir),
        )
        val rootDir = fakeUniFile("downloads", "file:///dl", isDir = true, children = listOf(sourceDir))
        val provider = mockProvider {
            every { getSourceDirName(source, any()) } returns "TestSource"
            every { getMangaDirName(any(), any()) } answers { firstArg<String>() }
        }

        val cache = newDownloadCache(
            cacheDir = tempDir,
            rootDir = rootDir,
            sources = listOf(source),
            provider = provider,
        )
        cache.invalidateCache()
        awaitCondition { cache.getTotalDownloadCount() == 2 && !cache.isInitializingState.value }

        val stopReader = AtomicBoolean(false)
        val minObserved = AtomicInteger(Int.MAX_VALUE)
        val readerSamples = AtomicLong(0L)
        val reader = Thread {
            while (!stopReader.get()) {
                val count = cache.getTotalDownloadCount()
                minObserved.accumulateAndGet(count, ::minOf)
                readerSamples.incrementAndGet()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val mangaOld = Manga.create().copy(id = 1L, source = 42L, title = "Old Title")
        val mangaNew = Manga.create().copy(id = 1L, source = 42L, title = "New Title")
        try {
            repeat(200) { i ->
                if (i % 2 == 0) {
                    cache.renameManga(mangaOld, newMangaDir, "New Title")
                } else {
                    cache.renameManga(mangaNew, oldMangaDir, "Old Title")
                }
            }
        } finally {
            stopReader.set(true)
            reader.join(5_000)
        }

        assertTrue(readerSamples.get() > 0L)
        assertEquals(2, minObserved.get())
    }

    @Test
    fun `DownloadCache concurrent updateDiskCache writes produce valid decodable ProtoBuf`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val source = mockk<HttpSource>(relaxed = true) {
            every { id } returns 7L
            every { name } returns "ProtoSource"
        }
        val page1 = fakeUniFile("001.jpg", "file:///dl/ProtoSource/MangaA/ch1/001.jpg", isDir = false, length = 256L)
        val page2 = fakeUniFile("001.jpg", "file:///dl/ProtoSource/MangaA/ch2/001.jpg", isDir = false, length = 256L)
        val ch1Dir = fakeUniFile("ch1", "file:///dl/ProtoSource/MangaA/ch1", isDir = true, children = listOf(page1))
        val ch2Dir = fakeUniFile("ch2", "file:///dl/ProtoSource/MangaA/ch2", isDir = true, children = listOf(page2))
        val mangaDir = fakeUniFile(
            "Manga A",
            "file:///dl/ProtoSource/MangaA",
            isDir = true,
            children = listOf(ch1Dir, ch2Dir),
        )
        val sourceDir = fakeUniFile(
            "ProtoSource",
            "file:///dl/ProtoSource",
            isDir = true,
            children = listOf(mangaDir),
        )
        val rootDir = fakeUniFile("downloads", "file:///dl", isDir = true, children = listOf(sourceDir))
        val provider = mockProvider {
            every { getSourceDirName(source, any()) } returns "ProtoSource"
            every { getMangaDirName(any(), any()) } answers { firstArg<String>() }
        }

        val cache = newDownloadCache(
            cacheDir = tempDir,
            rootDir = rootDir,
            sources = listOf(source),
            provider = provider,
        )
        cache.invalidateCache()
        awaitCondition { cache.getTotalDownloadCount() == 2 && !cache.isInitializingState.value }

        coroutineScope {
            val writers = List(16) {
                async(Dispatchers.IO) {
                    repeat(5) {
                        cache.writeDiskCacheSnapshot()
                    }
                }
            }
            writers.awaitAll()
        }

        assertTrue(cache.diskCacheFile.exists())
        assertFalse(File(tempDir, "${cache.diskCacheFile.name}.tmp").exists())
        val decoded = ProtoBuf.decodeFromByteArray<DiskCacheWireRoot>(cache.diskCacheFile.readBytes())
        assertEquals(1, decoded.bodyValidationVersion)
        assertEquals(setOf("ch1", "ch2"), decoded.sourceDirs[7L]?.mangaDirs?.get("Manga A")?.chapterDirs)
    }

    @Test
    fun `DownloadCache delayed init restore never clobbers earlier addChapter mutation`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val source = mockk<HttpSource>(relaxed = true) {
            every { id } returns 7L
            every { name } returns "ProtoSource"
        }
        val page1 = fakeUniFile("001.jpg", "file:///dl/ProtoSource/MangaA/ch1/001.jpg", isDir = false, length = 256L)
        val page2 = fakeUniFile("001.jpg", "file:///dl/ProtoSource/MangaA/ch2/001.jpg", isDir = false, length = 256L)
        val ch1Dir = fakeUniFile("ch1", "file:///dl/ProtoSource/MangaA/ch1", isDir = true, children = listOf(page1))
        val ch2Dir = fakeUniFile("ch2", "file:///dl/ProtoSource/MangaA/ch2", isDir = true, children = listOf(page2))
        val mangaChapters = CopyOnWriteArrayList(listOf(ch1Dir))
        val mangaDir = fakeUniFile("Manga A", "file:///dl/ProtoSource/MangaA", isDir = true)
        every { mangaDir.listFiles() } answers { mangaChapters.toTypedArray() }
        every { mangaDir.findFile("ch1") } returns ch1Dir
        every { mangaDir.findFile("ch2") } answers { mangaChapters.firstOrNull { it.name == "ch2" } }
        val sourceDir = fakeUniFile(
            "ProtoSource",
            "file:///dl/ProtoSource",
            isDir = true,
            children = listOf(mangaDir),
        )
        val rootDir = fakeUniFile("downloads", "file:///dl", isDir = true, children = listOf(sourceDir))
        val provider = mockProvider {
            every { getSourceDirName(source, any()) } returns "ProtoSource"
            every { getMangaDirName(any(), any()) } answers { firstArg<String>() }
            every { findSourceDir(source) } returns sourceDir
            every { findMangaDir("Manga A", source) } returns mangaDir
        }
        val manga = Manga.create().copy(id = 91L, source = 7L, title = "Manga A")

        val seedCache = newDownloadCache(
            cacheDir = tempDir,
            rootDir = rootDir,
            sources = listOf(source),
            provider = provider,
        )
        seedCache.invalidateCache()
        awaitCondition { seedCache.getTotalDownloadCount() == 1 && !seedCache.isInitializingState.value }
        seedCache.writeDiskCacheSnapshot()
        val savedBytes = seedCache.diskCacheFile.readBytes()

        mangaChapters += ch2Dir
        repeat(8) { attempt ->
            val attemptDir = File(tempDir, "attempt-$attempt").apply { check(mkdirs()) }
            File(attemptDir, "dl_index_cache_v4").writeBytes(savedBytes)
            val cache = newDownloadCache(
                cacheDir = attemptDir,
                rootDir = rootDir,
                sources = listOf(source),
                provider = provider,
            )
            cache.addChapter("ch2", mangaDir, manga, publishedChapter = ch2Dir)
            // Wait long enough for init restoreDiskCache to run on Dispatchers.IO.
            kotlinx.coroutines.delay(50)
            assertEquals(1, cache.getTotalDownloadCount())
        }
    }

    @Test
    fun `empty imageUrl after getImageUrl failure preserves original error without invoking getImage`() {
        runBlocking {
            val sourceA = mockk<HttpSource>(relaxed = true) {
                every { id } returns 1L
                every { name } returns "Source A"
            }
            val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
            val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
            val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
            val tmpDirA = fakeUniFile("Ch A_tmp", "file:///dl/SourceA/MangaA/ChA_tmp")
            every { mangaDirA.createDirectory("Ch A_tmp") } returns tmpDirA

            val page = Page(0, url = "/a/p0", imageUrl = "")
            val getImageCalls = AtomicInteger(0)
            coEvery { sourceA.getPageList(any()) } returns listOf(page)
            coEvery { sourceA.getImageUrl(any()) } throws IOException("resolve-failed")
            coEvery { sourceA.getImage(any()) } coAnswers {
                getImageCalls.incrementAndGet()
                throw IOException("should-not-download-empty-url")
            }

            val provider = mockProvider {
                every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
                every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
                every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
            }

            val downloader = newDownloader(
                sources = mapOf(1L to sourceA),
                provider = provider,
                parallelSourceLimit = MutableStateFlow(1),
            )
            try {
                downloader.awaitInitialization()
                downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
                val dlA = downloader.queueState.value.single()

                assertTrue(downloader.start(retryErrors = true))
                awaitCondition { dlA.status == Download.State.ERROR }

                assertEquals(0, getImageCalls.get())
                val actualPage = dlA.pages?.singleOrNull()
                val errorStatus = actualPage?.status as? Page.State.Error
                assertNotNull(errorStatus)
                assertEquals("resolve-failed", errorStatus?.error?.message)
            } finally {
                downloader.stop()
            }
        }
    }

    @Test
    fun `fatal Error from getImageUrl or getImage propagates out of downloadChapter`() {
        runBlocking {
            suspend fun assertFatalErrorPropagates(page: Page, stubFailure: (HttpSource, AssertionError) -> Unit) {
                val sourceA = mockk<HttpSource>(relaxed = true) {
                    every { id } returns 1L
                    every { name } returns "Source A"
                }
                val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
                val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
                val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
                val tmpDirA = fakeUniFile("Ch A_tmp", "file:///dl/SourceA/MangaA/ChA_tmp")
                every { mangaDirA.createDirectory("Ch A_tmp") } returns tmpDirA

                val fatalError = AssertionError("fatal-oom-sim")
                coEvery { sourceA.getPageList(any()) } returns listOf(page)
                stubFailure(sourceA, fatalError)

                val provider = mockProvider {
                    every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
                    every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
                    every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
                }

                val downloader = newDownloader(
                    sources = mapOf(1L to sourceA),
                    provider = provider,
                    parallelSourceLimit = MutableStateFlow(1),
                )
                val parentJob = Job()
                try {
                    downloader.awaitInitialization()
                    downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
                    val session = requireNotNull(downloader.claimWorker(UUID.randomUUID(), 0, parentJob))
                    assertTrue(downloader.startWorker(session, retryErrors = true) { null })
                    downloader.awaitWorker(session)
                    val thrown = assertThrows(AssertionError::class.java) {
                        runBlocking { downloader.finishWorker(session) }
                    }
                    assertEquals("fatal-oom-sim", thrown.message)
                } finally {
                    parentJob.cancel()
                    downloader.stop()
                }
            }

            assertFatalErrorPropagates(Page(0, url = "/a/p0", imageUrl = "")) { source, fatal ->
                coEvery { source.getImageUrl(any()) } throws fatal
            }
            assertFatalErrorPropagates(
                Page(0, url = "/a/p0", imageUrl = "https://example.invalid/p0.jpg"),
            ) { source, fatal ->
                coEvery { source.getImage(any()) } throws fatal
            }
        }
    }

    @Test
    fun `fatal Error in downloadImage propagates immediately without retryWhen backoff or swallowing`(): Unit =
        runBlocking<Unit> {
            val sourceA = mockk<HttpSource>(relaxed = true) {
                every { id } returns 1L
                every { name } returns "Source A"
            }
            val mangaA = Manga.create().copy(id = 10L, source = 1L, title = "Manga A")
            val chA = Chapter.create().copy(id = 101L, mangaId = 10L, name = "Ch A", url = "/a/1")
            val mangaDirA = fakeUniFile("Manga A", "file:///dl/SourceA/MangaA")
            val tmpDirA = fakeUniFile("Ch A_tmp", "file:///dl/SourceA/MangaA/ChA_tmp")
            every { mangaDirA.createDirectory("Ch A_tmp") } returns tmpDirA

            val calls = AtomicInteger(0)
            coEvery { sourceA.getPageList(any()) } returns listOf(
                Page(0, url = "/a/p0", imageUrl = "https://example.invalid/p0.jpg"),
            )
            coEvery { sourceA.getImage(any(), any()) } coAnswers {
                if (calls.incrementAndGet() == 1) {
                    throw AssertionError("fatal-image-error")
                }
                throw IOException("transient-should-never-run")
            }

            val provider = mockProvider {
                every { findReadableDownloadedChapterDir(any(), any(), any(), any(), any()) } returns null
                every { getMangaDir("Manga A", sourceA) } returns Result.success(mangaDirA)
                every { getChapterDirName("Ch A", any(), any(), any()) } returns "Ch A"
            }

            val downloader = newDownloader(
                sources = mapOf(1L to sourceA),
                provider = provider,
                parallelSourceLimit = MutableStateFlow(1),
            )
            val parentJob = Job()
            try {
                downloader.awaitInitialization()
                downloader.queueChapters(mangaA, listOf(chA), autoStart = false)
                val session = requireNotNull(downloader.claimWorker(UUID.randomUUID(), 0, parentJob))
                assertTrue(downloader.startWorker(session, retryErrors = true) { null })
                withTimeout(2_000) {
                    downloader.awaitWorker(session)
                    val thrown = assertThrows(AssertionError::class.java) {
                        runBlocking { downloader.finishWorker(session) }
                    }
                    assertEquals("fatal-image-error", thrown.message)
                }
                assertEquals(1, calls.get())
            } finally {
                parentJob.cancel()
                downloader.stop()
            }
        }

    private fun mockProvider(block: DownloadProvider.() -> Unit = {}): DownloadProvider {
        val prefs = mockk<LibraryPreferences>(relaxed = true) {
            every { disallowNonAsciiFilenames } returns fakePreference("disallow_non_ascii", MutableStateFlow(false))
        }
        return spyk(
            DownloadProvider(
                context = mockk(relaxed = true),
                storageManager = mockk(relaxed = true),
                libraryPreferences = prefs,
            ),
        ).apply(block)
    }

    private fun newDownloader(
        sources: Map<Long, HttpSource>,
        provider: DownloadProvider,
        parallelSourceLimit: MutableStateFlow<Int> = MutableStateFlow(2),
        isInitialized: MutableStateFlow<Boolean> = MutableStateFlow(true),
        availableStorageSpace: (UniFile) -> Long = { 1_000_000_000L },
    ): Downloader {
        val context = mockk<Context>(relaxed = true)
        val cache = mockk<DownloadCache>(relaxed = true)
        val sourceManager = mockk<SourceManager>(relaxed = true) {
            every { this@mockk.isInitialized } returns isInitialized
            every { this@mockk.get(any()) } answers { sources[firstArg()] }
        }
        val chapterCache = mockk<ChapterCache>(relaxed = true)
        val downloadPreferences = mockk<DownloadPreferences>(relaxed = true) {
            every { this@mockk.parallelSourceLimit } returns fakePreference("parallel_source", parallelSourceLimit)
            every { parallelPageLimit } returns fakePreference("parallel_page", MutableStateFlow(1))
            every { saveChaptersAsCBZ } returns fakePreference("cbz", MutableStateFlow(false))
            every { splitTallImages } returns fakePreference("split", MutableStateFlow(false))
        }
        val store = mockk<DownloadStore>(relaxed = true) {
            every { restore() } returns emptyList()
        }
        val notifier = mockk<DownloadNotifier>(relaxed = true)
        return Downloader(
            context = context,
            provider = provider,
            cache = cache,
            sourceManager = sourceManager,
            chapterCache = chapterCache,
            downloadPreferences = downloadPreferences,
            xml = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            getTracks = mockk(relaxed = true),
            store = store,
            notifierFactory = { notifier },
            availableStorageSpace = availableStorageSpace,
            formatFailure = { it.badgeText() },
            stopDownloadJob = {},
        )
    }

    private fun newDownloadManager(
        downloader: Downloader,
        provider: DownloadProvider,
        startDownloadJob: (Boolean) -> Unit,
        cancelErrorNotification: () -> Unit,
    ): DownloadManager = DownloadManager(
        context = mockk(relaxed = true),
        provider = provider,
        cache = mockk(relaxed = true),
        getCategories = mockk(relaxed = true),
        sourceManager = mockk(relaxed = true),
        downloadPreferences = mockk(relaxed = true),
        getChapter = mockk(relaxed = true),
        downloader = downloader,
        pendingDeleter = mockk(relaxed = true),
        startDownloadJob = startDownloadJob,
        cancelErrorNotification = cancelErrorNotification,
    )

    private fun newDownloadCache(
        cacheDir: File,
        rootDir: UniFile,
        sources: List<HttpSource>,
        provider: DownloadProvider,
        initialized: MutableStateFlow<Boolean> = MutableStateFlow(true),
        initializationTimeout: Duration = 30.seconds,
    ): DownloadCache {
        val context = mockk<Context>(relaxed = true) {
            every { this@mockk.cacheDir } returns cacheDir
        }
        val sourceManager = mockk<SourceManager>(relaxed = true) {
            every { isInitialized } returns initialized
            every { this@mockk.get(any()) } answers {
                val id = firstArg<Long>()
                sources.firstOrNull { it.id == id }
            }
            every { getOnlineSources() } returns sources
            every { getStubSources() } returns emptyList()
        }
        val extensionManager = mockk<ExtensionManager>(relaxed = true) {
            every { isInitialized } returns MutableStateFlow(true)
        }
        val storageChanges = MutableSharedFlow<Unit>()
        val storageManager = mockk<StorageManager>(relaxed = true) {
            every { changes } returns storageChanges
            every { getDownloadsDirectory() } returns rootDir
        }
        val chapterContent = mockk<DownloadedChapterContent>(relaxed = true) {
            every { hasReadablePage(any()) } returns true
        }
        return DownloadCache(
            context = context,
            provider = provider,
            sourceManager = sourceManager,
            extensionManager = extensionManager,
            storageManager = storageManager,
            chapterContent = chapterContent,
            initializationTimeout = initializationTimeout,
        )
    }

    private fun fakeUniFile(
        fileName: String,
        uriString: String,
        isDir: Boolean = true,
        children: List<UniFile> = emptyList(),
        length: Long = 1024L,
    ): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { this@mockk.toString() } returns uriString
        }
        return mockk(relaxed = true) {
            every { name } returns fileName
            every { uri } returns fakeUri
            every { isDirectory } returns isDir
            every { isFile } returns !isDir
            every { length() } returns length
            every { listFiles() } returns children.toTypedArray()
            every { findFile(any()) } answers {
                val target = firstArg<String>()
                children.firstOrNull { it.name == target }
            }
        }
    }

    private fun <T> fakePreference(keyName: String, state: MutableStateFlow<T>): Preference<T> =
        object : Preference<T> {
            override fun key(): String = keyName
            override fun get(): T = state.value
            override fun set(value: T) {
                state.value = value
            }
            override fun isSet(): Boolean = true
            override fun delete() = Unit
            override fun defaultValue(): T = state.value
            override fun changes(): Flow<T> = state
            override fun stateIn(scope: CoroutineScope): StateFlow<T> =
                state.stateIn(scope, SharingStarted.Eagerly, state.value)
        }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            delay(10)
        }
        assertTrue(predicate(), "Condition was not satisfied within ${timeoutMs}ms")
    }

    @Serializable
    private data class DiskCacheWireRoot(
        val dir: String? = null,
        val sourceDirs: Map<Long, DiskCacheWireSource> = emptyMap(),
        val bodyValidationVersion: Int = 0,
    )

    @Serializable
    private data class DiskCacheWireSource(
        val dir: String? = null,
        val mangaDirs: Map<String, DiskCacheWireManga> = emptyMap(),
    )

    @Serializable
    private data class DiskCacheWireManga(
        val dir: String? = null,
        val chapterDirs: Set<String> = emptySet(),
    )
}

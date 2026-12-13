package eu.kanade.tachiyomi.data.translation

import android.app.Application
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.reader.ReaderChapterTranslationActivation
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.loader.TranslatingPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TranslationStorageAndErrorSafetyTest {

    @Test
    fun `SafeArchiveRewrite commit propagates OOM and CancellationException without wrapping in IOException`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val original = File(root, "original.cbz").apply { writeText("original archive bytes") }
        val replacement = File(root, "replacement.cbz").apply { writeText("translated archive bytes") }

        // 1. OutOfMemoryError (VirtualMachineError) propagates directly with zero rollback writes.
        val oomTarget = FailingStorage(original.readBytes(), firstWriteFailure = { OutOfMemoryError("oom-write") })
        val oomBackup = FailingStorage()
        shouldThrow<OutOfMemoryError> {
            SafeArchiveRewrite.commit(original, replacement, oomTarget, oomBackup) { false }
        }
        oomTarget.writes shouldBe 1

        // 2. CancellationException propagates directly without being wrapped in IOException.
        val cancellation = CancellationException("cancelled-write")
        val cancelTarget = FailingStorage(
            original.readBytes(),
            firstWriteFailure = { cancellation },
        )
        val cancelBackup = FailingStorage()
        shouldThrow<CancellationException> {
            SafeArchiveRewrite.commit(original, replacement, cancelTarget, cancelBackup) { false }
        } shouldBe cancellation
        cancelTarget.writes shouldBe 2
        cancelTarget.bytes.toList() shouldBe original.readBytes().toList()
        cancelBackup.bytes.toList() shouldBe original.readBytes().toList()

        // 3. Non-VM Error (e.g. AssertionError) runs safe rollback and propagates as Error (not IOException).
        val assertTarget = FailingStorage(
            original.readBytes(),
            firstWriteFailure = { AssertionError("assert-write") },
        )
        val assertBackup = FailingStorage()
        shouldThrow<AssertionError> {
            SafeArchiveRewrite.commit(original, replacement, assertTarget, assertBackup) { false }
        }
        assertTarget.writes shouldBe 2
        assertTarget.bytes.toList() shouldBe original.readBytes().toList()
    }

    @Test
    fun `SafeArchiveRewrite extractSinglePass extracts linearly and fails closed before disk writes`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val pages = File(root, "pages").apply { mkdirs() }
        val payload = linkedMapOf(
            "001.png" to "page-one".toByteArray(),
            ".yakuyomi/001.orig.png" to "orig-one".toByteArray(),
            "002.png" to "page-two".toByteArray(),
        )
        var visitCount = 0
        val hashes = SafeArchiveRewrite.extractSinglePass(
            entries = payload.keys.map { it to true },
            directory = pages,
            forEachEntry = { visit ->
                payload.forEach { (name, bytes) ->
                    visitCount++
                    visit(name, true) { bytes.inputStream() }
                }
            },
            shouldStop = { false },
        )
        visitCount shouldBe payload.size
        hashes.keys shouldBe payload.keys
        File(pages, "001.png").readBytes().decodeToString() shouldBe "page-one"
        File(pages, ".yakuyomi/001.orig.png").readBytes().decodeToString() shouldBe "orig-one"

        // Traversal entry must fail validation before invoking forEachEntry.
        val unsafeDir = File(root, "unsafe").apply { mkdirs() }
        var visitedUnsafe = false
        shouldThrow<IllegalArgumentException> {
            SafeArchiveRewrite.extractSinglePass(
                entries = listOf("../escape.png" to true),
                directory = unsafeDir,
                forEachEntry = { visitedUnsafe = true },
                shouldStop = { false },
            )
        }
        visitedUnsafe shouldBe false
        unsafeDir.listFiles()!!.isEmpty() shouldBe true
    }

    @Test
    fun `TranslationManager raw archive storage and backup creation reject symlinks and TOCTOU swaps`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val secretBytes = "external-archive-sentinel".toByteArray()
        val secret = File(outside, "secret.cbz").apply { writeBytes(secretBytes) }

        val mangaDir = File(root, "downloads/Book").apply { mkdirs() }
        val linkedCbz = File(mangaDir, "ch1.cbz")
        Files.createSymbolicLink(linkedCbz.toPath(), secret.toPath())

        val ctx = mockk<Context>(relaxed = true)
        val mangaUni = fileUniFile(mangaDir)
        val linkedUni = fileUniFile(linkedCbz, mangaUni)
        val storage = TranslationManager.createArchiveStorage(ctx, linkedUni, mangaUni, "ch1.cbz")

        shouldThrow<IOException> { storage.read() }
        shouldThrow<IOException> { storage.write() }

        // TOCTOU swap after constructing storage for a regular file is also blocked.
        val realCbz = File(mangaDir, "ch2.cbz").apply { writeText("real") }
        val realUni = fileUniFile(realCbz, mangaUni)
        val swappedStorage = TranslationManager.createArchiveStorage(ctx, realUni, mangaUni, "ch2.cbz")
        Files.delete(realCbz.toPath())
        Files.createSymbolicLink(realCbz.toPath(), secret.toPath())
        shouldThrow<IOException> { swappedStorage.read() }
        shouldThrow<IOException> { swappedStorage.write() }

        // Backup creation on a symlinked parent or pre-existing symlink target fails closed.
        val linkedParent = File(root, "linked-book")
        Files.createSymbolicLink(linkedParent.toPath(), outside.toPath())
        shouldThrow<IllegalStateException> {
            TranslationManager.createRawArchiveBackupPath(linkedParent.toPath(), "ch1.cbz.yomitori-original-1.bak")
        }
        val existingLinkBackup = File(mangaDir, "ch1.cbz.yomitori-original-2.bak")
        Files.createSymbolicLink(existingLinkBackup.toPath(), secret.toPath())
        shouldThrow<IOException> {
            TranslationManager.createRawArchiveBackupPath(mangaDir.toPath(), existingLinkBackup.name)
        }
        secret.readBytes() shouldBe secretBytes
    }

    @Test
    fun `CBZ backup filename stays within NAME_MAX and DiskUtil strips trailing dots and spaces after truncation`() {
        val longCjkArchive = "한".repeat(78) + ".cbz" // 78 * 3 + 4 = 238 UTF-8 bytes
        val backupName = TranslationManager.buildArchiveBackupName(longCjkArchive)
        backupName.toByteArray(Charsets.UTF_8).size shouldBeLessThanOrEqual 255
        backupName.endsWith(".bak") shouldBe true

        val dotAtBoundary = DiskUtil.buildValidFilename("a".repeat(239) + ".b", maxBytes = 240)
        dotAtBoundary.endsWith('.') shouldBe false
        dotAtBoundary.endsWith(' ') shouldBe false
        dotAtBoundary shouldBe "a".repeat(239)

        val spaceAtBoundary = DiskUtil.buildValidFilename("a".repeat(239) + " b", maxBytes = 240)
        spaceAtBoundary.endsWith('.') shouldBe false
        spaceAtBoundary.endsWith(' ') shouldBe false
        spaceAtBoundary shouldBe "a".repeat(239)
    }

    @Test
    fun `PageTranslator writeBackBytes propagates OOM and CancellationException directly`(@TempDir tempDir: Path) {
        val chapterDir = File(tempDir.toFile(), "chapter").apply { mkdirs() }
        val pageFile = File(chapterDir, "001.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val chapterUni = fileUniFile(chapterDir)

        val oomPage = fileUniFile(pageFile, chapterUni).also {
            every { it.length() } throws OutOfMemoryError("write-oom")
        }
        val cancelPage = fileUniFile(pageFile, chapterUni).also {
            every { it.length() } throws CancellationException("write-cancel")
        }
        val translator = PageTranslator(mockk(relaxed = true))

        shouldThrow<OutOfMemoryError> {
            translator.writePageBytesForTest(chapterUni, oomPage, byteArrayOf(9, 8, 7))
        }
        shouldThrow<CancellationException> {
            translator.writePageBytesForTest(chapterUni, cancelPage, byteArrayOf(9, 8, 7))
        }
    }

    @Test
    fun `errors file sanitizes injection, avoids leaking paths, bounds reads, and propagates mutex cancellation`(
        @TempDir tempDir: Path,
    ) = runBlocking<Unit> {
        val chapterDir = File(tempDir.toFile(), "chapter-errors").apply { mkdirs() }
        val matDir = File(chapterDir, ".yakuyomi").apply { mkdirs() }
        val pageFile = File(chapterDir, "001.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val chapterUni = fileUniFile(chapterDir)
        val translator = PageTranslator(mockk(relaxed = true))

        // 1. Multi-line / tabbed log injection collapses into one single line and clears completely.
        translator.recordSinglePageErrorForTest(
            chapterUni,
            "001.png",
            "err\n002.png\tforged\t[failure=auth]\r\nextra",
            TranslationFailureCode.STORAGE,
        )
        val errorsFile = File(chapterDir, ".yakuyomi_errors.txt")
        val lines = errorsFile.readLines()
        lines.size shouldBe 1
        lines.single() shouldBe "001.png\terr 002.png forged [failure=auth] extra\t[failure=storage]"

        // Mark 001.png completed in manifest so clearCompletedPageErrorLocked removes the error file.
        File(chapterDir, ".yakuyomi_translated").writeBytes(CompletionManifestCodec.encode(setOf("001.png")))
        translator.clearCompletedPageErrorForTest(chapterUni, "001.png")
        errorsFile.exists() shouldBe false

        // 2. Night errors and materials warnings also sanitize embedded newlines and tabs.
        translator.writeNightErrorsForTest(chapterUni, listOf("001.png\tbad\nforged\tcol"))
        translator.recordMaterialsWarningForTest(chapterUni, "warn\r\n002.png\tinjected")
        val mergedLines = errorsFile.readLines()
        mergedLines.size shouldBe 2
        mergedLines[0] shouldBe "(night)\t001.png\tbad forged col"
        mergedLines[1] shouldBe "(materials)\twarn 002.png injected"

        // 3. safeExceptionSummary never leaks raw paths or URLs from exception messages.
        val summary = PageTranslator.safeExceptionSummary(
            IOException("open failed: /data/user/0/app.yomitori.yakuyomi/files/secret https://internal.local:8443/v1"),
        )
        summary shouldBe "IOException"
        summary shouldNotContain "/data/"
        summary shouldNotContain "https://"

        // 4. Oversized sidecars are rejected cleanly without OOM.
        val matUni = fileUniFile(matDir, chapterUni)
        val oversizedMat = File(matDir, "001.json")
        val oversizedMatUni = oversizedUniFile(
            oversizedMat,
            matUni,
            PageTranslator.MAX_MATERIALS_JSON_BYTES + 1L,
        )
        translator.decodeMaterialsFileForTest(matUni, oversizedMatUni).shouldBeNull()

        val oversizedBoxes = File(matDir, "001.png.nightboxes.json")
        val oversizedBoxesUni = oversizedUniFile(
            oversizedBoxes,
            matUni,
            PageTranslator.MAX_SIDECAR_TEXT_BYTES + 1L,
        )
        translator.readNightBoxesForTest(matUni, oversizedBoxesUni, "001.png").shouldBeNull()

        // 5. Cancelling clearCompletedPageErrorLocked while waiting on manifestMutex propagates CancellationException.
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            PageTranslator.withManifestMutexForTest {
                holding.complete(Unit)
                release.await()
            }
        }
        holding.await()
        val caught = AtomicReference<Throwable?>()
        val waiter = launch(Dispatchers.IO) {
            try {
                translator.clearCompletedPageErrorForTest(chapterUni, pageFile.name)
            } catch (t: Throwable) {
                caught.set(t)
                throw t
            }
        }
        // Give waiter a moment to suspend on manifestMutex before cancelling.
        kotlinx.coroutines.delay(50)
        waiter.cancel()
        waiter.join()
        release.complete(Unit)
        holder.join()
        (caught.get() is CancellationException) shouldBe true
    }

    @Test
    fun `TranslatingPageLoader and ReaderChapterTranslationActivation run IO off Main and respect stop race`() =
        runBlocking<Unit> {
            val mainExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-main-thread") }
            val mainDispatcher = mainExecutor.asCoroutineDispatcher()
            try {
                val chapter = Chapter.create().copy(id = 77L, mangaId = 11L, name = "Ch 1", url = "ch-1")
                val manga = Manga.create().copy(id = 11L, title = "Book")
                val readerChapter = ReaderChapter(chapter)
                val delegate = mockk<PageLoader>(relaxed = true) { every { isLocal } returns true }
                val downloadProvider = mockk<DownloadProvider>(relaxed = true)
                val source = mockk<Source>(relaxed = true)
                val queueFlow = MutableStateFlow<List<TranslationItem>>(emptyList())
                val doneEvents = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 4)

                lateinit var loader: TranslatingPageLoader
                val isTranslatedThread = AtomicReference<String>()
                val heldLoaderLockDuringIo = AtomicBoolean(true)
                val translationManager = mockk<TranslationManager>(relaxed = true) {
                    every { queueState } returns queueFlow
                    every { donePageEvents } returns doneEvents
                    every { liveInpaintMethod() } returns "auto_whole"
                    every { isTranslated(any(), any()) } answers {
                        isTranslatedThread.set(Thread.currentThread().name)
                        heldLoaderLockDuringIo.set(Thread.holdsLock(loader))
                        false
                    }
                }
                loader = TranslatingPageLoader(
                    delegate = delegate,
                    chapter = readerChapter,
                    manga = manga,
                    source = source,
                    downloadProvider = downloadProvider,
                    translationManager = translationManager,
                )

                try {
                    withContext(mainDispatcher) {
                        loader.restartTranslation()
                    }
                    (isTranslatedThread.get() != "test-main-thread") shouldBe true
                    heldLoaderLockDuringIo.get() shouldBe false
                    val observerStartedField = TranslatingPageLoader::class.java.getDeclaredField("observerStarted")
                    observerStartedField.isAccessible = true
                    (observerStartedField.get(loader) as Boolean) shouldBe true
                    verify(exactly = 1) {
                        translationManager.translate(
                            manga,
                            listOf(checkNotNull(readerChapter.chapter.toDomainChapter())),
                            atFront = true,
                            method = "auto_whole",
                        )
                    }
                } finally {
                    loader.recycle()
                }

                // Concurrent stopChapterTranslate() during off-main I/O must suppress late commit.
                val lock = Any()
                var stopVersion = 0L
                val ioStarted = CountDownLatch(1)
                val proceedIo = CountDownLatch(1)
                val ioThreadName = AtomicReference<String>()
                val heldOnlineLock = AtomicBoolean(true)
                var committed = false

                val activationJob = launch(mainDispatcher) {
                    ReaderChapterTranslationActivation.runGuardedByStopVersion(
                        lock = lock,
                        readStopVersionLocked = { stopVersion },
                        evaluateOffMain = {
                            ioThreadName.set(Thread.currentThread().name)
                            heldOnlineLock.set(Thread.holdsLock(lock))
                            ioStarted.countDown()
                            proceedIo.await(5, TimeUnit.SECONDS)
                            true
                        },
                        commitLocked = { committed = true },
                    )
                }
                ioStarted.await(5, TimeUnit.SECONDS) shouldBe true
                // Acquire lock without blocking (proves lock is NOT held across I/O) and simulate Stop.
                synchronized(lock) { stopVersion++ }
                proceedIo.countDown()
                activationJob.join()

                (ioThreadName.get() != "test-main-thread") shouldBe true
                heldOnlineLock.get() shouldBe false
                committed shouldBe false
            } finally {
                mainDispatcher.close()
                mainExecutor.shutdownNow()
            }
        }

    private class FailingStorage(
        var bytes: ByteArray = byteArrayOf(),
        private val firstWriteFailure: (() -> Throwable)? = null,
    ) : SafeArchiveRewrite.Storage {

        var writes = 0

        override fun read(): InputStream = bytes.inputStream()

        override fun write(): OutputStream {
            writes++
            val number = writes
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) {
                    if (number == 1 && firstWriteFailure != null) throw firstWriteFailure.invoke()
                    buffer.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (number == 1 && firstWriteFailure != null) throw firstWriteFailure.invoke()
                    buffer.write(b, off, len)
                }

                override fun close() {
                    bytes = buffer.toByteArray()
                }
            }
        }
    }

    private fun oversizedUniFile(file: File, parent: UniFile, fakeLength: Long): UniFile {
        file.writeText("{}")
        val base = fileUniFile(file, parent)
        every { base.length() } returns fakeLength
        return base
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
            every { createDirectory(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.mkdir() }?.let { fileUniFile(it, this@mockk) }
            }
            every { createFile(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.createNewFile() }?.let { fileUniFile(it, this@mockk) }
            }
            every { listFiles() } answers {
                file.listFiles()?.map { child -> fileUniFile(child, this@mockk) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                val child = File(file, firstArg<String>())
                val p = child.toPath()
                if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) {
                    fileUniFile(child, this@mockk)
                } else {
                    null
                }
            }
        }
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

package eu.kanade.tachiyomi.data.nightread

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.LocalSourcePath
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class NightStorageServiceContainmentTest {

    private val nightFileName = NightPages.levelName("001.jpg", NightLevel.STANDARD)
    private val secondNightFileName = NightPages.levelName("002.jpg", NightLevel.STANDARD)

    @Test
    fun `local scan and clear ignore manga chapter yakuyomi and file symlinks while preserving outside targets`(
        @TempDir tempDir: Path,
    ) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }
            val outsideDir = File(root, "outside").apply { mkdirs() }

            // External target fixtures with pinned bytes and SHA-256.
            val outsideBookMat = File(outsideDir, "book-target/Ch X/${NightPages.DIR}").apply { mkdirs() }
            val outsideBookFile = File(outsideBookMat, nightFileName).apply {
                writeBytes("outside-book-night-payload".toByteArray())
            }
            val outsideChapterMat = File(outsideDir, "chapter-target/${NightPages.DIR}").apply { mkdirs() }
            val outsideChapterFile = File(outsideChapterMat, nightFileName).apply {
                writeBytes("outside-chapter-night-payload".toByteArray())
            }
            val outsideMatDir = File(outsideDir, "mat-target").apply { mkdirs() }
            val outsideMatFile = File(outsideMatDir, nightFileName).apply {
                writeBytes("outside-mat-night-payload".toByteArray())
            }
            val outsideSingleFile = File(outsideDir, "single-night-target.webp").apply {
                writeBytes("outside-single-file-payload".toByteArray())
            }
            val pinnedTargets = listOf(
                outsideBookFile,
                outsideChapterFile,
                outsideMatFile,
                outsideSingleFile,
            ).associateWith { it.readBytes() to sha256Hex(it) }

            // Real contained local chapter with one real night file, one symlinked night file, and one translation material.
            val realBook = File(localDir, "Real Book").apply { mkdirs() }
            val realChapter = File(realBook, "Ch 1").apply { mkdirs() }
            val realMat = File(realChapter, NightPages.DIR).apply { mkdirs() }
            val realNightBytes = "real-contained-night-bytes".toByteArray()
            val realNightFile = File(realMat, nightFileName).apply { writeBytes(realNightBytes) }
            val realOrigBytes = "real-orig-material".toByteArray()
            val realOrigFile = File(realMat, "001.orig.jpg").apply { writeBytes(realOrigBytes) }
            Files.createSymbolicLink(File(realMat, secondNightFileName).toPath(), outsideSingleFile.toPath())

            // Symlinked manga, chapter, and .yakuyomi directories pointing outside.
            Files.createSymbolicLink(File(localDir, "Linked Book").toPath(), File(outsideDir, "book-target").toPath())
            Files.createSymbolicLink(
                File(realBook, "Linked Chapter").toPath(),
                File(outsideDir, "chapter-target").toPath(),
            )
            val linkedMatChapter = File(realBook, "Chapter With Linked Mat").apply { mkdirs() }
            Files.createSymbolicLink(File(linkedMatChapter, NightPages.DIR).toPath(), outsideMatDir.toPath())

            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = createRawService(serviceScope, storageRoot, localDir)
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()

                done.found.map { it.usage.key } shouldContainExactly listOf("l/Real Book/Ch 1")
                done.found.single().usage.files.map { it.name } shouldContainExactly listOf(nightFileName)
                done.summary.all.bytes shouldBe realNightBytes.size.toLong()

                val clearedDeferred = async(start = CoroutineStart.UNDISPATCHED) { service.cleared.first() }
                service.clear(readOnly = false)
                val cleared = withTimeout(10_000) { clearedDeferred.await() }

                cleared.chapters shouldBe 1
                cleared.bytes shouldBe realNightBytes.size.toLong()
                cleared.failedChapters shouldBe 0
                realNightFile.exists() shouldBe false
                realOrigFile.readBytes() shouldBe realOrigBytes

                pinnedTargets.forEach { (file, expected) ->
                    file.exists() shouldBe true
                    file.readBytes() shouldBe expected.first
                    sha256Hex(file) shouldBe expected.second
                }
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `clear re-verifies containment and refuses deletion when yakuyomi or chapter becomes symlink after scan`(
        @TempDir tempDir: Path,
    ) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }
            val outsideDir = File(root, "outside").apply { mkdirs() }

            val bookA = File(localDir, "Book A").apply { mkdirs() }
            val chA = File(bookA, "Ch 1").apply { mkdirs() }
            val matA = File(chA, NightPages.DIR).apply { mkdirs() }
            File(matA, nightFileName).writeBytes("initial-a".toByteArray())

            val bookB = File(localDir, "Book B").apply { mkdirs() }
            val chB = File(bookB, "Ch 1").apply { mkdirs() }
            val matB = File(chB, NightPages.DIR).apply { mkdirs() }
            File(matB, nightFileName).writeBytes("initial-b".toByteArray())

            val outsideMatSwap = File(outsideDir, "swap-mat").apply { mkdirs() }
            val outsideMatTarget = File(outsideMatSwap, nightFileName).apply {
                writeBytes("protected-outside-mat-bytes".toByteArray())
            }
            val outsideChapterSwap = File(outsideDir, "swap-chapter").apply { mkdirs() }
            val outsideChapterTarget = File(outsideChapterSwap, "${NightPages.DIR}/$nightFileName").apply {
                parentFile!!.mkdirs()
                writeBytes("protected-outside-chapter-bytes".toByteArray())
            }
            val pinnedTargets = listOf(outsideMatTarget, outsideChapterTarget)
                .associateWith { it.readBytes() to sha256Hex(it) }

            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = createRawService(serviceScope, storageRoot, localDir)
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()
                done.found.map { it.usage.key }.sorted() shouldContainExactly listOf("l/Book A/Ch 1", "l/Book B/Ch 1")

                // Swap scanned directories to external symlinks before clear runs.
                matA.deleteRecursively() shouldBe true
                Files.createSymbolicLink(matA.toPath(), outsideMatSwap.toPath())

                chB.deleteRecursively() shouldBe true
                Files.createSymbolicLink(chB.toPath(), outsideChapterSwap.toPath())

                val clearedDeferred = async(start = CoroutineStart.UNDISPATCHED) { service.cleared.first() }
                service.clear(readOnly = false)
                val cleared = withTimeout(10_000) { clearedDeferred.await() }

                cleared.bytes shouldBe 0L
                cleared.failedChapters shouldBe 2

                pinnedTargets.forEach { (file, expected) ->
                    file.exists() shouldBe true
                    file.readBytes() shouldBe expected.first
                    sha256Hex(file) shouldBe expected.second
                }
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `symlinked local root is ignored by scan and clear`(@TempDir tempDir: Path) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val outsideLocal = File(root, "outside-local").apply { mkdirs() }
            val outsideTarget = File(outsideLocal, "Book/Ch 1/${NightPages.DIR}/$nightFileName").apply {
                parentFile!!.mkdirs()
                writeBytes("outside-local-root-payload".toByteArray())
            }
            val expectedBytes = outsideTarget.readBytes()
            val expectedSha = sha256Hex(outsideTarget)

            val linkedLocal = File(storageRoot, "local")
            Files.createSymbolicLink(linkedLocal.toPath(), outsideLocal.toPath())

            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = createRawService(serviceScope, storageRoot, linkedLocal)
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()

                done.found shouldBe emptyList()
                done.summary.all.chapters shouldBe 0

                val clearedDeferred = async(start = CoroutineStart.UNDISPATCHED) { service.cleared.first() }
                service.clear(readOnly = false)
                val cleared = withTimeout(10_000) { clearedDeferred.await() }
                cleared.chapters shouldBe 0
                cleared.bytes shouldBe 0L

                outsideTarget.exists() shouldBe true
                outsideTarget.readBytes() shouldBe expectedBytes
                sha256Hex(outsideTarget) shouldBe expectedSha
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `normal SAF document tree scan and clear are preserved`() {
        runBlocking {
            var nightDeleted = false
            var origDeleted = false
            val safNightFile = safUniFile(
                fileName = nightFileName,
                docId = "primary:Yomitori/local/Dr. Stone/Chapter 1/${NightPages.DIR}/$nightFileName",
                isDir = false,
                declaredLength = 123L,
                existsProvider = { !nightDeleted },
                onDelete = {
                    nightDeleted = true
                    true
                },
            )
            val safOrigFile = safUniFile(
                fileName = "001.orig.jpg",
                docId = "primary:Yomitori/local/Dr. Stone/Chapter 1/${NightPages.DIR}/001.orig.jpg",
                isDir = false,
                declaredLength = 456L,
                existsProvider = { !origDeleted },
                onDelete = {
                    origDeleted = true
                    true
                },
            )
            val safMatDir = safUniFile(
                fileName = NightPages.DIR,
                docId = "primary:Yomitori/local/Dr. Stone/Chapter 1/${NightPages.DIR}",
                isDir = true,
                childrenProvider = { listOf(safNightFile, safOrigFile).filter { it.exists() } },
            )
            val safChapterDir = safUniFile(
                fileName = "Chapter 1",
                docId = "primary:Yomitori/local/Dr. Stone/Chapter 1",
                isDir = true,
                childrenProvider = { listOf(safMatDir) },
            )
            val safMangaDir = safUniFile(
                fileName = "Dr. Stone",
                docId = "primary:Yomitori/local/Dr. Stone",
                isDir = true,
                childrenProvider = { listOf(safChapterDir) },
            )
            val safLocalDir = safUniFile(
                fileName = "local",
                docId = "primary:Yomitori/local",
                isDir = true,
                childrenProvider = { listOf(safMangaDir) },
            )
            val safBaseDir = safUniFile(
                fileName = "Yomitori",
                docId = "primary:Yomitori",
                isDir = true,
                childrenProvider = { listOf(safLocalDir) },
            )

            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns safBaseDir
                every { getLocalSourceDirectory() } returns safLocalDir
                every { getDownloadsDirectory() } returns null
            }
            val resolver = mockk<ContentResolver>(relaxed = true) {
                every { query(any(), any(), any(), any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { contentResolver } returns resolver
            }

            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = NightStorageService(
                    context = context,
                    scope = serviceScope,
                    runningNightChapters = { emptySet() },
                    queuedMangas = { emptyList() },
                    chapterDirOf = { _, _ -> null },
                    awaitOtherScan = {},
                    onCleared = { _, _, _ -> },
                    storageManagerProvider = { storageManager },
                )
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()

                done.found.map { it.usage.key } shouldContainExactly listOf("l/Dr. Stone/Chapter 1")
                done.summary.all.chapters shouldBe 1
                done.summary.all.bytes shouldBe 123L

                val clearedDeferred = async(start = CoroutineStart.UNDISPATCHED) { service.cleared.first() }
                service.clear(readOnly = false)
                val cleared = withTimeout(10_000) { clearedDeferred.await() }

                cleared.chapters shouldBe 1
                cleared.bytes shouldBe 123L
                cleared.failedChapters shouldBe 0
                nightDeleted shouldBe true
                origDeleted shouldBe false
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `clear cancelled while checking active chapter does not delete running night files`(
        @TempDir tempDir: Path,
    ) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }
            val realBook = File(localDir, "Real Book").apply { mkdirs() }
            val realChapter = File(realBook, "Ch 1").apply { mkdirs() }
            val realMat = File(realChapter, NightPages.DIR).apply { mkdirs() }
            val realNightBytes = "running-night-payload".toByteArray()
            val realNightFile = File(realMat, nightFileName).apply { writeBytes(realNightBytes) }

            val suspendOnActiveLookup = AtomicBoolean(false)
            val enteredLookup = CompletableDeferred<Unit>()
            val getChaptersByMangaId = mockk<GetChaptersByMangaId>(relaxed = true) {
                coEvery { await(7L) } coAnswers {
                    if (suspendOnActiveLookup.get()) {
                        enteredLookup.complete(Unit)
                        awaitCancellation()
                    } else {
                        emptyList()
                    }
                }
            }
            val baseUni = fileUniFile(storageRoot)
            val localUni = fileUniFile(localDir, parent = baseUni)
            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns baseUni
                every { getLocalSourceDirectory() } returns localUni
                every { getDownloadsDirectory() } returns null
            }
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = NightStorageService(
                    context = mockk<Context>(relaxed = true),
                    scope = serviceScope,
                    runningNightChapters = { setOf(42L) },
                    queuedMangas = {
                        listOf(
                            Manga.create().copy(
                                id = 7L,
                                title = "Real Book",
                                url = "Real Book",
                                source = LocalSource.ID,
                            ),
                        )
                    },
                    chapterDirOf = { _, _ -> null },
                    awaitOtherScan = {},
                    onCleared = { _, _, _ -> },
                    storageManagerProvider = { storageManager },
                    getChaptersByMangaIdProvider = { getChaptersByMangaId },
                )
                service.refresh(force = true)
                withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()

                suspendOnActiveLookup.set(true)
                service.clear(readOnly = false)
                withTimeout(10_000) { enteredLookup.await() }
                serviceScope.coroutineContext[Job]!!.cancelAndJoin()

                realNightFile.exists() shouldBe true
                realNightFile.readBytes() shouldBe realNightBytes
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `clear cancelled mid-loop invokes onCleared with all=false and only already-cleared chapterIds`(
        @TempDir tempDir: Path,
    ) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }
            val realBook = File(localDir, "Real Book").apply { mkdirs() }

            val ch1Mat = File(realBook, "Ch 1/${NightPages.DIR}").apply { mkdirs() }
            val ch1File = File(ch1Mat, nightFileName).apply { writeBytes("chapter-1-night".toByteArray()) }
            val ch2Mat = File(realBook, "Ch 2/${NightPages.DIR}").apply { mkdirs() }
            val ch2File = File(ch2Mat, nightFileName).apply { writeBytes("chapter-2-night".toByteArray()) }

            val manga = Manga.create().copy(
                id = 17L,
                title = "Real Book",
                url = "Real Book",
                source = LocalSource.ID,
            )
            val chapters = listOf(
                Chapter.create().copy(id = 101L, mangaId = 17L, name = "Ch 1", url = "Real Book/Ch 1"),
                Chapter.create().copy(id = 102L, mangaId = 17L, name = "Ch 2", url = "Real Book/Ch 2"),
            )
            val getChaptersByMangaId = mockk<GetChaptersByMangaId>(relaxed = true) {
                coEvery { await(17L) } returns chapters
            }
            val baseUni = fileUniFile(storageRoot)
            val localUni = fileUniFile(localDir, parent = baseUni)
            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns baseUni
                every { getLocalSourceDirectory() } returns localUni
                every { getDownloadsDirectory() } returns null
            }

            val clearCalls = AtomicInteger(0)
            val reportedCleared = CompletableDeferred<Pair<Set<Long>, Boolean>>()
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val service = NightStorageService(
                    context = mockk<Context>(relaxed = true),
                    scope = serviceScope,
                    runningNightChapters = {
                        if (clearCalls.incrementAndGet() == 2) {
                            serviceScope.cancel()
                        }
                        emptySet()
                    },
                    queuedMangas = { listOf(manga) },
                    chapterDirOf = { _, _ -> null },
                    awaitOtherScan = {},
                    onCleared = { clearedIds, all, _ ->
                        reportedCleared.complete(clearedIds to all)
                    },
                    storageManagerProvider = { storageManager },
                    getChaptersByMangaIdProvider = { getChaptersByMangaId },
                )
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first {
                        it is NightStorageService.State.Done || it is NightStorageService.State.Failed
                    }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()
                done.found.size shouldBe 2

                service.clear(readOnly = false)
                val (clearedIds, allFlag) = withTimeout(10_000) { reportedCleared.await() }
                serviceScope.coroutineContext[Job]!!.join()

                allFlag shouldBe false
                clearedIds.size shouldBe 1
                (ch1File.exists() xor ch2File.exists()) shouldBe true
                val expectedClearedId = if (!ch1File.exists()) 101L else 102L
                clearedIds shouldBe setOf(expectedClearedId)
            } finally {
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun `scanNow and updateNow rethrow fatal Error instead of swallowing into Failed state`(
        @TempDir tempDir: Path,
    ) {
        runBlocking {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }

            // 1. scanNow rethrows Error without transitioning to State.Failed.
            run {
                val uncaught = CompletableDeferred<Throwable>()
                val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
                val baseUni = fileUniFile(storageRoot)
                val localUni = fileUniFile(localDir, parent = baseUni)
                val storageManager = mockk<StorageManager> {
                    every { changes } returns MutableSharedFlow()
                    every { getBaseDirectory() } returns baseUni
                    every { getLocalSourceDirectory() } returns localUni
                    every { getDownloadsDirectory() } returns null
                }
                val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
                try {
                    val service = NightStorageService(
                        context = mockk<Context>(relaxed = true),
                        scope = serviceScope,
                        runningNightChapters = { emptySet() },
                        queuedMangas = { emptyList() },
                        chapterDirOf = { _, _ -> null },
                        awaitOtherScan = { throw AssertionError("scan-fatal-error") },
                        onCleared = { _, _, _ -> },
                        storageManagerProvider = { storageManager },
                    )
                    service.refresh(force = true)
                    val thrown = withTimeout(10_000) { uncaught.await() }
                    thrown.shouldBeInstanceOf<AssertionError>()
                    thrown.message shouldBe "scan-fatal-error"
                    (service.state.value is NightStorageService.State.Failed) shouldBe false
                } finally {
                    serviceScope.cancel()
                }
            }

            // 2. updateNow rethrows Error without transitioning to State.Failed.
            run {
                val uncaught = CompletableDeferred<Throwable>()
                val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
                val throwOnUpdate = AtomicBoolean(false)
                val baseUni = fileUniFile(storageRoot)
                val localUni = fileUniFile(localDir, parent = baseUni)
                val storageManager = mockk<StorageManager> {
                    every { changes } returns MutableSharedFlow()
                    every { getBaseDirectory() } returns baseUni
                    every { getLocalSourceDirectory() } returns localUni
                    every { getDownloadsDirectory() } returns null
                }
                val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
                try {
                    val service = NightStorageService(
                        context = mockk<Context>(relaxed = true),
                        scope = serviceScope,
                        runningNightChapters = { emptySet() },
                        queuedMangas = {
                            if (throwOnUpdate.get()) throw AssertionError("update-fatal-error")
                            emptyList()
                        },
                        chapterDirOf = { _, _ -> null },
                        awaitOtherScan = {},
                        onCleared = { _, _, _ -> },
                        storageManagerProvider = { storageManager },
                    )
                    service.refresh(force = true)
                    withTimeout(10_000) {
                        service.state.first { it is NightStorageService.State.Done }
                    }

                    throwOnUpdate.set(true)
                    service.refresh(force = false)
                    val thrown = withTimeout(10_000) { uncaught.await() }
                    thrown.shouldBeInstanceOf<AssertionError>()
                    thrown.message shouldBe "update-fatal-error"
                    service.state.value.shouldBeInstanceOf<NightStorageService.State.Done>()
                } finally {
                    serviceScope.cancel()
                }
            }
        }
    }

    @Test
    fun `NightPages Index invalidate blocks stale snapshot publication and prepare rethrows Error`(
        @TempDir tempDir: Path,
    ) {
        val page = "001.jpg"
        val chapterFile = File(tempDir.toFile(), "Ch 1").apply { mkdirs() }
        val sourceFile = File(chapterFile, page).apply { writeBytes("neutral-source-image".toByteArray()) }
        val matFile = File(chapterFile, NightPages.DIR).apply { mkdirs() }
        File(matFile, NightPages.levelName(page, NightLevel.STANDARD)).writeBytes("std".toByteArray())
        File(matFile, NightPages.levelName(page, NightLevel.MORE)).writeBytes("more".toByteArray())
        NightPolicy.names(page, "a".repeat(32), moreDistinct = true).forEach { proofName ->
            File(matFile, proofName).writeBytes("proof".toByteArray())
        }
        val revision = NightSourceRevision.Revision("b".repeat(32), committed = true, capturedEpoch = null)
        File(matFile, NightSourceRevision.fileName(page)).writeBytes(NightSourceRevision.encode(revision))

        val chapterUni = fileUniFile(chapterFile)
        val sourceUni = fileUniFile(sourceFile, parent = chapterUni)
        val index = NightPages.Index()

        // 1. Fatal Error inside prepare() propagates instead of being cached as negative null.
        val failingSource = mockk<UniFile>(relaxed = true) {
            every { name } returns page
            every { uri } returns sourceUni.uri
            every { isFile } returns true
            every { length() } returns sourceFile.length()
            every { lastModified() } throws AssertionError("prepare-fatal")
        }
        val error = assertThrows<AssertionError> {
            index.refreshPrepared(chapterUni, listOf(page to failingSource))
        }
        error.message shouldBe "prepare-fatal"
        index.cachedPage(chapterUni, page) shouldBe null

        // 2. Successful refreshPrepared populates cachedPage, and invalidate() synchronized on refreshLock
        // waits for an in-flight refreshPrepared and clears its snapshot rather than being overwritten by it.
        val enteredSnapshotRead = CountDownLatch(1)
        val releaseSnapshotRead = CountDownLatch(1)
        val blockingChapterUni = mockk<UniFile>(relaxed = true) {
            every { name } returns chapterUni.name
            every { filePath } returns chapterUni.filePath
            every { uri } returns chapterUni.uri
            every { findFile(NightPages.DIR) } answers {
                enteredSnapshotRead.countDown()
                releaseSnapshotRead.await(5, TimeUnit.SECONDS)
                chapterUni.findFile(NightPages.DIR)
            }
        }
        val refreshFailure = AtomicReference<Throwable?>(null)
        val refreshThread = thread(name = "index-refresh-thread") {
            try {
                index.refreshPrepared(blockingChapterUni, listOf(page to sourceUni))
            } catch (t: Throwable) {
                refreshFailure.set(t)
            }
        }
        enteredSnapshotRead.await(5, TimeUnit.SECONDS) shouldBe true

        val invalidateStarted = CountDownLatch(1)
        val invalidateDone = CountDownLatch(1)
        val invalidateThread = thread(name = "index-invalidate-thread") {
            invalidateStarted.countDown()
            index.invalidate()
            invalidateDone.countDown()
        }
        invalidateStarted.await(5, TimeUnit.SECONDS) shouldBe true
        // invalidate() must wait on refreshLock while refreshPrepared is still running.
        invalidateDone.await(50, TimeUnit.MILLISECONDS) shouldBe false

        releaseSnapshotRead.countDown()
        refreshThread.join(5_000)
        invalidateThread.join(5_000)
        refreshFailure.get() shouldBe null
        invalidateDone.count shouldBe 0L
        index.cachedPage(blockingChapterUni, page) shouldBe null

        // Subsequent normal refreshPrepared succeeds and is visible via cachedPage until invalidated.
        index.refreshPrepared(chapterUni, listOf(page to sourceUni))
        index.cachedPage(chapterUni, page) shouldNotBe null
        index.invalidate()
        index.cachedPage(chapterUni, page) shouldBe null
    }

    @Test
    fun `clear and updateNow propagate fatal Error from listFiles chapterDirOf and SAF root uri`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking<Unit> {
        // 1. Fatal AssertionError from matDir.listFiles() during clear propagates to CoroutineExceptionHandler.
        run {
            val failListOnClear = AtomicBoolean(false)
            val safNightFile = safUniFile(
                fileName = nightFileName,
                docId = "primary:Yomitori/local/Book/Ch 1/${NightPages.DIR}/$nightFileName",
                isDir = false,
                declaredLength = 64L,
            )
            val safMatDir = safUniFile(
                fileName = NightPages.DIR,
                docId = "primary:Yomitori/local/Book/Ch 1/${NightPages.DIR}",
                isDir = true,
                childrenProvider = {
                    if (failListOnClear.get()) throw AssertionError("fatal-list-files")
                    listOf(safNightFile)
                },
            )
            val safChapterDir = safUniFile(
                fileName = "Ch 1",
                docId = "primary:Yomitori/local/Book/Ch 1",
                isDir = true,
                childrenProvider = { listOf(safMatDir) },
            )
            val safMangaDir = safUniFile(
                fileName = "Book",
                docId = "primary:Yomitori/local/Book",
                isDir = true,
                childrenProvider = { listOf(safChapterDir) },
            )
            val safLocalDir = safUniFile(
                fileName = "local",
                docId = "primary:Yomitori/local",
                isDir = true,
                childrenProvider = { listOf(safMangaDir) },
            )
            val safBaseDir = safUniFile(
                fileName = "Yomitori",
                docId = "primary:Yomitori",
                isDir = true,
                childrenProvider = { listOf(safLocalDir) },
            )
            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns safBaseDir
                every { getLocalSourceDirectory() } returns safLocalDir
                every { getDownloadsDirectory() } returns null
            }
            val resolver = mockk<ContentResolver>(relaxed = true) {
                every { query(any(), any(), any(), any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { contentResolver } returns resolver
            }
            val uncaught = CompletableDeferred<Throwable>()
            val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            try {
                val service = NightStorageService(
                    context = context,
                    scope = serviceScope,
                    runningNightChapters = { emptySet() },
                    queuedMangas = { emptyList() },
                    chapterDirOf = { _, _ -> null },
                    awaitOtherScan = {},
                    onCleared = { _, _, _ -> },
                    storageManagerProvider = { storageManager },
                )
                service.refresh(force = true)
                val done = withTimeout(10_000) {
                    service.state.first { it is NightStorageService.State.Done }
                }.shouldBeInstanceOf<NightStorageService.State.Done>()
                done.found.size shouldBe 1

                failListOnClear.set(true)
                service.clear(readOnly = false)
                val thrown = withTimeout(10_000) { uncaught.await() }
                thrown.shouldBeInstanceOf<AssertionError>()
                thrown.message shouldBe "fatal-list-files"
            } finally {
                serviceScope.cancel()
            }
        }

        // 2. Fatal AssertionError from chapterDirOf inside remeasure propagates out of updateNow.
        run {
            val root = tempDir.toFile()
            val storageRoot = File(root, "storage-remeasure").apply { mkdirs() }
            val localDir = File(storageRoot, "local").apply { mkdirs() }
            val baseUni = fileUniFile(storageRoot)
            val localUni = fileUniFile(localDir, parent = baseUni)
            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns baseUni
                every { getLocalSourceDirectory() } returns localUni
                every { getDownloadsDirectory() } returns null
            }
            val failChapterDir = AtomicBoolean(false)
            val uncaught = CompletableDeferred<Throwable>()
            val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            try {
                val service = NightStorageService(
                    context = mockk<Context>(relaxed = true),
                    scope = serviceScope,
                    runningNightChapters = { emptySet() },
                    queuedMangas = { emptyList() },
                    chapterDirOf = { _, _ ->
                        if (failChapterDir.get()) throw AssertionError("fatal-chapter-dir")
                        null
                    },
                    awaitOtherScan = {},
                    onCleared = { _, _, _ -> },
                    storageManagerProvider = { storageManager },
                )
                service.refresh(force = true)
                withTimeout(10_000) {
                    service.state.first { it is NightStorageService.State.Done }
                }

                val manga = Manga.create().copy(id = 1L, title = "Book", url = "Book", source = LocalSource.ID)
                val chapter = Chapter.create().copy(id = 10L, mangaId = 1L, name = "Ch 1", url = "Book/Ch 1")
                service.chapterChanged(manga, chapter)
                failChapterDir.set(true)
                service.refresh(force = false)
                val thrown = withTimeout(10_000) { uncaught.await() }
                thrown.shouldBeInstanceOf<AssertionError>()
                thrown.message shouldBe "fatal-chapter-dir"
            } finally {
                serviceScope.cancel()
            }
        }

        // 3. Fatal AssertionError from SAF root.uri in verifyEntryBoundary propagates rather than becoming IOException.
        run {
            val failRootUriInVerify = AtomicBoolean(false)
            val safNightFile = safUniFile(
                fileName = nightFileName,
                docId = "primary:Yomitori/local/Book/Ch 1/${NightPages.DIR}/$nightFileName",
                isDir = false,
                declaredLength = 64L,
            )
            val safMatDir = safUniFile(
                fileName = NightPages.DIR,
                docId = "primary:Yomitori/local/Book/Ch 1/${NightPages.DIR}",
                isDir = true,
                childrenProvider = { listOf(safNightFile) },
            )
            val safChapterDir = safUniFile(
                fileName = "Ch 1",
                docId = "primary:Yomitori/local/Book/Ch 1",
                isDir = true,
                childrenProvider = { listOf(safMatDir) },
            )
            val safMangaDir = safUniFile(
                fileName = "Book",
                docId = "primary:Yomitori/local/Book",
                isDir = true,
                childrenProvider = { listOf(safChapterDir) },
            )
            val safLocalDir = safUniFile(
                fileName = "local",
                docId = "primary:Yomitori/local",
                isDir = true,
                childrenProvider = { listOf(safMangaDir) },
            )
            val localUri = safLocalDir.uri
            every { safLocalDir.uri } answers {
                if (failRootUriInVerify.get()) {
                    val topCaller = Thread.currentThread().stackTrace.firstOrNull {
                        it.className == NightStorageService::class.java.name ||
                            it.className == LocalSourcePath::class.java.name
                    }
                    if (
                        topCaller?.className == NightStorageService::class.java.name &&
                        topCaller.methodName == "verifyEntryBoundary"
                    ) {
                        throw AssertionError("fatal-root-uri")
                    }
                }
                localUri
            }
            val safBaseDir = safUniFile(
                fileName = "Yomitori",
                docId = "primary:Yomitori",
                isDir = true,
                childrenProvider = { listOf(safLocalDir) },
            )
            val storageManager = mockk<StorageManager> {
                every { changes } returns MutableSharedFlow()
                every { getBaseDirectory() } returns safBaseDir
                every { getLocalSourceDirectory() } returns safLocalDir
                every { getDownloadsDirectory() } returns null
            }
            val resolver = mockk<ContentResolver>(relaxed = true) {
                every { query(any(), any(), any(), any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { contentResolver } returns resolver
            }
            val uncaught = CompletableDeferred<Throwable>()
            val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            try {
                val service = NightStorageService(
                    context = context,
                    scope = serviceScope,
                    runningNightChapters = { emptySet() },
                    queuedMangas = { emptyList() },
                    chapterDirOf = { _, _ -> null },
                    awaitOtherScan = {},
                    onCleared = { _, _, _ -> },
                    storageManagerProvider = { storageManager },
                )
                service.refresh(force = true)
                withTimeout(10_000) {
                    service.state.first { it is NightStorageService.State.Done }
                }

                failRootUriInVerify.set(true)
                service.clear(readOnly = false)
                val thrown = withTimeout(10_000) { uncaught.await() }
                thrown.shouldBeInstanceOf<AssertionError>()
                thrown.message shouldBe "fatal-root-uri"
            } finally {
                serviceScope.cancel()
            }
        }
    }

    private fun createRawService(
        scope: CoroutineScope,
        storageRoot: File,
        localDir: File,
    ): NightStorageService {
        val baseUni = fileUniFile(storageRoot)
        val localUni = fileUniFile(localDir, parent = baseUni)
        val storageManager = mockk<StorageManager> {
            every { changes } returns MutableSharedFlow()
            every { getBaseDirectory() } returns baseUni
            every { getLocalSourceDirectory() } returns localUni
            every { getDownloadsDirectory() } returns null
        }
        return NightStorageService(
            context = mockk<Context>(relaxed = true),
            scope = scope,
            runningNightChapters = { emptySet() },
            queuedMangas = { emptyList() },
            chapterDirOf = { _, _ -> null },
            awaitOtherScan = {},
            onCleared = { _, _, _ -> },
            storageManagerProvider = { storageManager },
        )
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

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

    private fun safUniFile(
        fileName: String,
        docId: String,
        isDir: Boolean,
        declaredLength: Long = 0L,
        authorityName: String = "com.example.saf.documents",
        existsProvider: () -> Boolean = { true },
        childrenProvider: () -> List<UniFile> = { emptyList() },
        onDelete: () -> Boolean = { false },
    ): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "content"
            every { authority } returns authorityName
            every { isHierarchical } returns false
            every { path } returns "/tree/primary%3AYomitori/document/$docId"
            every { this@mockk.toString() } returns "content://$authorityName/tree/primary%3AYomitori/document/$docId"
        }
        return mockk(relaxed = true) {
            every { name } returns fileName
            every { filePath } returns null
            every { uri } returns fakeUri
            every { exists() } answers { existsProvider() }
            every { isDirectory } returns isDir
            every { isFile } returns !isDir
            every { length() } returns declaredLength
            every { delete() } answers { onDelete() }
            every { listFiles() } answers { childrenProvider().toTypedArray() }
            every { findFile(any()) } answers {
                val target = firstArg<String>()
                childrenProvider().firstOrNull { it.name == target }
            }
        }
    }

    companion object {
        @BeforeAll
        @JvmStatic
        fun registerInjektDefaults() {
            if (runCatching { Injekt.get<GetFavorites>() }.isFailure) {
                Injekt.addSingleton(mockk<GetFavorites>(relaxed = true) { coEvery { await() } returns emptyList() })
            }
            if (runCatching { Injekt.get<MangaRepository>() }.isFailure) {
                Injekt.addSingleton(
                    mockk<MangaRepository>(relaxed = true) {
                        coEvery { getReadMangaNotInLibrary() } returns emptyList()
                    },
                )
            }
        }
    }
}

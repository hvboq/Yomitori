package eu.kanade.tachiyomi.data.translation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.nightread.NightGovernor
import eu.kanade.tachiyomi.data.nightread.NightSourceRevision
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class PageTranslatorContainmentTest {

    @Test
    fun `raw file storage blocks page, dangling, grandparent, and TOCTOU symlinks without altering external bytes`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val secretBytes = "do-not-modify".toByteArray()
        val secret = File(outside, "secret.png").apply { writeBytes(secretBytes) }
        val chapterDir = File(root, "chapter").apply { mkdirs() }
        val linkedPage = File(chapterDir, "001.png")
        Files.createSymbolicLink(linkedPage.toPath(), secret.toPath())

        val ctx = mockk<Context>(relaxed = true)
        val chapterUni = fileUniFile(chapterDir)
        val linkedUni = fileUniFile(linkedPage, chapterUni)

        LocalChapterStorage.findContainedFile(chapterUni, "001.png").shouldBeNull()
        shouldThrow<IOException> { LocalChapterStorage.findExistingFileStrict(chapterUni, "001.png") }
        shouldThrow<IOException> { LocalChapterStorage.openInputStream(ctx, chapterUni, linkedUni, "001.png") }
        shouldThrow<IOException> {
            LocalChapterStorage.openTruncatingOutputStream(ctx, chapterUni, linkedUni, "001.png")
        }
        LocalChapterStorage.findOrCreateContainedFile(chapterUni, "001.png", allowDotFile = false).shouldBeNull()
        LocalChapterStorage.deleteContainedFile(chapterUni, linkedUni, "001.png", allowDotFile = false) shouldBe false

        // Dangling symlink cannot create target file.
        val danglingTarget = File(outside, "never-created.txt")
        Files.createSymbolicLink(File(chapterDir, ".yakuyomi_errors.txt").toPath(), danglingTarget.toPath())
        LocalChapterStorage.findOrCreateContainedFile(chapterUni, ".yakuyomi_errors.txt").shouldBeNull()
        danglingTarget.exists() shouldBe false

        // TOCTOU swap after discovery is blocked by NOFOLLOW_LINKS.
        val realPage = File(chapterDir, "002.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val discovered = LocalChapterStorage.findContainedFile(chapterUni, "002.png")!!
        Files.delete(realPage.toPath())
        Files.createSymbolicLink(realPage.toPath(), secret.toPath())
        shouldThrow<IOException> { LocalChapterStorage.openInputStream(ctx, chapterUni, discovered, "002.png") }
        shouldThrow<IOException> {
            LocalChapterStorage.openTruncatingOutputStream(ctx, chapterUni, discovered, "002.png")
        }
        LocalChapterStorage.deleteContainedFile(chapterUni, discovered, "002.png", allowDotFile = false) shouldBe false
        LocalChapterStorage.renameContainedFile(chapterUni, discovered, "002.png", "003.png", false) shouldBe false

        // Grandparent symlink (chapter -> outside) blocks standalone openInputStreamNoFollow on .yakuyomi child.
        val outsideChapter = File(outside, "ext-chapter").apply { mkdirs() }
        val outsideMat = File(outsideChapter, ".yakuyomi").apply { mkdirs() }
        File(outsideMat, "rev.bin").writeBytes(secretBytes)
        val linkedChapter = File(root, "linked-chapter")
        Files.createSymbolicLink(linkedChapter.toPath(), outsideChapter.toPath())
        shouldThrow<IOException> {
            LocalChapterStorage.openInputStreamNoFollow(fileUniFile(File(linkedChapter, ".yakuyomi/rev.bin")))
        }
        secret.readBytes() shouldBe secretBytes
    }

    @Test
    fun `yakuyomi directory symlink and sidecar symlinks preserve external bytes`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val outsideDir = File(root, "outside-mat").apply { mkdirs() }
        val sentinelBytes = "sentinel-outside".toByteArray()
        val sentinel = File(outsideDir, "sentinel.bin").apply { writeBytes(sentinelBytes) }
        val chapterDir = File(root, "chapter").apply { mkdirs() }
        File(chapterDir, "001.png").writeBytes(byteArrayOf(9, 8, 7, 6))
        val linkedMat = File(chapterDir, ".yakuyomi")
        Files.createSymbolicLink(linkedMat.toPath(), outsideDir.toPath())

        val ctx = mockk<Context>(relaxed = true)
        val chapterUni = fileUniFile(chapterDir)
        val linkedMatUni = fileUniFile(linkedMat, chapterUni)

        LocalChapterStorage.findOrCreateContainedDirectory(chapterUni, ".yakuyomi").shouldBeNull()
        shouldThrow<IOException> { LocalChapterStorage.findExistingDirectoryStrict(chapterUni, ".yakuyomi") }
        val captureIo = CapturedSourceUniFileIo(ctx, chapterUni, linkedMatUni)
        shouldThrow<IOException> { captureIo.materialNames() }
        shouldThrow<IOException> { captureIo.createMaterial("probe.bin", byteArrayOf(1)) }
        shouldThrow<IOException> { captureIo.replaceMaterial("sentinel.bin", byteArrayOf(1)) }
        shouldThrow<IOException> { captureIo.deleteMaterial("sentinel.bin") }
        shouldThrow<IOException> { PartialPageStore.forUniFile(ctx, chapterUni, linkedMatUni).load("001.png") }
        shouldThrow<IOException> { NightSourceRevision.begin(ctx, chapterUni, linkedMatUni, "001.png") }
        outsideDir.listFiles()?.map { it.name } shouldBe listOf("sentinel.bin")
        sentinel.readBytes() shouldBe sentinelBytes

        // Real .yakuyomi containing symlinked material, revision, and page targets.
        Files.delete(linkedMat.toPath())
        val realMat = File(chapterDir, ".yakuyomi").apply { mkdirs() }
        val revName = NightSourceRevision.fileName("001.png")
        Files.createSymbolicLink(File(realMat, "linked.bin").toPath(), sentinel.toPath())
        Files.createSymbolicLink(File(realMat, revName).toPath(), sentinel.toPath())
        Files.delete(File(chapterDir, "001.png").toPath())
        Files.createSymbolicLink(File(chapterDir, "001.png").toPath(), sentinel.toPath())

        val realMatUni = fileUniFile(realMat, chapterUni)
        val realIo = CapturedSourceUniFileIo(ctx, chapterUni, realMatUni)
        realIo.materialNames() shouldBe emptySet()
        realIo.createMaterial("linked.bin", byteArrayOf(1)) shouldBe false
        realIo.replaceMaterial("linked.bin", byteArrayOf(1)) shouldBe false
        realIo.replacePage("001.png", byteArrayOf(1)) shouldBe false
        shouldThrow<IOException> { realIo.readMaterial("linked.bin", 1024) }
        shouldThrow<IOException> { realIo.readPage("001.png", 1024) }
        shouldThrow<IOException> { realIo.deleteMaterial("linked.bin") }
        shouldThrow<IOException> { NightSourceRevision.begin(ctx, chapterUni, realMatUni, "001.png") }
        sentinel.readBytes() shouldBe sentinelBytes
    }

    @Test
    fun `page translator rejects external page and yakuyomi symlinks before OCR or server calls`(
        @TempDir tempDir: Path,
    ) = runBlocking<Unit> {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val secretBytes = "secret-external-page".toByteArray()
        val secret = File(outside, "secret.png").apply { writeBytes(secretBytes) }

        val pageLinkChapter = File(root, "chapter-page-link").apply { mkdirs() }
        Files.createSymbolicLink(File(pageLinkChapter, "001.png").toPath(), secret.toPath())
        val engine = mockk<TranslationEngineService> { coEvery { ensureModelsResolvable(any()) } returns true }
        val translator = createTranslator(engine)
        val pageLinkUni = fileUniFile(pageLinkChapter)

        translator.translateChapterDetailed(pageLinkUni, "boxfill").let {
            it.translatedPages shouldBe 0
            it.failureCode shouldBe TranslationFailureCode.NO_PAGES
        }
        translator.translateSinglePageDetailed(pageLinkUni, "001.png", "boxfill").result shouldBe
            PageTranslator.SinglePageResult.NOT_TRANSLATED
        translator.reRenderChapter(pageLinkUni, PageTranslator.ORIGINAL_METHOD) shouldBe 0
        translator.reRenderPage(pageLinkUni, "001.png", PageTranslator.ORIGINAL_METHOD) shouldBe false
        translator.renderNightChapter(pageLinkUni, mockk<NightGovernor>(relaxed = true)) shouldBe 0

        val outsideMat = File(root, "outside-mat").apply { mkdirs() }
        val keep = File(outsideMat, "keep.txt").apply { writeBytes(secretBytes) }
        val matLinkChapter = File(root, "chapter-mat-link").apply { mkdirs() }
        File(matLinkChapter, "001.png").writeBytes(byteArrayOf(1, 2, 3, 4))
        Files.createSymbolicLink(File(matLinkChapter, ".yakuyomi").toPath(), outsideMat.toPath())
        val matLinkUni = fileUniFile(matLinkChapter)

        translator.ensureMaterialsDir(matLinkUni) shouldBe false
        translator.hasReRenderMaterials(matLinkUni, "001.png") shouldBe false
        translator.storedInpaintMethod(matLinkUni).shouldBeNull()
        translator.originalForPreview(matLinkUni, "001.png").shouldBeNull()
        shouldThrow<IOException> { translator.translateChapterDetailed(matLinkUni, "boxfill") }
        translator.translateSinglePageDetailed(matLinkUni, "001.png", "boxfill").let {
            it.result shouldBe PageTranslator.SinglePageResult.NOT_TRANSLATED
            it.failureCode shouldBe TranslationFailureCode.STORAGE
        }
        shouldThrow<IOException> { translator.reRenderChapter(matLinkUni, PageTranslator.ORIGINAL_METHOD) }
        shouldThrow<IOException> { translator.reRenderPage(matLinkUni, "001.png", PageTranslator.ORIGINAL_METHOD) }
        shouldThrow<IOException> {
            translator.renderNightChapter(matLinkUni, mockk<NightGovernor>(relaxed = true))
        }

        coVerify(exactly = 0) { engine.translateStoredPage(any(), any(), any(), any(), any()) }
        secret.readBytes() shouldBe secretBytes
        outsideMat.listFiles()?.map { it.name } shouldBe listOf("keep.txt")
        keep.readBytes() shouldBe secretBytes
    }

    @Test
    fun `normal raw files and SAF document trees preserve read, write, and truncation`(@TempDir tempDir: Path) {
        val chapterDir = File(tempDir.toFile(), "normal-chapter").apply { mkdirs() }
        val ctx = mockk<Context>(relaxed = true)
        val chapterUni = fileUniFile(chapterDir)

        val matUni = LocalChapterStorage.findOrCreateContainedDirectory(chapterUni, ".yakuyomi")!!
        val fileUni = LocalChapterStorage.findOrCreateContainedFile(matUni, "001.json")!!
        LocalChapterStorage.openTruncatingOutputStream(ctx, matUni, fileUni, "001.json", true)!!
            .use { it.write("long-payload-12345".toByteArray()) }
        LocalChapterStorage.openTruncatingOutputStream(ctx, matUni, fileUni, "001.json", true)!!
            .use { it.write("short".toByteArray()) }
        LocalChapterStorage.openInputStream(ctx, matUni, fileUni, "001.json", true)!!
            .use { it.readBytes().decodeToString() } shouldBe "short"
        LocalChapterStorage.deleteContainedFile(matUni, fileUni, "001.json") shouldBe true

        val resolver = mockk<ContentResolver>()
        val safCtx = mockk<Context> { every { contentResolver } returns resolver }
        val written = ByteArrayOutputStream()
        val safPage = safUniFile("001.png", "primary:Yomitori/ch1/001.png", isDir = false)
        val foreign = safUniFile(
            "001.png",
            "primary:Yomitori/ch1/001.png",
            false,
            authorityName = "com.example.other",
        )
        val safChapter = safUniFile("ch1", "primary:Yomitori/ch1", isDir = true, children = listOf(safPage))
        val safPageUri = safPage.uri
        every { resolver.openInputStream(safPageUri) } returns ByteArrayInputStream("saf-bytes".toByteArray())
        every { resolver.openOutputStream(safPageUri, "wt") } returns written

        LocalChapterStorage.findContainedFile(safChapter, "001.png") shouldBe safPage
        LocalChapterStorage.openInputStream(safCtx, safChapter, safPage, "001.png")!!
            .use { it.readBytes().decodeToString() } shouldBe "saf-bytes"
        LocalChapterStorage.openTruncatingOutputStream(safCtx, safChapter, safPage, "001.png")!!
            .use { it.write("updated".toByteArray()) }
        written.toByteArray().decodeToString() shouldBe "updated"
        verify(exactly = 1) { resolver.openOutputStream(safPageUri, "wt") }
        LocalChapterStorage.isContainedFile(safChapter, foreign, "001.png") shouldBe false
        shouldThrow<IOException> { LocalChapterStorage.openUri(safCtx, safChapter, foreign.uri) }
        shouldThrow<IOException> {
            LocalChapterStorage.openTruncatingOutputStream(safCtx, safChapter, foreign, "001.png")
        }
    }

    @Test
    fun `listContainedFiles and listContainedFileNames enforce containment, nameFilter, and onUnnamed fail-closed`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val secret = File(outside, "secret.png").apply { writeBytes("secret".toByteArray()) }
        val chapterDir = File(root, "chapter").apply { mkdirs() }
        val matDir = File(chapterDir, ".yakuyomi").apply { mkdirs() }
        File(matDir, "001.orig.png").writeBytes(byteArrayOf(1))
        File(matDir, "capture-a.prepare").writeBytes(byteArrayOf(2))
        File(matDir, "partial-b.record").writeBytes(byteArrayOf(3))
        File(matDir, ".hidden").writeBytes(byteArrayOf(4))
        File(matDir, "nested-dir").mkdir()
        Files.createSymbolicLink(File(matDir, "capture-link.prepare").toPath(), secret.toPath())
        Files.createSymbolicLink(
            File(matDir, "partial-dangling.record").toPath(),
            File(outside, "does-not-exist").toPath(),
        )

        val chapterUni = fileUniFile(chapterDir)
        val matUni = fileUniFile(matDir, chapterUni)

        val allExpected = setOf("001.orig.png", "capture-a.prepare", "partial-b.record", ".hidden")
        LocalChapterStorage.listContainedFiles(matUni, allowDotFile = true)?.map { it.name }?.toSet() shouldBe
            allExpected
        LocalChapterStorage.listContainedFileNames(matUni, allowDotFile = true) shouldBe allExpected
        LocalChapterStorage.listContainedFileNames(matUni, allowDotFile = false) shouldBe
            setOf("001.orig.png", "capture-a.prepare", "partial-b.record")
        LocalChapterStorage.listContainedFileNames(
            matUni,
            allowDotFile = true,
            nameFilter = { it.startsWith("capture-") },
        ) shouldBe setOf("capture-a.prepare")

        // Symlinked .yakuyomi and grandparent symlinked chapter both return null even when filtered.
        val linkedMatChapter = File(root, "linked-mat-chapter").apply { mkdirs() }
        val linkedMat = File(linkedMatChapter, ".yakuyomi")
        Files.createSymbolicLink(linkedMat.toPath(), matDir.toPath())
        val linkedMatUni = fileUniFile(linkedMat, fileUniFile(linkedMatChapter))
        LocalChapterStorage.listContainedFileNames(
            linkedMatUni,
            allowDotFile = true,
            nameFilter = { it.startsWith("capture-") },
        ).shouldBeNull()

        val linkedChapter = File(root, "linked-chapter")
        Files.createSymbolicLink(linkedChapter.toPath(), chapterDir.toPath())
        val grandparentMatUni = fileUniFile(File(linkedChapter, ".yakuyomi"))
        LocalChapterStorage.listContainedFileNames(
            grandparentMatUni,
            allowDotFile = true,
            nameFilter = { it.startsWith("capture-") },
        ).shouldBeNull()

        // Unnamed file:// entry triggers onUnnamed BEFORE nameFilter even when filter rejects everything.
        val unnamedRaw = mockk<UniFile>(relaxed = true) { every { name } returns null }
        val rawWithUnnamed = fileUniFile(matDir, chapterUni).also { dir ->
            every { dir.listFiles() } returns arrayOf(fileUniFile(File(matDir, "001.orig.png"), dir), unnamedRaw)
        }
        shouldThrow<IOException> {
            LocalChapterStorage.listContainedFileNames(
                rawWithUnnamed,
                allowDotFile = true,
                nameFilter = { it.startsWith("capture-") },
                onUnnamed = { throw IOException("Unnamed file:// entry") },
            )
        }

        // SAF content:// skips unrelated child.isFile, blocks foreign authority, and runs onUnnamed before filter.
        val safCapture = safUniFile("capture-1.prepare", "primary:Yomitori/ch1/.yakuyomi/capture-1.prepare", false)
        val safOther = safUniFile("001.orig.png", "primary:Yomitori/ch1/.yakuyomi/001.orig.png", false)
        val safForeign = safUniFile(
            "capture-foreign.prepare",
            "primary:Yomitori/ch1/.yakuyomi/capture-foreign.prepare",
            false,
            authorityName = "com.example.other",
        )
        val safMat = safUniFile(
            ".yakuyomi",
            "primary:Yomitori/ch1/.yakuyomi",
            isDir = true,
            children = listOf(safCapture, safOther, safForeign),
        )
        LocalChapterStorage.listContainedFileNames(
            safMat,
            allowDotFile = true,
            nameFilter = { it.startsWith("capture-") },
        ) shouldBe setOf("capture-1.prepare")
        verify(exactly = 0) { safOther.isFile }

        val unnamedSaf = mockk<UniFile>(relaxed = true) { every { name } returns null }
        val safMatWithUnnamed = safUniFile(
            ".yakuyomi",
            "primary:Yomitori/ch1/.yakuyomi",
            isDir = true,
            children = listOf(safOther, unnamedSaf),
        )
        shouldThrow<IOException> {
            LocalChapterStorage.listContainedFileNames(
                safMatWithUnnamed,
                allowDotFile = true,
                nameFilter = { it.startsWith("capture-") },
                onUnnamed = { throw IOException("Unnamed SAF entry") },
            )
        }

        // NightSourceRevision.inventory enforces unnamed & duplicate checks across all entries even when filtered.
        NightSourceRevision.inventory(matUni) { it.startsWith("capture-") }.keys shouldBe setOf("capture-a.prepare")
        shouldThrow<IOException> {
            NightSourceRevision.inventory(rawWithUnnamed) { it.startsWith("capture-") }
        }
        val dupFile = fileUniFile(File(matDir, "001.orig.png"), matUni)
        val rawWithDup = fileUniFile(matDir, chapterUni).also { dir ->
            every { dir.listFiles() } returns arrayOf(dupFile, dupFile)
        }
        shouldThrow<IOException> {
            NightSourceRevision.inventory(rawWithDup) { it.startsWith("capture-") }
        }
    }

    @Test
    fun `readDonePages fails closed on null listing or unnamed yakuyomi entry and pageDisplayState matches parity`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val chapterDir = File(tempDir.toFile(), "chapter").apply { mkdirs() }
        File(chapterDir, "001.png").writeBytes(byteArrayOf(1, 2, 3))
        File(chapterDir, "002.png").writeBytes(byteArrayOf(4, 5, 6))
        val matDir = File(chapterDir, ".yakuyomi").apply { mkdirs() }
        File(matDir, "001.orig.png").writeBytes(byteArrayOf(1, 2, 3))
        val manifestBytes = CompletionManifestCodec.encode(setOf("001.png", "missing.png"))
        File(chapterDir, CompletionManifestCodec.PRIMARY).writeBytes(manifestBytes)

        val engine = mockk<TranslationEngineService> { coEvery { ensureModelsResolvable(any()) } returns true }
        val translator = createTranslator(engine)
        val chapterUni = fileUniFile(chapterDir)

        // Normal parity: pageDisplayState matches hasDisplayableTranslation and isPageTranslated.
        translator.pageDisplayState(chapterUni, "001.png") shouldBe
            PageTranslator.PageDisplayState(displayable = true, complete = true)
        translator.pageDisplayState(chapterUni, "missing.png") shouldBe
            PageTranslator.PageDisplayState(displayable = true, complete = false)
        translator.pageDisplayState(chapterUni, "002.png") shouldBe
            PageTranslator.PageDisplayState(displayable = false, complete = false)

        // Null listing on .yakuyomi fails closed in readDonePages (throws IOException, not empty set).
        val readDoneMethod = PageTranslator::class.java.getDeclaredMethod(
            "readDonePages",
            UniFile::class.java,
            Pair::class.java,
        ).apply { isAccessible = true }

        val nullListMat = fileUniFile(matDir, chapterUni).also { every { it.listFiles() } returns null }
        val nullListChapter = fileUniFile(chapterDir).also { dir ->
            every { dir.findFile(".yakuyomi") } returns nullListMat
        }
        val nullListingError = shouldThrow<java.lang.reflect.InvocationTargetException> {
            readDoneMethod.invoke(translator, nullListChapter, null)
        }.targetException
        (nullListingError is IOException) shouldBe true
        nullListingError.message shouldBe "Cannot list translation materials"
        shouldThrow<IOException> { translator.translateChapterDetailed(nullListChapter, "boxfill") }
        translator.completedPageNamesReadOnly(nullListChapter).shouldBeNull()
        translator.pageDisplayState(nullListChapter, "001.png") shouldBe
            PageTranslator.PageDisplayState(displayable = false, complete = false)

        // Unnamed entry in .yakuyomi fails closed even when only non-matching entries exist.
        val unnamed = mockk<UniFile>(relaxed = true) { every { name } returns null }
        val unnamedMat = fileUniFile(matDir, chapterUni).also { dir ->
            every { dir.listFiles() } returns arrayOf(fileUniFile(File(matDir, "001.orig.png"), dir), unnamed)
        }
        val unnamedChapter = fileUniFile(chapterDir).also { dir ->
            every { dir.findFile(".yakuyomi") } returns unnamedMat
        }
        val unnamedError = shouldThrow<java.lang.reflect.InvocationTargetException> {
            readDoneMethod.invoke(translator, unnamedChapter, null)
        }.targetException
        (unnamedError is IOException) shouldBe true
        unnamedError.message shouldBe "Capture material has no name"
        shouldThrow<IOException> { translator.translateChapterDetailed(unnamedChapter, "boxfill") }
        translator.completedPageNamesReadOnly(unnamedChapter).shouldBeNull()
        translator.pageDisplayState(unnamedChapter, "001.png") shouldBe
            PageTranslator.PageDisplayState(displayable = false, complete = false)
    }

    private fun createTranslator(engine: TranslationEngineService): PageTranslator {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            provider.set("custom")
            apiBase.set("https://translation.example/v1/")
            model.set("neutral-model")
        }
        return PageTranslator(mockk(relaxed = true)).apply {
            PageTranslator::class.java.getDeclaredField("translationPreferences").apply { isAccessible = true }
                .set(this, preferences)
            PageTranslator::class.java.getDeclaredField("engineService").apply { isAccessible = true }.set(this, engine)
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
            every { createDirectory(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.mkdir() }?.let { fileUniFile(it, this@mockk) }
            }
            every { createFile(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.createNewFile() }?.let { fileUniFile(it, this@mockk) }
            }
            every { listFiles() } answers {
                file.listFiles()?.map { fileUniFile(it, this@mockk) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                File(file, firstArg<String>()).takeIf { it.exists() }?.let { fileUniFile(it, this@mockk) }
            }
        }
    }

    private fun safUniFile(
        fileName: String,
        docId: String,
        isDir: Boolean,
        children: List<UniFile> = emptyList(),
        authorityName: String = "com.android.externalstorage.documents",
    ): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true)
        every { fakeUri.scheme } returns "content"
        every { fakeUri.authority } returns authorityName
        every { fakeUri.path } returns "/tree/primary%3AYomitori/document/$docId"
        every { fakeUri.toString() } returns "content://$authorityName/tree/primary%3AYomitori/document/$docId"

        val file = mockk<UniFile>(relaxed = true)
        every { file.name } returns fileName
        every { file.filePath } returns "/storage/emulated/0/${docId.substringAfter(':')}"
        every { file.uri } returns fakeUri
        every { file.exists() } returns true
        every { file.isDirectory } returns isDir
        every { file.isFile } returns !isDir
        every { file.listFiles() } returns children.toTypedArray()
        every { file.findFile(any()) } answers { children.firstOrNull { it.name == firstArg<String>() } }
        return file
    }

    companion object {
        @BeforeAll
        @JvmStatic
        fun registerInjektDefaults() {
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

package mihon.translation

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.util.storage.findChildFileByUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslatorConfig
import mihon.testprovider.SafAliasDocumentsProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.ByteArrayOutputStream
import java.io.File

/** Actual target ContentResolver/DocumentsProvider, synthetic trees; no picker, Activity or native. */
@RunWith(AndroidJUnit4::class)
class SafAliasCaptureTest {
    @Test(timeout = 60_000)
    fun selectedPageJournalLookupSkipsSiblingDocuments() = runBlocking<Unit> {
        withFixture { f ->
            val session = f.session
            val raw = PartialPageStore.forUniFile(
                f.context,
                checkNotNull(UniFile.fromFile(session.chapter)),
                checkNotNull(UniFile.fromFile(f.materials)),
            )
            val bytes = f.initial
            val progress = OcrProgressCodec.encode(PageProgress(32, 32, emptyList(), noTextDetected = true))
            repeat(8) { i ->
                val name = "sibling-$i.png"
                File(session.chapter, name).writeBytes(bytes)
                val original = File(f.materials, OriginalMaterial.exactName(name)).apply { writeBytes(bytes) }
                raw.commit(
                    name, PartialPageStore.Original(original.name, PartialPageStore.sha256(bytes), bytes.size.toLong()),
                    32, 32, progress, bytes, bytes, baseRevision = null, complete = true,
                )
            }
            val siblings = f.materials.listFiles().orEmpty().filter { it.name.startsWith("partial-") }
                .mapTo(mutableSetOf(), session::documentId)
            assertEquals(32, siblings.size)
            val page = f.pageA
            val materials = checkNotNull(f.chapterA.findFile(".yakuyomi"))
            val store = PartialPageStore.forUniFile(f.context, f.chapterA, materials)
            session.reads.clear()
            session.readOpens.clear()
            assertFalse(PageTranslator.hasPendingOcr(f.context, f.chapterA, page))
            val readerQueries = session.reads.count { it in siblings }
            session.reads.clear()
            assertNull(store.load(PAGE, recover = false))
            val resumeQueries = session.reads.count { it in siblings }
            assertTrue(session.readOpens.none { it in siblings })
            assertTrue(store.load("sibling-0.png", recover = false)?.complete == true)
            assertEquals(
                "Sibling document queries for reader hint and resume validation",
                0 to 0,
                readerQueries to resumeQueries,
            )
        }
    }

    @Test(timeout = 30_000)
    fun reRenderEligibilityListsSafMetadataWithoutQueryingEverySibling() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val session = SafAliasDocumentsProvider.createSession(target)
        try {
            val authority = target.packageManager.getProviderInfo(
                ComponentName(target, SafAliasDocumentsProvider::class.java),
                0,
            ).authority
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-a")
            val chapterUri = DocumentsContract.buildDocumentUriUsingTree(tree, session.documentId(session.chapter))
            val chapter = checkNotNull(UniFile.fromUri(target, chapterUri))
            val translator = PageTranslator(target)
            val source = encoded(Color.WHITE)
            session.page.writeBytes(source)
            val materials = File(session.chapter, ".yakuyomi").apply { check(mkdir()) }
            val json = File(materials, "target.json").apply { writeText("""{"method":"boxfill","regions":[]}""") }
            val mask = File(materials, "target.mask.png").apply { writeBytes(source) }
            File(materials, "target.orig.png").writeBytes(source)
            check(File(session.chapter, "fake.png").mkdir())
            File(materials, "fake.orig.png").writeBytes(source)
            File(materials, "fake.mask.png").writeBytes(source)
            File(materials, "fake.json").writeText(json.readText())

            fun probe(label: String, expected: Boolean): Int {
                session.reads.clear()
                session.readOpens.clear()
                session.childQueries.set(0)
                assertEquals(expected, translator.hasChapterReRenderMaterials(chapter))
                assertEquals(listOf(session.documentId(json)), session.readOpens.toList())
                assertTrue(session.createRequests.isEmpty() && session.writeModes.isEmpty())
                val listings = session.childQueries.get()
                val queries = session.reads.size - listings - session.readOpens.size
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("eligibilityProbe", label)
                        putInt("childListings", listings)
                        putInt("individualMetadataQueries", queries)
                    },
                )
                return listings + queries
            }
            val small = probe("small", true)
            repeat(40) { index ->
                File(session.chapter, "extra-$index.png").writeBytes(source)
                File(materials, "extra-$index.orig.png").writeBytes(source)
                File(materials, "extra-$index.mask.png").writeBytes(source)
            }
            val large = probe("large", true)
            check(mask.delete() && mask.mkdir())
            val noMask = probe("directory-as-mask", false)
            assertEquals("Sibling pages and assets must not add provider queries", small, large)
            assertEquals(large, noMask)
            session.omitChildMimeType.set(true)
            probe("fallback-directory-as-mask", false)
            check(mask.delete())
            mask.writeBytes(source)
            probe("fallback-file-mask", true)
        } finally {
            session.close()
        }
    }

    @Test(timeout = 30_000)
    fun byUriLookupQueriesOnlyTheMatchedListedChild() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        val session = SafAliasDocumentsProvider.createSession(target)
        try {
            session.page.writeBytes(byteArrayOf(1))
            val directory = File(session.chapter, "000-directory").apply { check(mkdir()) }
            val unrelated = (0 until 8).map { index ->
                File(session.chapter, "00$index-unrelated.bin").apply { writeBytes(byteArrayOf(1)) }
            }
            val outside = File(session.directory, "target.png").apply { writeBytes(byteArrayOf(1)) }
            val authority = target.packageManager.getProviderInfo(
                ComponentName(target, SafAliasDocumentsProvider::class.java),
                0,
            ).authority
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-a")
            fun uri(file: File): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, session.documentId(file))
            val chapter = checkNotNull(UniFile.fromUri(target, uri(session.chapter)))
            val pageUri = uri(session.page)
            val pageId = session.documentId(session.page)
            val directoryId = session.documentId(directory)
            val childIds = (unrelated + directory + session.page).map(session::documentId).toSet()
            fun resetQueries() {
                session.reads.clear()
                session.childQueries.set(0)
            }
            fun childQueries(): List<String> = session.reads.filter { it in childIds }
            fun assertChildQueries(expected: List<String>) {
                assertEquals(1, session.childQueries.get())
                assertEquals(expected, childQueries())
            }

            resetQueries()
            val oldOrder = chapter.listFiles()?.firstOrNull { it.isFile && it.uri == pageUri }
            assertEquals(pageUri, oldOrder?.uri)
            assertEquals(1, session.childQueries.get())
            assertEquals(childIds, childQueries().toSet())
            assertEquals(childIds.size, childQueries().size)

            resetQueries()
            assertEquals(pageUri, chapter.findChildFileByUri(pageUri)?.uri)
            assertChildQueries(listOf(pageId))

            resetQueries()
            assertNull(chapter.findChildFileByUri(uri(File(session.chapter, "missing.png"))))
            assertChildQueries(emptyList())

            resetQueries()
            assertNull(chapter.findChildFileByUri(uri(directory)))
            assertChildQueries(listOf(directoryId))

            resetQueries()
            assertNull(chapter.findChildFileByUri(uri(outside)))
            assertChildQueries(emptyList())
            assertFalse(session.documentId(outside) in session.reads)

            check(session.page.delete() && session.page.mkdir())
            resetQueries()
            assertNull(chapter.findChildFileByUri(pageUri))
            assertChildQueries(listOf(pageId))
            assertTrue(session.createRequests.isEmpty() && session.writeModes.isEmpty())
            assertEquals(0, session.sourceImageOpens.get())
        } finally {
            session.close()
        }
    }

    @Test(timeout = 30_000)
    fun directAndTreeAliasesShareBytesAndLegacyPersistWorksBeforeCapture(): Unit = runBlocking {
        withFixture { fixture ->
            fixture.assertAliases()
            val source = image(Color.WHITE)
            val output = image(Color.GREEN)
            try {
                assertTrue(fixture.persistLegacy(source, output))
            } finally {
                source.recycle()
                output.recycle()
            }
            assertTrue(fixture.translator.isPageTranslated(fixture.chapterB, PAGE))
            assertArrayEquals(fixture.initial, fixture.original.readBytes())
            assertTrue(fixture.session.writeModes.any { it.first == fixture.pageId && it.second == "wt" })
        }
    }

    @Test(timeout = 30_000)
    fun failedRecaptureThroughAnotherTreeRejectsLegacyPixels(): Unit = runBlocking {
        withFixture { fixture ->
            fixture.assertAliases()
            fixture.addBasenameCollision()
            val before = fixture.snapshot()
            fixture.rejectCaptureThroughB()
            fixture.assertSnapshot(before)
            val source = image(Color.WHITE)
            val output = image(Color.GREEN)
            try {
                assertFalse(
                    "Failed recapture through tree B must invalidate already computed tree A pixels",
                    fixture.persistLegacy(source, output),
                )
            } finally {
                source.recycle()
                output.recycle()
            }
            fixture.assertSnapshot(before)
            assertFalse(fixture.translator.isPageTranslated(fixture.chapterA, PAGE))
        }
    }

    @Test(timeout = 30_000)
    fun failedRecaptureThroughAnotherTreeInvalidatesHeldInference(): Unit = runBlocking {
        withFixture { fixture ->
            fixture.assertAliases()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val engine = fixture.select(HeldEngine(entered, release))
            coroutineScope {
                val operation = async(Dispatchers.Default) {
                    fixture.translator.translateSinglePage(fixture.chapterA, PAGE, METHOD)
                }
                try {
                    withTimeout(5_000) { entered.await() }
                    fixture.addBasenameCollision()
                    fixture.rejectCaptureThroughB()
                    assertArrayEquals(fixture.initial, fixture.session.page.readBytes())
                    assertArrayEquals(fixture.initial, fixture.original.readBytes())
                    release.complete(Unit)
                    assertEquals(
                        "A failed alias recapture must discard a result prepared before its fence",
                        PageTranslator.SinglePageResult.NOT_TRANSLATED,
                        withTimeout(5_000) { operation.await() },
                    )
                    assertEquals(1, engine.freshCalls)
                    assertTrue("Discarded scripted result must be recycled", requireNotNull(engine.output).isRecycled)
                    assertArrayEquals(fixture.initial, fixture.session.page.readBytes())
                    assertArrayEquals(fixture.initial, fixture.original.readBytes())
                    assertFalse(fixture.translator.isPageTranslated(fixture.chapterA, PAGE))
                    assertFalse(fixture.translator.isPageTranslated(fixture.chapterB, PAGE))
                } finally {
                    release.complete(Unit)
                    withContext(NonCancellable) { withTimeout(5_000) { operation.join() } }
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun pageMutexSerializesLegacyPersistenceAcrossTreeAliases(): Unit = runBlocking {
        withFixture { fixture ->
            fixture.assertAliases()
            val a = fixture.pageA
            val b = fixture.pageB
            assertNotEquals(
                "The fixture must distinguish the former raw-URI lock stripes",
                a.uri.hashCode().mod(32),
                b.uri.hashCode().mod(32),
            )
            // Private-lock reflection is intentional: observe the public API waiting on the
            // actual production mutex without timing sleeps or inventing provider write races.
            val lock = PageTranslator.Companion::class.java.getDeclaredMethod("pageLock", UniFile::class.java)
                .apply { isAccessible = true }.invoke(PageTranslator.Companion, a) as Mutex
            val owner = Any()
            val source = image(Color.WHITE)
            val output = image(Color.GREEN)
            coroutineScope {
                lock.lock(owner)
                val operation = async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.translator.persistLivePage(
                        fixture.chapterB,
                        b,
                        source,
                        output,
                        analysis = null,
                        methodRaw = METHOD,
                    )
                }
                try {
                    assertTrue(lock.holdsLock(owner))
                    assertFalse("Alias B must suspend at the page lock held through alias A", operation.isCompleted)
                    assertTrue(
                        "Suspended persistence must not open a provider write",
                        fixture.session.writeModes.isEmpty(),
                    )
                    assertArrayEquals(fixture.initial, fixture.session.page.readBytes())
                    lock.unlock(owner)
                    assertTrue(withTimeout(5_000) { operation.await() })
                    assertArrayEquals(fixture.initial, fixture.original.readBytes())
                    assertFalse(fixture.initial.contentEquals(fixture.read(a.uri)))
                    assertTrue(fixture.translator.isPageTranslated(fixture.chapterA, PAGE))
                } finally {
                    if (lock.holdsLock(owner)) lock.unlock(owner)
                    try {
                        withContext(NonCancellable) { withTimeout(5_000) { operation.join() } }
                    } finally {
                        source.recycle()
                        output.recycle()
                    }
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun captureUsesProviderTruncationAndVerifiesBytesThroughBothTrees(): Unit = runBlocking {
        withFixture { fixture ->
            val longer = fixture.initial + ByteArray(4096) { 71 }
            fixture.session.page.writeBytes(longer)
            fixture.original.writeBytes(longer)
            val replacement = encoded(Color.RED)
            assertTrue(replacement.size < longer.size)
            fixture.translator.replaceCapturedSource(fixture.chapterB, PAGE, replacement)
            assertArrayEquals(replacement, fixture.session.page.readBytes())
            assertArrayEquals(replacement, fixture.read(fixture.pageA.uri))
            assertArrayEquals(replacement, fixture.read(fixture.pageB.uri))
            assertArrayEquals(replacement, fixture.original.readBytes())
            assertTrue(fixture.session.writeModes.any { it.first == fixture.pageId && it.second == "wt" })
            assertTrue(fixture.pageId in fixture.session.reads)
            assertFalse(fixture.translator.isPageTranslated(fixture.chapterA, PAGE))
            assertFalse(fixture.translator.isPageTranslated(fixture.chapterB, PAGE))
        }
    }

    @Test(timeout = 30_000)
    fun providerFailureAfterTruncatingPageRollsBackOriginalAndDisplay(): Unit = runBlocking {
        withFixture { fixture ->
            fixture.session.failNextPageWrite.set(true)
            var rejected = false
            try {
                fixture.translator.replaceCapturedSource(fixture.chapterB, PAGE, encoded(Color.RED))
            } catch (_: java.io.IOException) {
                rejected = true
            } catch (_: IllegalStateException) {
                rejected = true
            }
            assertTrue("A real provider replacement failure must be reported", rejected)
            assertFalse(
                "The intentional one-shot provider fault must have been reached",
                fixture.session.failNextPageWrite.get(),
            )
            assertArrayEquals(fixture.initial, fixture.read(fixture.pageA.uri))
            assertArrayEquals(fixture.initial, fixture.read(fixture.pageB.uri))
            assertArrayEquals(fixture.initial, fixture.original.readBytes())
            assertTrue(
                "Replacement and rollback must both use wt",
                fixture.session.writeModes.count {
                    it.first == fixture.pageId && it.second == "wt"
                } >= 2,
            )
            assertFalse(fixture.translator.isPageTranslated(fixture.chapterA, PAGE))
            assertFalse(fixture.translator.isPageTranslated(fixture.chapterB, PAGE))
        }
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        val session = SafAliasDocumentsProvider.createSession(target)
        try {
            val privateFiles = File(session.directory, "private-files").apply { check(mkdir()) }
            val isolated = object : ContextWrapper(target) {
                override fun getFilesDir(): File = privateFiles
            }
            val priorStorage = TranslationEngineConfig.storagePreferencesOverride
            val memoryStorage = StoragePreferences(
                object : FolderProvider {
                    override fun directory(): File = session.directory
                    override fun path(): String = ""
                },
                InMemoryPreferenceStore(),
            )
            var fixture: Fixture? = null
            try {
                TranslationEngineConfig.storagePreferencesOverride = memoryStorage
                val models = File(privateFiles, "models").apply { check(mkdir()) }
                for (base in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
                    File(models, "$base.param").writeBytes(byteArrayOf(0))
                    File(models, "$base.bin").writeBytes(byteArrayOf(0))
                }
                assertTrue(TranslationEngineConfig.modelsResolvable(isolated))
                fixture = Fixture(isolated, session)
                block(fixture)
            } finally {
                try {
                    withContext(NonCancellable) { fixture?.close() }
                } finally {
                    TranslationEngineConfig.storagePreferencesOverride = priorStorage
                    assertSame(priorStorage, TranslationEngineConfig.storagePreferencesOverride)
                }
            }
        } finally {
            session.close()
        }
    }

    private class Fixture(val context: Context, val session: SafAliasDocumentsProvider.Session) {
        val initial = encoded(Color.WHITE)
        val materials = File(session.chapter, ".yakuyomi").apply { check(mkdir()) }
        val original = File(materials, OriginalMaterial.exactName(PAGE)).apply { writeBytes(initial) }
        val pageId = session.documentId(session.page)
        private val authority = context.packageManager.getProviderInfo(
            ComponentName(context, SafAliasDocumentsProvider::class.java),
            0,
        ).authority
        private val treeA = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-a")
        private val treeB = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-b")
        private val chapterId = session.documentId(session.chapter)
        val chapterA =
            requireNotNull(UniFile.fromUri(context, DocumentsContract.buildDocumentUriUsingTree(treeA, chapterId)))
        val chapterB =
            requireNotNull(UniFile.fromUri(context, DocumentsContract.buildDocumentUriUsingTree(treeB, chapterId)))
        val pageA get() = requireNotNull(chapterA.findFile(PAGE))
        val pageB get() = requireNotNull(chapterB.findFile(PAGE))
        private val preferences = TranslationPreferences(fixtureProviderStore("saf-alias-capture"))
        private val service = TranslationEngineService(context).also {
            field("translationPreferences").set(it, preferences)
            val signature = TranslationEngineService::class.java.getDeclaredMethod(
                "configSignature",
                String::class.java,
                TranslationPreferences::class.java,
            ).apply { isAccessible = true }.invoke(it, METHOD, preferences.snapshot())
            field("builtSignature").set(it, signature)
            field("warmedUp").setBoolean(it, true)
        }
        val translator = PageTranslator(context).also {
            PageTranslator::class.java.getDeclaredField("translationPreferences").apply { isAccessible = true }
                .set(it, preferences)
            PageTranslator::class.java.getDeclaredField("engineService").apply { isAccessible = true }
                .set(it, service)
        }
        private var engine: HeldEngine? = null

        init {
            session.page.writeBytes(initial)
        }

        fun assertAliases() {
            val a = pageA
            val b = pageB
            val direct = DocumentsContract.buildDocumentUri(authority, pageId)
            assertTrue(DocumentsContract.isDocumentUri(context, a.uri))
            assertTrue(DocumentsContract.isTreeUri(a.uri))
            assertNotEquals(a.uri, b.uri)
            assertNotEquals(a.uri, direct)
            assertEquals(pageId, DocumentsContract.getDocumentId(a.uri))
            assertEquals(pageId, DocumentsContract.getDocumentId(b.uri))
            assertEquals(pageId, DocumentsContract.getDocumentId(direct))
            assertEquals(a.uri.authority, b.uri.authority)
            assertArrayEquals(initial, read(a.uri))
            assertArrayEquals(initial, read(b.uri))
            assertArrayEquals(initial, read(direct))
        }

        fun read(uri: Uri): ByteArray = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.readBytes()
        }

        fun addBasenameCollision() = File(session.chapter, "target.jpg").writeBytes(initial)

        suspend fun rejectCaptureThroughB() {
            var reason: String? = null
            try {
                translator.replaceCapturedSource(chapterB, PAGE, encoded(Color.RED))
            } catch (failure: IllegalStateException) {
                reason = failure.message
            }
            assertEquals("Capture page shares materials with another image", reason)
        }

        suspend fun persistLegacy(source: Bitmap, output: Bitmap) = translator.persistLivePage(
            chapterA,
            pageA,
            source,
            output,
            analysis = null,
            methodRaw = METHOD,
        )

        fun select(value: HeldEngine): HeldEngine {
            check(engine == null)
            engine = value
            field("engine").set(service, value)
            return value
        }

        fun snapshot() = session.chapter.walkTopDown().filter { it.isFile }.associate {
            it.relativeTo(session.chapter).invariantSeparatorsPath to it.readBytes()
        }

        fun assertSnapshot(before: Map<String, ByteArray>) {
            val after = snapshot()
            assertEquals(before.keys, after.keys)
            for ((name, bytes) in before) assertArrayEquals(name, bytes, after[name])
        }

        suspend fun close() {
            try {
                service.shutdown()
                engine?.let { assertTrue("Owned scripted engine must close", it.closed) }
            } finally {
                engine?.output?.takeUnless { it.isRecycled }?.recycle()
            }
        }
    }

    private class HeldEngine(
        private val entered: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : TranslationEngine {
        override val translationContext = TranslationContext.fromTranslator(TranslatorConfig(toLangName = "Korean"))
        var freshCalls = 0
        var closed = false
        var output: Bitmap? = null

        override suspend fun translatePage(page: Bitmap): PageResult {
            freshCalls++
            assertEquals(Color.WHITE, page.getPixel(0, 0))
            entered.complete(Unit)
            release.await()
            val bitmap = image(Color.GREEN).also { output = it }
            return PageResult.Translated(bitmap, PageStats(1, 1, 1, 0, 0, 0, 0, 0))
        }

        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult =
            error("No prior OCR state exists in this fixture")
        override fun warmUp() = Unit
        override fun close() {
            closed = true
        }
    }

    companion object {
        private const val PAGE = "target.png"
        private const val METHOD = "boxfill"
        private fun field(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
        private fun image(color: Int) = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        private fun encoded(color: Int): ByteArray {
            val bitmap = image(color)
            return try {
                ByteArrayOutputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}

package mihon.translation

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.nightread.NightPages
import eu.kanade.tachiyomi.data.nightread.NightPolicy
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.NightTextBoxes
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.ui.capture.CaptureFolder
import eu.kanade.tachiyomi.ui.capture.CaptureReviewEvent
import eu.kanade.tachiyomi.ui.capture.CaptureReviewViewModel
import eu.kanade.tachiyomi.ui.capture.readMeta
import eu.kanade.tachiyomi.ui.capture.writeMeta
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.testprovider.SafAliasDocumentsProvider
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Real SAF + [CaptureReviewViewModel] deletion regressions: verifies active material/completion
 * cleanup after confirmed removal, preservation of signed recapture archives and shared-basename
 * siblings, and fail-safe preservation on provider delete refusal.
 */
@RunWith(AndroidJUnit4::class)
class CaptureDeletePageTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 60_000)
    fun deleteSelectedCleansRemovedPageActiveMaterialsAndPreservesSignedHistoryAndSiblings(): Unit = runBlocking {
        withFixture { f ->
            val translator = PageTranslator(context)
            val materials = File(f.chapterFile, MATERIALS_DIR).apply { check(mkdir()) }

            val initial1 = encoded(Color.WHITE)
            val recaptured1 = encoded(Color.BLACK)
            val translated1 = encoded(Color.BLUE)
            val orig2 = encoded(Color.GREEN)
            val translated2 = encoded(Color.YELLOW)
            val orig3Png = encoded(Color.CYAN)
            val translated3Png = encoded(Color.MAGENTA)
            val orig3Jpg = encodedJpg(Color.RED)
            val translated3Jpg = encodedJpg(Color.DKGRAY)
            val legacy3Webp = bytes("legacy-3-webp")
            val sharedJson3 = bytes("""{"method":"boxfill","regions":[]}""")
            val sharedMask3 = bytes("mask-3")
            val night3Jpg = bytes("night-3-jpg")

            File(f.chapterFile, PAGE_1).writeBytes(initial1)
            // Create real signed CapturedSourceStore history on 001.png before translation.
            translator.replaceCapturedSource(f.chapter, PAGE_1, recaptured1)
            val signedArchivesBefore = materials.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("capture-") }
                .associate { it.name to it.readBytes() }
            assertTrue("REAL_SIGNED_CAPTURE_HISTORY_CREATED", signedArchivesBefore.isNotEmpty())

            File(f.chapterFile, PAGE_1).writeBytes(translated1)
            File(materials, "001.json").writeBytes(bytes("""{"method":"boxfill","regions":[]}"""))
            File(materials, "001.mask.png").writeBytes(bytes("mask-1"))
            val night1Std = NightPages.artifactNames(PAGE_1).first()
            File(materials, night1Std).writeBytes(bytes("night-1"))
            val policy1Proofs = NightPolicy.names(PAGE_1, POLICY_GEN, moreDistinct = false)
            policy1Proofs.forEach { File(materials, it).writeBytes(bytes("proof-1")) }
            File(materials, NightTextBoxes.fileName(PAGE_1)).writeBytes(bytes("{}"))
            File(f.chapterFile, "001.url").writeText(URL_1)

            File(f.chapterFile, PAGE_2).writeBytes(translated2)
            File(materials, OriginalMaterial.exactName(PAGE_2)).writeBytes(orig2)

            File(f.chapterFile, PAGE_3_PNG).writeBytes(translated3Png)
            File(materials, OriginalMaterial.exactName(PAGE_3_PNG)).writeBytes(orig3Png)
            val night3PngStd = NightPages.artifactNames(PAGE_3_PNG).first()
            File(materials, night3PngStd).writeBytes(bytes("night-3-png"))

            File(f.chapterFile, PAGE_3_JPG).writeBytes(translated3Jpg)
            File(materials, OriginalMaterial.exactName(PAGE_3_JPG)).writeBytes(orig3Jpg)
            File(materials, OriginalMaterial.legacyName(PAGE_3_JPG)).writeBytes(legacy3Webp)
            File(materials, "003.json").writeBytes(sharedJson3)
            File(materials, "003.mask.png").writeBytes(sharedMask3)
            val night3JpgStd = NightPages.artifactNames(PAGE_3_JPG).first()
            File(materials, night3JpgStd).writeBytes(night3Jpg)

            // Reader-supported non-capture extension (HEIF, uppercase) sharing basename 004 with 004.png.
            val heif4Bytes = bytes("heif-4")
            val sharedJson4 = bytes("""{"method":"boxfill","regions":[]}""")
            File(f.chapterFile, PAGE_4_PNG).writeBytes(encoded(Color.LTGRAY))
            File(materials, OriginalMaterial.exactName(PAGE_4_PNG)).writeBytes(encoded(Color.GRAY))
            File(f.chapterFile, PAGE_4_HEIF).writeBytes(heif4Bytes)
            File(materials, "004.json").writeBytes(sharedJson4)
            File(f.chapterFile, "004.url").writeText(URL_4)

            File(f.chapterFile, CompletionManifestCodec.PRIMARY).writeBytes(
                CompletionManifestCodec.encode(setOf(PAGE_1, PAGE_2, PAGE_3_PNG, PAGE_3_JPG, PAGE_4_PNG)),
            )
            writeMeta(context, f.chapter, mapOf("001" to URL_1, "002" to URL_2, "003" to URL_3, "004" to URL_4))

            f.reviewModel.configure(CaptureFolder(f.book), CaptureFolder(CHAPTER), emptyList())
            val loaded = withTimeout(10_000) {
                f.reviewModel.state.first { !it.loading && it.pages.size == 5 }
            }
            val page1 = loaded.pages.single { it.name == PAGE_1 }
            val page3Png = loaded.pages.single { it.name == PAGE_3_PNG }
            val page4Png = loaded.pages.single { it.name == PAGE_4_PNG }
            val beforeReload = loaded.reloadKey
            f.reviewModel.toggleSelection(page1.uri)
            f.reviewModel.toggleSelection(page3Png.uri)
            f.reviewModel.toggleSelection(page4Png.uri)
            withTimeout(10_000) {
                f.reviewModel.state.first {
                    page1.uri in it.selected && page3Png.uri in it.selected && page4Png.uri in it.selected
                }
            }
            f.reviewModel.deleteSelected()
            val after = withTimeout(10_000) {
                f.reviewModel.state.first { !it.loading && it.reloadKey > beforeReload && it.pages.size == 2 }
            }

            val signedArchivesIntact = signedArchivesBefore.all { (name, expected) ->
                File(materials, name).let { it.isFile && it.readBytes().contentEquals(expected) }
            }
            val metaAfter = readMeta(f.chapter)

            // Verify all deletion invariants before reRenderChapter updates 003.json method / night images.
            assertEquals(listOf(PAGE_2, PAGE_3_JPG), after.pages.map { it.name })
            assertTrue(after.selected.isEmpty())
            assertFalse(File(f.chapterFile, PAGE_1).exists())
            assertFalse(File(f.chapterFile, "001.url").exists())
            assertFalse(File(materials, OriginalMaterial.exactName(PAGE_1)).exists())
            assertFalse(File(materials, "001.json").exists())
            assertFalse(File(materials, "001.mask.png").exists())
            assertFalse(File(materials, night1Std).exists())
            assertTrue("NIGHT_POLICY_PROOFS_MUST_BE_CLEANED", policy1Proofs.none { File(materials, it).exists() })
            assertFalse(File(materials, NightTextBoxes.fileName(PAGE_1)).exists())
            assertFalse(translator.isPageTranslated(f.chapter, PAGE_1))
            assertTrue("SIGNED_CAPTURE_HISTORY_MUST_SURVIVE_DELETE", signedArchivesIntact)

            assertFalse(File(f.chapterFile, PAGE_3_PNG).exists())
            assertFalse(File(materials, OriginalMaterial.exactName(PAGE_3_PNG)).exists())
            assertFalse(File(materials, night3PngStd).exists())
            assertFalse(translator.isPageTranslated(f.chapter, PAGE_3_PNG))

            assertTrue("SIBLING_JPG_MUST_SURVIVE", File(f.chapterFile, PAGE_3_JPG).isFile)
            assertArrayEquals(translated3Jpg, File(f.chapterFile, PAGE_3_JPG).readBytes())
            assertTrue(translator.isPageTranslated(f.chapter, PAGE_3_JPG))
            assertArrayEquals(orig3Jpg, File(materials, OriginalMaterial.exactName(PAGE_3_JPG)).readBytes())
            assertArrayEquals(legacy3Webp, File(materials, OriginalMaterial.legacyName(PAGE_3_JPG)).readBytes())
            assertArrayEquals(sharedJson3, File(materials, "003.json").readBytes())
            assertArrayEquals(sharedMask3, File(materials, "003.mask.png").readBytes())
            assertArrayEquals(night3Jpg, File(materials, night3JpgStd).readBytes())

            assertFalse(File(f.chapterFile, PAGE_4_PNG).exists())
            assertFalse(File(materials, OriginalMaterial.exactName(PAGE_4_PNG)).exists())
            assertFalse(translator.isPageTranslated(f.chapter, PAGE_4_PNG))
            assertArrayEquals("SIBLING_HEIF_MUST_SURVIVE", heif4Bytes, File(f.chapterFile, PAGE_4_HEIF).readBytes())
            assertArrayEquals("HEIF_SHARED_JSON_MUST_SURVIVE", sharedJson4, File(materials, "004.json").readBytes())
            assertTrue("HEIF_SHARED_URL_MUST_SURVIVE", File(f.chapterFile, "004.url").isFile)

            assertTrue(translator.isPageTranslated(f.chapter, PAGE_2))
            assertEquals(mapOf("002" to URL_2, "003" to URL_3, "004" to URL_4), metaAfter)
            val manifests = f.chapterFile.listFiles().orEmpty().filter { file ->
                file.name == CompletionManifestCodec.PRIMARY || file.name == CompletionManifestCodec.PREVIOUS ||
                    CompletionManifestCodec.isCheckpoint(file.name)
            }.associate { it.name to it.readBytes() }
            assertEquals(setOf(PAGE_2, PAGE_3_JPG), CompletionManifestCodec.resolve(manifests))

            val restoredCount = translator.reRenderChapter(f.chapter, PageTranslator.ORIGINAL_METHOD)
            val page2Restored = File(f.chapterFile, PAGE_2).readBytes().contentEquals(orig2)
            val page3JpgRestored = File(f.chapterFile, PAGE_3_JPG).readBytes().contentEquals(orig3Jpg)

            emitOnlineReaderFlow(
                "captureDeleteSelected",
                JSONObject()
                    .put("remainingPages", after.pages.size)
                    .put("page1Completed", translator.isPageTranslated(f.chapter, PAGE_1))
                    .put("page2Completed", translator.isPageTranslated(f.chapter, PAGE_2))
                    .put("page3PngCompleted", translator.isPageTranslated(f.chapter, PAGE_3_PNG))
                    .put("page3JpgCompleted", translator.isPageTranslated(f.chapter, PAGE_3_JPG))
                    .put("signedArchivesIntact", signedArchivesIntact)
                    .put("restoredCount", restoredCount)
                    .put("page2Restored", page2Restored)
                    .put("page3JpgRestored", page3JpgRestored),
            )

            assertEquals("BOTH_SURVIVING_PAGES_RESTORE_ORIGINAL", 2, restoredCount)
            assertTrue(page2Restored)
            assertTrue(page3JpgRestored)
        }
    }

    @Test(timeout = 30_000)
    fun deletionRejectsChapterMetadataAndKeepsItsBytes(): Unit = runBlocking {
        withFixture { f ->
            val translator = PageTranslator(context)
            for (name in listOf(".yakuyomi_meta.json", ".yakuyomi_translated", "001.url", ".yakuyomi_errors.txt")) {
                val file = File(f.chapterFile, name).apply { writeText("neutral metadata") }
                val before = file.readBytes()
                val rejected = runCatching { translator.deleteCapturedPage(f.chapter, name) }.exceptionOrNull()
                assertTrue("Deletion must reject $name", rejected is IllegalArgumentException)
                assertArrayEquals(before, file.readBytes())
            }
        }
    }

    @Test(timeout = 60_000)
    fun providerDeleteFailurePreservesPageMaterialsCompletionAndMetadata(): Unit = runBlocking {
        withFixture { f ->
            val translator = PageTranslator(context)
            val materials = File(f.chapterFile, MATERIALS_DIR).apply { check(mkdir()) }
            val orig1 = encoded(Color.BLACK)
            val translated1 = encoded(Color.BLUE)
            val json1 = bytes("""{"method":"boxfill","regions":[]}""")

            val page1File = File(f.chapterFile, PAGE_1).apply { writeBytes(translated1) }
            File(materials, OriginalMaterial.exactName(PAGE_1)).writeBytes(orig1)
            File(materials, "001.json").writeBytes(json1)
            File(f.chapterFile, "001.url").writeText(URL_1)
            File(f.chapterFile, CompletionManifestCodec.PRIMARY).writeBytes(
                CompletionManifestCodec.encode(setOf(PAGE_1)),
            )
            writeMeta(context, f.chapter, mapOf("001" to URL_1))

            f.reviewModel.configure(CaptureFolder(f.book), CaptureFolder(CHAPTER), emptyList())
            val loaded = withTimeout(10_000) {
                f.reviewModel.state.first { !it.loading && it.pages.size == 1 }
            }
            val page1 = loaded.pages.single()
            val beforeReload = loaded.reloadKey
            f.reviewModel.toggleSelection(page1.uri)
            withTimeout(10_000) { f.reviewModel.state.first { page1.uri in it.selected } }

            f.session.failNextDeleteDocumentId.set(f.session.documentId(page1File))
            f.reviewModel.deleteSelected()

            val errorEvent = withTimeout(10_000) { f.reviewModel.events.first() }
            val afterFailure = withTimeout(10_000) {
                f.reviewModel.state.first { !it.loading && it.reloadKey > beforeReload }
            }

            val faultConsumed = f.session.failNextDeleteDocumentId.get() == null
            val pageSurvived = page1File.isFile && page1File.readBytes().contentEquals(translated1)
            val origSurvived = File(materials, OriginalMaterial.exactName(PAGE_1))
                .let { it.isFile && it.readBytes().contentEquals(orig1) }
            val jsonSurvived = File(materials, "001.json")
                .let { it.isFile && it.readBytes().contentEquals(json1) }
            val completionSurvived = translator.isPageTranslated(f.chapter, PAGE_1)
            val metaSurvived = readMeta(f.chapter)["001"] == URL_1

            emitOnlineReaderFlow(
                "captureDeleteProviderFailure",
                JSONObject()
                    .put("errorEmitted", errorEvent is CaptureReviewEvent.Error)
                    .put("faultConsumed", faultConsumed)
                    .put("pageSurvived", pageSurvived)
                    .put("origSurvived", origSurvived)
                    .put("jsonSurvived", jsonSurvived)
                    .put("completionSurvived", completionSurvived)
                    .put("metaSurvived", metaSurvived),
            )

            assertTrue("PROVIDER_DELETE_FAILURE_MUST_EMIT_ERROR", errorEvent is CaptureReviewEvent.Error)
            assertNull("ONE_SHOT_DELETE_FAULT_MUST_BE_CONSUMED", f.session.failNextDeleteDocumentId.get())
            assertEquals(listOf(PAGE_1), afterFailure.pages.map { it.name })
            assertTrue("FAILED_DELETE_KEEPS_SELECTION", page1.uri in afterFailure.selected)
            assertTrue("FAILED_DELETE_PRESERVES_PAGE", pageSurvived)
            assertTrue("FAILED_DELETE_PRESERVES_ORIGINAL", origSurvived)
            assertTrue("FAILED_DELETE_PRESERVES_JSON", jsonSurvived)
            assertTrue("FAILED_DELETE_PRESERVES_COMPLETION", completionSurvived)
            assertTrue("FAILED_DELETE_PRESERVES_CHAPTER_COMPLETION", translator.isChapterTranslated(f.chapter))
            assertTrue("FAILED_DELETE_PRESERVES_URL_SIDECAR", File(f.chapterFile, "001.url").isFile)
            assertTrue("FAILED_DELETE_PRESERVES_META", metaSurvived)

            // Retry after the one-shot fault was consumed must cleanly remove everything.
            val beforeRetryReload = afterFailure.reloadKey
            f.reviewModel.deleteSelected()
            val afterRetry = withTimeout(10_000) {
                f.reviewModel.state.first { !it.loading && it.reloadKey > beforeRetryReload && it.pages.isEmpty() }
            }
            assertTrue(afterRetry.selected.isEmpty())
            assertFalse(page1File.exists())
            assertFalse(File(materials, OriginalMaterial.exactName(PAGE_1)).exists())
            assertFalse(File(materials, "001.json").exists())
            assertFalse(File(f.chapterFile, "001.url").exists())
            assertFalse(translator.isPageTranslated(f.chapter, PAGE_1))
            assertTrue(readMeta(f.chapter).isEmpty())
        }
    }

    @Test(timeout = 60_000)
    fun discardSessionTargetsExactPngAndProtectsSameBasenameSiblingAndEarlierPages(): Unit = runBlocking {
        withFixture { f ->
            val translator = PageTranslator(context)
            val materials = File(f.chapterFile, MATERIALS_DIR).apply { check(mkdir()) }
            val orig1 = encoded(Color.BLACK)
            val translated1 = encoded(Color.BLUE)
            val orig2 = encoded(Color.GREEN)
            val translated2 = encoded(Color.YELLOW)
            val sibling2Jpeg = encodedJpg(Color.RED)
            val sibling2Orig = encodedJpg(Color.DKGRAY)
            val sharedJson2 = bytes("""{"method":"boxfill","regions":[]}""")

            File(f.chapterFile, PAGE_1).writeBytes(translated1)
            File(materials, OriginalMaterial.exactName(PAGE_1)).writeBytes(orig1)
            File(f.chapterFile, PAGE_2).writeBytes(translated2)
            File(materials, OriginalMaterial.exactName(PAGE_2)).writeBytes(orig2)
            File(f.chapterFile, PAGE_2_JPEG).writeBytes(sibling2Jpeg)
            File(materials, OriginalMaterial.exactName(PAGE_2_JPEG)).writeBytes(sibling2Orig)
            File(materials, "002.json").writeBytes(sharedJson2)
            File(f.chapterFile, "002.url").writeText(URL_2)
            File(f.chapterFile, CompletionManifestCodec.PRIMARY).writeBytes(
                CompletionManifestCodec.encode(setOf(PAGE_1, PAGE_2, PAGE_2_JPEG)),
            )
            writeMeta(context, f.chapter, mapOf("001" to URL_1, "002" to URL_2))

            f.reviewModel.configure(CaptureFolder(f.book), CaptureFolder(CHAPTER), sessionPages = listOf(2))
            withTimeout(10_000) { f.reviewModel.state.first { !it.loading && it.pages.size == 3 } }
            f.reviewModel.discardSession()

            val event = withTimeout(10_000) { f.reviewModel.events.first() }
            assertEquals(CaptureReviewEvent.Back, event)
            assertFalse(File(f.chapterFile, PAGE_2).exists())
            assertFalse(File(materials, OriginalMaterial.exactName(PAGE_2)).exists())
            assertFalse(translator.isPageTranslated(f.chapter, PAGE_2))

            assertArrayEquals(
                "DISCARD_MUST_PROTECT_SAME_BASENAME_JPEG",
                sibling2Jpeg,
                File(f.chapterFile, PAGE_2_JPEG).readBytes(),
            )
            assertArrayEquals(sibling2Orig, File(materials, OriginalMaterial.exactName(PAGE_2_JPEG)).readBytes())
            assertArrayEquals(sharedJson2, File(materials, "002.json").readBytes())
            assertTrue(File(f.chapterFile, "002.url").isFile)
            assertTrue(translator.isPageTranslated(f.chapter, PAGE_2_JPEG))

            assertArrayEquals(translated1, File(f.chapterFile, PAGE_1).readBytes())
            assertArrayEquals(orig1, File(materials, OriginalMaterial.exactName(PAGE_1)).readBytes())
            assertTrue(translator.isPageTranslated(f.chapter, PAGE_1))
            assertTrue(translator.isChapterTranslated(f.chapter))
            assertEquals(mapOf("001" to URL_1, "002" to URL_2), readMeta(f.chapter))
        }
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        assertEquals("Isolated audit installation required", "app.yomitori.yakuyomi.audit", context.packageName)
        val session = SafAliasDocumentsProvider.createSession(context)
        val bookName = "NeutralDeleteCapture-${session.id}"
        val models = ViewModelStore()
        var storage: StorageManager? = null
        var storageStopped = false
        var failure: Throwable? = null
        try {
            val authority = context.packageManager.getProviderInfo(
                ComponentName(context, SafAliasDocumentsProvider::class.java),
                0,
            ).authority
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|root-a")
            val storagePreferences = StoragePreferences(
                object : FolderProvider {
                    override fun directory(): File = session.directory
                    override fun path(): String = tree.toString()
                },
                InMemoryPreferenceStore(),
            )
            val privateStorage = StorageManager(context, storagePreferences).also { storage = it }
            val local = requireNotNull(privateStorage.getLocalSourceDirectory())
            assertEquals("The real StorageManager must resolve a content tree", "content", local.uri.scheme)
            val manga = requireNotNull(local.createDirectory(bookName))
            val chapter = requireNotNull(manga.createDirectory(CHAPTER))
            val reviewModel = CaptureReviewViewModel(
                privateStorage,
                Injekt.get<NetworkToLocalManga>(),
                context.applicationContext as Application,
            )
            onMain { models.put("private-capture-review", reviewModel) }
            val chapterFile = session.checked(File(session.directory, "local/$bookName/$CHAPTER"))
            block(Fixture(session, bookName, chapter, chapterFile, reviewModel))
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (caught: Throwable) {
                    if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                }
            }
            cleanup { onMain { models.clear() } }
            cleanup {
                storage?.let { privateStorage ->
                    val scope = StorageManager::class.java.getDeclaredField("scope").apply { isAccessible = true }
                        .get(privateStorage) as CoroutineScope
                    scope.cancel()
                    runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]?.join() } }
                }
                storageStopped = true
            }
            cleanup {
                check(storageStopped) { "Private storage did not stop; retaining its owned fixture" }
                check(
                    session.directory.canonicalFile ==
                        File(context.cacheDir.canonicalFile, "saf-alias-${session.id}"),
                )
                session.close()
            }
        }
        failure?.let { throw it }
    }

    private fun onMain(block: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        failure?.let { throw it }
    }

    private fun encoded(color: Int): ByteArray = encode(color, Bitmap.CompressFormat.PNG)

    private fun encodedJpg(color: Int): ByteArray = encode(color, Bitmap.CompressFormat.JPEG)

    private fun encode(color: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(format, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun bytes(label: String): ByteArray = label.toByteArray(Charsets.UTF_8)

    private data class Fixture(
        val session: SafAliasDocumentsProvider.Session,
        val book: String,
        val chapter: UniFile,
        val chapterFile: File,
        val reviewModel: CaptureReviewViewModel,
    )

    private companion object {
        const val MATERIALS_DIR = ".yakuyomi"
        const val CHAPTER = "01"
        const val PAGE_1 = "001.png"
        const val PAGE_2 = "002.png"
        const val PAGE_2_JPEG = "002.JPEG"
        const val PAGE_3_PNG = "003.png"
        const val PAGE_3_JPG = "003.jpg"
        const val PAGE_4_PNG = "004.png"
        const val PAGE_4_HEIF = "004.HEIF"
        const val POLICY_GEN = "0123456789abcdef0123456789abcdef"
        const val SIZE = 64
        const val URL_1 = "https://capture.example.invalid/p1"
        const val URL_2 = "https://capture.example.invalid/p2"
        const val URL_3 = "https://capture.example.invalid/p3"
        const val URL_4 = "https://capture.example.invalid/p4"
    }
}

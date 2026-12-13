package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.nightread.NightGovernor
import eu.kanade.tachiyomi.data.nightread.NightSourceRevision
import eu.kanade.tachiyomi.data.translation.CapturedSourceUniFileIo
import eu.kanade.tachiyomi.data.translation.LocalChapterStorage
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.deleteWithoutFollowingLinks
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real Android file:// symlink containment regression tests for PageTranslator and sidecar stores. */
@RunWith(AndroidJUnit4::class)
class PageTranslatorLocalContainmentTest {

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun externalPageSymlinkIsRejectedBeforeOcrAndNeverModified() = runBlocking<Unit> {
        withIsolatedTranslator { env ->
            val outside = Files.createDirectory(env.root.resolve("outside"))
            val secretBytes = encodePng(Color.RED)
            val secret = Files.write(outside.resolve("secret.png"), secretBytes)
            val chapter = Files.createDirectory(env.root.resolve("chapter"))
            Files.createSymbolicLink(chapter.resolve("001.png"), secret)
            val chapterUni = checkNotNull(UniFile.fromFile(chapter.toFile()))

            val chapterOutcome = env.translator.translateChapterDetailed(chapterUni, "boxfill")
            assertEquals(0, chapterOutcome.translatedPages)
            assertEquals(TranslationFailureCode.NO_PAGES, chapterOutcome.failureCode)
            assertEquals(
                PageTranslator.SinglePageResult.NOT_TRANSLATED,
                env.translator.translateSinglePageDetailed(chapterUni, "001.png", "boxfill").result,
            )
            assertEquals(0, env.translator.reRenderChapter(chapterUni, PageTranslator.ORIGINAL_METHOD))
            assertFalse(env.translator.reRenderPage(chapterUni, "001.png", PageTranslator.ORIGINAL_METHOD))
            assertEquals(0, env.translator.renderNightChapter(chapterUni, env.governor))
            assertEquals(0, env.engineCalls.get())
            assertArrayEquals(secretBytes, Files.readAllBytes(secret))
        }
    }

    @Test
    fun yakuyomiAndOutputSymlinksPreserveExternalBytesAndNormalChapterWorks() = runBlocking<Unit> {
        withIsolatedTranslator { env ->
            val outside = Files.createDirectory(env.root.resolve("outside"))
            val sentinelBytes = encodePng(Color.BLUE)
            val sentinel = Files.write(outside.resolve("sentinel.png"), sentinelBytes)
            val chapter = Files.createDirectory(env.root.resolve("chapter"))
            val pageBytes = encodePng(Color.WHITE)
            val pagePath = Files.write(chapter.resolve("001.png"), pageBytes)
            Files.createSymbolicLink(chapter.resolve(".yakuyomi"), outside)

            val chapterUni = checkNotNull(UniFile.fromFile(chapter.toFile()))
            val pageUni = checkNotNull(UniFile.fromFile(pagePath.toFile()))
            val linkedMatUni = checkNotNull(UniFile.fromFile(chapter.resolve(".yakuyomi").toFile()))

            assertFalse(env.translator.ensureMaterialsDir(chapterUni))
            assertNull(env.translator.originalForPreview(chapterUni, "001.png"))
            assertTrue(
                runCatching { env.translator.translateChapterDetailed(chapterUni, "boxfill") }
                    .exceptionOrNull() is IOException,
            )
            assertEquals(
                TranslationFailureCode.STORAGE,
                env.translator.translateSinglePageDetailed(chapterUni, "001.png", "boxfill").failureCode,
            )
            assertTrue(
                runCatching { env.translator.renderNightChapter(chapterUni, env.governor) }
                    .exceptionOrNull() is IOException,
            )
            assertTrue(
                runCatching {
                    CapturedSourceUniFileIo(env.context, chapterUni, linkedMatUni).createMaterial("x", byteArrayOf(1))
                }.exceptionOrNull() is IOException,
            )
            assertTrue(
                runCatching { PartialPageStore.forUniFile(env.context, chapterUni, linkedMatUni).load("001.png") }
                    .exceptionOrNull() is IOException,
            )
            assertTrue(
                runCatching { NightSourceRevision.begin(env.context, chapterUni, linkedMatUni, "001.png") }
                    .exceptionOrNull() is IOException,
            )

            val origBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val outBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
            try {
                assertFalse(env.translator.persistLivePage(chapterUni, pageUni, origBmp, outBmp, null, "boxfill"))
                assertEquals(0, env.engineCalls.get())
                assertEquals(listOf("sentinel.png"), outside.toFile().listFiles()?.map { it.name })

                // Real .yakuyomi + symlinked manifest/material + TOCTOU swap on page handle.
                Files.delete(chapter.resolve(".yakuyomi"))
                val realMat = Files.createDirectory(chapter.resolve(".yakuyomi"))
                val realMatUni = checkNotNull(UniFile.fromFile(realMat.toFile()))
                val outsideManifest = Files.write(outside.resolve("manifest.txt"), "ext-manifest".toByteArray())
                Files.createSymbolicLink(chapter.resolve(".yakuyomi_translated"), outsideManifest)
                Files.createSymbolicLink(realMat.resolve("001.orig.png"), sentinel)
                assertFalse(env.translator.persistLivePage(chapterUni, pageUni, origBmp, outBmp, null, "boxfill"))
                assertArrayEquals("ext-manifest".toByteArray(), Files.readAllBytes(outsideManifest))

                Files.delete(pagePath)
                Files.createSymbolicLink(pagePath, sentinel)
                assertTrue(
                    runCatching {
                        LocalChapterStorage.openTruncatingOutputStream(env.context, chapterUni, pageUni, "001.png")
                    }.exceptionOrNull() is IOException,
                )
                assertFalse(
                    CapturedSourceUniFileIo(env.context, chapterUni, realMatUni).replacePage("001.png", pageBytes),
                )
                assertArrayEquals(sentinelBytes, Files.readAllBytes(sentinel))

                // Normal non-symlink local chapter still persists and restores exact original bytes.
                val normal = Files.createDirectory(env.root.resolve("normal"))
                val normalPage = Files.write(normal.resolve("001.png"), pageBytes)
                val normalUni = checkNotNull(UniFile.fromFile(normal.toFile()))
                val normalPageUni = checkNotNull(UniFile.fromFile(normalPage.toFile()))
                assertTrue(env.translator.persistLivePage(normalUni, normalPageUni, origBmp, outBmp, null, "boxfill"))
                assertTrue(env.translator.isPageTranslated(normalUni, "001.png"))
                assertArrayEquals(pageBytes, Files.readAllBytes(normal.resolve(".yakuyomi/001.orig.png")))
                assertTrue(env.translator.reRenderPage(normalUni, "001.png", PageTranslator.ORIGINAL_METHOD))
                assertArrayEquals(pageBytes, Files.readAllBytes(normalPage))
            } finally {
                origBmp.recycle()
                outBmp.recycle()
            }
        }
    }

    private data class Env(
        val root: Path,
        val context: Context,
        val translator: PageTranslator,
        val engineCalls: AtomicInteger,
        val governor: NightGovernor,
    )

    private suspend fun withIsolatedTranslator(block: suspend (Env) -> Unit) {
        val target = targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        val root = Files.createTempDirectory(target.cacheDir.canonicalFile.toPath(), "page-translator-containment-")
        val privateFiles = Files.createDirectory(root.resolve("files")).toFile()
        val modelsDir = File(privateFiles, "models").apply { check(mkdir()) }
        for (base in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
            File(modelsDir, "$base.param").writeBytes(byteArrayOf(0))
            File(modelsDir, "$base.bin").writeBytes(byteArrayOf(0))
        }
        val statsName = "containment-stats-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(target) {
            override fun getFilesDir(): File = privateFiles
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences(if (name == "translation_stats") statsName else name, mode)
        }
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            provider.set("custom")
            apiBase.set("https://translation.example/v1/")
            model.set("neutral-model")
        }
        val engineCalls = AtomicInteger()
        val fakeEngine = object : TranslationEngine {
            override suspend fun translatePage(page: Bitmap): PageResult {
                engineCalls.incrementAndGet()
                return PageResult.Failed("External symlink must never reach OCR or translation server")
            }
            override fun warmUp() = Unit
            override fun close() = Unit
        }
        val service = TranslationEngineService(isolated)
        fun serviceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
        serviceField("translationPreferences").set(service, preferences)
        val signature = TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, "boxfill", preferences)
        serviceField("engine").set(service, fakeEngine)
        serviceField("builtSignature").set(service, signature)
        serviceField("warmedUp").setBoolean(service, true)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val governor = NightGovernor(
            scope = scope,
            busy = MutableStateFlow(false),
            pagesCap = { 1 },
            heapFree = { Runtime.getRuntime().let { it.maxMemory() - it.totalMemory() + it.freeMemory() } },
            maxMemory = Runtime.getRuntime().maxMemory(),
            thermalThrottled = { false },
            setNice = { _, _ -> },
            myTid = { 0 },
            now = { System.nanoTime() / 1_000_000 },
            log = {},
        )
        try {
            assertTrue(TranslationEngineConfig.modelsResolvable(isolated))
            val translator = PageTranslator(isolated).apply {
                PageTranslator::class.java.getDeclaredField("translationPreferences").apply { isAccessible = true }
                    .set(this, preferences)
                PageTranslator::class.java.getDeclaredField("engineService").apply { isAccessible = true }
                    .set(this, service)
                PageTranslator::class.java.getDeclaredField("statsStore").apply { isAccessible = true }
                    .set(this, TranslationStatsStore(isolated))
            }
            block(Env(root, isolated, translator, engineCalls, governor))
        } finally {
            try {
                scope.cancel()
                service.shutdown()
            } finally {
                target.deleteSharedPreferences(statsName)
                assertTrue(checkNotNull(UniFile.fromFile(root.toFile())).deleteWithoutFollowingLinks())
            }
        }
    }

    private fun encodePng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

package mihon.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.util.system.ImageUtil
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class DotlessChapterTranslationTest {
    @Test(timeout = 120_000)
    fun mixedChapterRequiresBothNamedAndExtensionlessPages() = checkPageDiscoveredByHeader("002")

    @Test(timeout = 120_000)
    fun mixedChapterRequiresTheImageWithAnUnknownSuffix() = checkPageDiscoveredByHeader("002.data")

    private fun checkPageDiscoveredByHeader(name: String): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            val dir = requireNotNull(f.page.parentFile)
            val page = File(dir, name)
            val bytes = failureEncoded(Color.GREEN)
            val manifest = File(dir, CompletionManifestCodec.PRIMARY)
            val archive = File(f.context.cacheDir, "mixed.cbz")
            fun status(): Pair<Boolean, Boolean> {
                ZipOutputStream(archive.outputStream()).use { zip ->
                    dir.walkTopDown().filter(File::isFile).forEach { file ->
                        zip.putNextEntry(ZipEntry(file.relativeTo(dir).invariantSeparatorsPath))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                return f.translator.isChapterTranslated(f.chapterFile) to
                    f.translator.isArchiveTranslated(requireNotNull(UniFile.fromFile(archive)))
            }
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            page.writeText("metadata")
            check(status() == (true to true))
            page.writeBytes(bytes)
            val incomplete = status()
            check(incomplete == (false to false)) { "Untranslated page $name: $incomplete" }
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(f.page.name, page.name)))
            check(status() == (true to true))

            // A copy interrupted after truncation still has an exact original and an in-flight marker.
            val materials = File(dir, ".yakuyomi").apply { check(mkdir()) }
            File(materials, OriginalMaterial.exactName(page.name)).writeBytes(bytes)
            File(materials, OriginalMaterial.inflightName(page.name)).createNewFile()
            page.writeBytes(byteArrayOf())
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            check(status() == (false to false))
            check(page.length() == 0L)
            var calls = 0
            f.install(object : TranslationEngine {
                override val translationContext = failureContext
                override suspend fun translatePage(page: Bitmap): PageResult {
                    check(page.getPixel(0, 0) == Color.GREEN)
                    calls++
                    return PageResult.Failed("Finished checking recovered input")
                }
                override suspend fun resumePage(
                    original: Bitmap,
                    analysis: PageAnalysis,
                ): PageResult = error("Unexpected resume")
                override fun warmUp() = error("Unexpected warmup")
                override fun close() = Unit
            })
            f.translator.translateChapterDetailed(f.chapterFile, method = FAILURE_METHOD)
            check(calls == 1 && page.readBytes().contentEquals(bytes))
            check(!File(materials, OriginalMaterial.inflightName(page.name)).exists())
            check(!f.translator.isChapterTranslated(f.chapterFile))

            val colliding = File(dir, "002.png").apply { writeBytes(failureEncoded(Color.RED)) }
            val allNames = setOf(f.page.name, page.name, colliding.name)
            manifest.writeBytes(CompletionManifestCodec.encode(allNames))
            check(status() == (false to false))
            fun snapshot() = dir.walkTopDown().filter(File::isFile).associate {
                it.relativeTo(dir).path to failureSha(it.readBytes())
            }
            val before = snapshot()
            val failure = runCatching { f.translator.reRenderChapter(f.chapterFile, "original") }.exceptionOrNull()
            check(failure is java.io.IOException && snapshot() == before)

            val shared = File(materials, "002.json").apply { writeText("{}") }
            check(f.translator.deleteCapturedPage(f.chapterFile, colliding.name))
            check(shared.readText() == "{}" && page.readBytes().contentEquals(bytes))
            val metadata = File(dir, if (name.contains('.')) "001.data" else "001").apply { writeText("metadata") }
            val owned = File(materials, "001.json").apply { writeText("{}") }
            check(f.translator.deleteCapturedPage(f.chapterFile, f.page.name))
            check(!owned.exists() && metadata.readText() == "metadata")
        }
    }

    @Test(timeout = 120_000)
    fun readerOnlyPageCanRetainAnExistingCompletionAndRejectsNewTranslation(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            val gif = animatedGifFixture()
            val dir = requireNotNull(f.page.parentFile)
            val page = File(dir, "001.gif")
            check(f.page.renameTo(page))
            page.writeBytes(gif)
            val progress = mutableListOf<Pair<Int, Int>>()
            val unsupported = f.translator.translateChapterDetailed(
                f.chapterFile,
                FAILURE_METHOD,
                onProgress = { done, total -> progress += done to total },
            )
            check(unsupported.failureCode?.wireValue == "unsupported_page_format" && unsupported.translatedPages == 0)
            check(progress.last() == (0 to 1) && !f.translator.isChapterTranslated(f.chapterFile))
            val manifest = File(dir, CompletionManifestCodec.PRIMARY)
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(page.name)))
            check(f.translator.isChapterTranslated(f.chapterFile))
            val skipped = f.translator.translateChapterDetailed(
                f.chapterFile,
                FAILURE_METHOD,
                onProgress = { done, total -> progress += done to total },
            )
            check(skipped.failureCode == null && skipped.translatedPages == 0 && progress.last() == (1 to 1))
            val selected = f.translator.translateSinglePageDetailed(f.chapterFile, page.name, FAILURE_METHOD)
            check(selected.failureCode?.wireValue == "unsupported_page_format" && !selected.displayChanged)
            check(manifest.delete() && page.renameTo(f.page))
            val mislabeled = f.translator.translateSinglePageDetailed(f.chapterFile, f.page.name, FAILURE_METHOD)
            check(mislabeled.failureCode?.wireValue == "unsupported_page_format" && !mislabeled.displayChanged)
            val firstFrame = requireNotNull(BitmapFactory.decodeByteArray(gif, 0, gif.size))
            try {
                val file = requireNotNull(UniFile.fromFile(f.page))
                check(!f.translator.persistLivePage(f.chapterFile, file, firstFrame, firstFrame, null, FAILURE_METHOD))
            } finally {
                firstFrame.recycle()
            }
            check(f.page.readBytes().contentEquals(gif) && !f.translator.isChapterTranslated(f.chapterFile))
            check(!File(dir, ".yakuyomi/${OriginalMaterial.exactName(f.page.name)}").exists())
        }
    }

    @Suppress("DEPRECATION")
    @Test(timeout = 120_000)
    fun selectedPageRejectsAnOriginalSharedWithAnotherImage(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            val dir = requireNotNull(f.page.parentFile)
            val sibling = File(dir, "001.webp").apply {
                writeBytes(failureEncoded(Color.RED, Bitmap.CompressFormat.WEBP))
            }
            val materials = File(dir, ".yakuyomi").apply { check(mkdir()) }
            val original = File(materials, "001.orig.webp").apply {
                writeBytes(failureEncoded(Color.BLUE, Bitmap.CompressFormat.WEBP))
            }
            val before = f.page.readBytes()
            val preview = f.translator.originalForPreview(f.chapterFile, f.page.name)
            check(preview == null) { "The PNG preview offered another page's WebP original" }
            var cause: String? = null
            check(
                !f.translator.reRenderPage(f.chapterFile, f.page.name, PageTranslator.ORIGINAL_METHOD) {
                    cause = it.wireValue
                },
            )
            check(cause == "page_name_conflict" && f.page.readBytes().contentEquals(before))
            val result = f.translator.translateSinglePageDetailed(f.chapterFile, f.page.name, method = FAILURE_METHOD)
            check(result.failureCode?.wireValue == "page_name_conflict" && !result.displayChanged)
            val independent = File(dir, "003.png").apply { writeBytes(failureEncoded(Color.YELLOW)) }
            val ownOriginal = File(materials, "003.orig.png").apply { writeBytes(failureEncoded(Color.GREEN)) }
            check(f.translator.originalForPreview(f.chapterFile, independent.name)?.name == ownOriginal.name)
            check(f.translator.reRenderPage(f.chapterFile, independent.name, PageTranslator.ORIGINAL_METHOD))
            check(independent.readBytes().contentEquals(ownOriginal.readBytes()))
            check(f.page.readBytes().contentEquals(before) && sibling.isFile && original.isFile)
        }
    }

    @Suppress("DEPRECATION")
    @Test(timeout = 120_000)
    fun outputFormatFollowsTheOriginalHeaderAndRestoresExactBytes(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            val dir = requireNotNull(f.page.parentFile)
            File(dir, CompletionManifestCodec.PRIMARY).writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            val formats = mapOf(
                "002" to Bitmap.CompressFormat.PNG,
                "003" to Bitmap.CompressFormat.JPEG,
                "004" to Bitmap.CompressFormat.WEBP,
                "005.page" to Bitmap.CompressFormat.PNG,
                "006.data" to Bitmap.CompressFormat.JPEG,
                "007.scan" to Bitmap.CompressFormat.WEBP,
            )
            val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val originals = try {
                formats.mapValues { (name, format) ->
                    ByteArrayOutputStream().use { out ->
                        check(source.compress(format, 92, out))
                        out.toByteArray().also { File(dir, name).writeBytes(it) }
                    }
                }
            } finally {
                source.recycle()
            }

            f.install(object : TranslationEngine {
                override val translationContext = failureContext
                override suspend fun translatePage(page: Bitmap): PageResult {
                    val output = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                    output.eraseColor(Color.TRANSPARENT)
                    output.setPixel(0, 0, Color.GREEN)
                    return PageResult.Translated(output, PageStats(0, 0, 0, 0, 0, 0, 0, 0))
                }
                override suspend fun resumePage(
                    original: Bitmap,
                    analysis: PageAnalysis,
                ): PageResult = error("Unexpected resume")
                override fun warmUp() = error("Unexpected warmup")
                override fun close() = Unit
            })
            val attempt = f.translator.translateChapterDetailed(f.chapterFile, FAILURE_METHOD)
            check(attempt.failureCode == null && attempt.translatedPages == formats.size)
            check(f.translator.isChapterTranslated(f.chapterFile))
            for ((name, original) in originals) {
                val display = File(dir, name).readBytes()
                check(!display.contentEquals(original))
                val type = checkNotNull(ImageUtil.readImageType(original.inputStream()))
                check(ImageUtil.readImageType(display.inputStream()) == type)
                check(File(dir, ".yakuyomi/${OriginalMaterial.exactName(name)}").readBytes().contentEquals(original))
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(display, 0, display.size))
                try {
                    val alpha = Color.alpha(bitmap.getPixel(16, 16))
                    check(alpha == if (formats[name] == Bitmap.CompressFormat.JPEG) 255 else 0)
                } finally {
                    bitmap.recycle()
                }
            }
            check(f.translator.reRenderChapter(f.chapterFile, PageTranslator.ORIGINAL_METHOD) == formats.size)
            check(originals.all { (name, bytes) -> File(dir, name).readBytes().contentEquals(bytes) })
        }
    }
}

/** A red frame and a blue frame, each held for one tenth of a second. */
internal fun animatedGifFixture(): ByteArray = java.util.Base64.getDecoder().decode(
    "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
)

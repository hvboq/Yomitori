package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageProgress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ChapterModelCacheFailureTest {
    @OptIn(InternalEngineApi::class)
    @Test(timeout = 180_000)
    fun multipageReadOnlyModelCacheFailsOncePerChapterAndRecoversOnExplicitRetry(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.packageName == "app.yomitori.yakuyomi.audit")
        check(InstrumentationRegistry.getArguments().getString("chapterModelCacheFailureAudit") == "true")
        val scope = OnlineReaderFlowScope(instrumentation.targetContext, readerModelFolders = true)
        val observedWidths = CopyOnWriteArrayList<Int>()
        val capture = TranslationEngineService.DiagnosticCapture(OcrSelectionDiagnostics(4, 256)) { bitmap, _ ->
            observedWidths += bitmap.width
        }
        val report = JSONObject()
        var failure: Throwable? = null
        FixtureTranslationServer().use { llm ->
            try {
                scope.prepare(diagnosticCapture = capture)
                val manager = scope.translations
                manager.ensureRestored()
                val prefs = scope.preferences
                scope.set(prefs.provider, "custom")
                prefs.apiKeyFor("custom").delete()
                scope.set(prefs.apiBase, llm.base)
                scope.set(prefs.model, "fixture-model")
                scope.set(prefs.sourceLangName, "Japanese")
                scope.set(prefs.targetLangName, "Korean")
                scope.set(prefs.orientation, "horizontal")
                scope.set(prefs.ignoreSfx, false)
                scope.set(prefs.segThreshold, "0.12")
                scope.set(prefs.minProb, "0.5")
                scope.set(prefs.translationMasterEnabled, true)
                scope.set(prefs.keepMaterials, true)

                val textPage = instrumentation.context.assets.open("native-quality/vertical-punctuation.png")
                    .use { it.readBytes() }
                check(failureSha(textPage) == "281ffb1cc92aa692bddf6ea1429ecbb32a3ea6cfc974c09329154abd628010f3")
                val original = mapOf(
                    "001.png" to blankPage(128),
                    "002.png" to blankPage(256),
                    "003.png" to blankPage(320),
                    "004.png" to textPage,
                )
                val source = scope.openServer(original.values.toList()).source
                val manga = Injekt.get<MangaRepository>().insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = source.id,
                            url = "/fixture/${scope.uuid}",
                            title = "Online reader synthetic ${scope.uuid}",
                            initialized = true,
                        ),
                    ),
                ).single()
                scope.recordManga(manga)
                val chapter = Injekt.get<ChapterRepository>().addAll(
                    listOf(
                        Chapter.create().copy(
                            mangaId = manga.id,
                            url = "/chapter",
                            name = "Fixture",
                            chapterNumber = 1.0,
                        ),
                    ),
                ).single()
                scope.recordOwned(manga, chapter)
                val dir = scope.provider.getMangaDir(manga.title, source).getOrThrow()
                    .createDirectory(scope.provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url))!!
                val pages = original.mapValues { (name, bytes) ->
                    dir.createFile(name)!!.also { file -> file.openOutputStream().use { it.write(bytes) } }
                }
                val alreadyDone = setOf("001.png")
                val pending = pages.keys - alreadyDone
                dir.createFile(".yakuyomi_translated")!!.openOutputStream().use {
                    it.write(CompletionManifestCodec.encode(alreadyDone))
                }

                val translator = failureField(manager, "pageTranslator").get(manager) as PageTranslator
                val store = failureField(manager, "translationStore").get(manager) as TranslationStore
                val drain = failureField(manager, "drainMutex").get(manager) as Mutex
                fun unchanged(name: String) =
                    pages.getValue(name).openInputStream().use { it.readBytes() }.contentEquals(original.getValue(name))

                scope.withReaderModelFailure(mode = null, readOnlyCache = true) { session ->
                    val mixedId = session.documentId(File(session.directory, "models/ocr_48px_ctc_mixed.ncnn.param"))
                    val opensBefore = session.readOpens.count { it == mixedId }
                    manager.translate(manga, listOf(chapter), method = "boxfill")
                    withTimeout(30_000) {
                        manager.queueState.first { it.singleOrNull()?.status == TranslationItem.Status.ERROR }
                        drain.withLock { }
                    }
                    val opens = session.readOpens.count { it == mixedId } - opensBefore
                    val code = manager.queueState.value.single().failureCode
                    assertEquals(TranslationFailureCode.STORAGE, code)
                    check(store.restore().single().let { it.errored && it.failureCode == code })
                    check(pages.keys.filter { translator.isPageTranslated(dir, it) }.toSet() == alreadyDone)
                    val errors = dir.findFile(".yakuyomi_errors.txt")!!.openInputStream()
                        .bufferedReader().use { it.readLines() }
                    check(errors.size == pending.size && errors.map { it.substringBefore('\t') }.toSet() == pending)
                    check(errors.all { it.endsWith("\t[failure=storage]") })
                    check(pages.keys.all(::unchanged) && observedWidths.isEmpty() && llm.requests.isEmpty())
                    scope.verifyReaderOcrCache(withMixed = false)
                    report.put("failedOptionalModelOpens", opens).put("typedPageErrors", errors.size)
                        .put("queueFailureCode", code?.wireValue).put("failedHttpPosts", llm.requests.size)
                    assertEquals("Optional model opens on read-only cache", 1, opens)
                }

                check(manager.queueState.value.single().status == TranslationItem.Status.ERROR)
                manager.retry(listOf(chapter.id))
                withTimeout(90_000) {
                    manager.queueState.first {
                        it.isEmpty() || it.singleOrNull()?.status == TranslationItem.Status.ERROR
                    }
                    drain.withLock { }
                }
                check(manager.queueState.value.isEmpty() && store.restore().isEmpty())
                check(manager.isTranslated(manga, chapter) && dir.findFile(".yakuyomi_errors.txt") == null)
                check(observedWidths.sorted() == listOf(256, 320, 1200))
                check((pages.keys - "004.png").all(::unchanged) && !unchanged("004.png"))
                val backup = dir.findFile(".yakuyomi")!!.findFile(OriginalMaterial.exactName("004.png"))!!
                check(backup.openInputStream().use { it.readBytes() }.contentEquals(textPage))
                scope.verifyReaderOcrCache()
                check(llm.failure == null && capture.inputObservationFailureClass == null)
                val regionCount = JSONArray(llm.requests.single()).length()
                assertEquals("Regions sent in the text page's single request", 2, regionCount)
                report.put(
                    "retryInputWidths",
                    JSONArray(observedWidths.sorted()),
                ).put("retryHttpPosts", llm.requests.size)
                    .put("retryRegions", regionCount).put("savedOriginalMatchesInput", true)
                if (InstrumentationRegistry.getArguments().getString("completedChapterReplay") == "true") {
                    verifyCompletedReplay(scope, manga, chapter, dir, translator, report)
                    check(observedWidths.sorted() == listOf(256, 256, 320, 1200) && llm.requests.size == 1)
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                withContext(NonCancellable) {
                    val cleanup = scope.closeVerified(failure)
                    report.put("cleanupPassed", cleanup.getBoolean("passed"))
                    emitOnlineReaderFlow("chapterModelCacheFailureEvidence", report)
                }
            }
        }
    }

    private suspend fun verifyCompletedReplay(
        scope: OnlineReaderFlowScope,
        manga: Manga,
        chapter: Chapter,
        dir: UniFile,
        translator: PageTranslator,
        report: JSONObject,
    ) {
        val manager = scope.translations
        val drain = failureField(manager, "drainMutex").get(manager) as Mutex
        suspend fun settle() = withTimeout(60_000) {
            manager.queueState.first { it.isEmpty() || it.singleOrNull()?.status == TranslationItem.Status.ERROR }
            drain.withLock { }
        }
        val directory = File(checkNotNull(dir.filePath))
        val saved = File(scope.root, "completed-loose")
        val archive = File(directory.parentFile, directory.name + ".cbz")
        fun pack() {
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.setComment("Preserve the original completed archive")
                saved.walkTopDown().filter(File::isFile).forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(saved).invariantSeparatorsPath))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        fun backups() = checkNotNull(archive.parentFile!!.listFiles()).filter {
            it.name.startsWith(archive.name + ".yomitori-original-") && it.name.endsWith(".bak")
        }

        // Fresh translations may only have a manifest. Give the blank control a verified journal.
        val page = File(directory, "001.png")
        val rendered = page.readBytes()
        val materials = checkNotNull(dir.findFile(".yakuyomi"))
        val originalName = OriginalMaterial.exactName(page.name)
        check(materials.findFile(originalName) == null)
        materials.createFile(originalName)!!.openOutputStream().use { it.write(rendered) }
        val journal = PartialPageStore.forUniFile(
            InstrumentationRegistry.getInstrumentation().targetContext,
            dir,
            materials,
        )
        journal.commit(
            page.name,
            PartialPageStore.Original(originalName, failureSha(rendered), rendered.size.toLong()),
            128,
            256,
            OcrProgressCodec.encode(PageProgress(128, 256, emptyList(), noTextDetected = true)),
            rendered,
            rendered,
            baseRevision = null,
            complete = true,
        )
        check(journal.load(page.name, recover = false)?.complete == true)
        scope.selectEmptyReaderModelFolder(true)
        val progress = mutableListOf<Pair<Int, Int>>()
        val loose = translator.translateChapterDetailed(dir, onProgress = { done, total -> progress += done to total })
        report.put("completedLooseFailure", loose.failureCode?.wireValue ?: JSONObject.NULL)
            .put("completedLooseProgress", JSONArray(progress.map { "${it.first}/${it.second}" }))
        // A complete manifest cannot authorize skipping a journal whose visible bytes were changed.
        val damaged = rendered.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        page.writeBytes(damaged)
        val mismatch = translator.translateChapterDetailed(dir)
        check(
            mismatch.failureCode == TranslationFailureCode.MODEL_UNAVAILABLE && page.readBytes().contentEquals(damaged),
        )
        page.writeBytes(rendered)
        report.put("changedOutputFailure", mismatch.failureCode?.wireValue)
        Files.move(directory.toPath(), saved.toPath())
        pack()
        check(manager.isTranslated(manga, chapter) && backups().isEmpty())
        val original = archive.readBytes()
        manager.translate(manga, listOf(chapter), method = "boxfill")
        settle()
        val unchanged = archive.readBytes().contentEquals(original)
        report.put("completedArchiveBytesUnchanged", unchanged).put("completedArchiveBackups", backups().size)
            .put("completedArchiveQueueEmpty", manager.queueState.value.isEmpty())
        check(manager.queueState.value.isEmpty() && unchanged && backups().isEmpty()) {
            "Completed archive was rewritten or remained queued"
        }
        check(loose.failureCode == null && loose.translatedPages == 0 && progress == listOf(4 to 4))

        File(saved, "005.png").writeBytes(blankPage(256))
        pack()
        val incomplete = archive.readBytes()
        check(!manager.isTranslated(manga, chapter))
        manager.translate(manga, listOf(chapter), method = "boxfill")
        settle()
        check(manager.queueState.value.single().failureCode == TranslationFailureCode.MODEL_UNAVAILABLE)
        check(archive.readBytes().contentEquals(incomplete) && backups().isEmpty())
        scope.selectEmptyReaderModelFolder(false)
        manager.retry(listOf(chapter.id))
        settle()
        check(manager.queueState.value.isEmpty() && manager.isTranslated(manga, chapter))
        check(
            !archive.readBytes().contentEquals(incomplete) && backups().single().readBytes().contentEquals(incomplete),
        )
        report.put("pendingPageFailure", TranslationFailureCode.MODEL_UNAVAILABLE.wireValue)
            .put("updatedArchiveHasExactBackup", true)
        val completed = archive.readBytes()
        val archiveFile = checkNotNull(UniFile.fromFile(archive))
        Injekt.get<DownloadCache>().addChapter(
            directory.name,
            checkNotNull(UniFile.fromFile(archive.parentFile)),
            manga,
            archiveFile,
        )
        scope.set(scope.readerPreferences.showNavigationOverlayNewUser, false)
        scope.set(scope.readerPreferences.showNavigationOverlayOnStart, false)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        scope.launchReader(ReaderActivity.newIntent(context, manga.id, chapter.id)).use { scenario ->
            lateinit var activity: ReaderActivity
            scenario.onActivity { activity = it }
            failureAwait {
                activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                    it.pageLoader is DownloadPageLoader && it.pages?.size == 5
                } == true
            }
            coroutineScope {
                val replay = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(30_000) {
                        manager.queueState.first { items -> items.any { it.chapter.id == chapter.id } }
                        manager.queueState.first { it.isEmpty() }
                    }
                }
                scenario.onActivity {
                    it.viewModel.openPageDialog(it.viewModel.state.value.viewerChapters!!.currChapter.pages!!.first())
                }
                checkOnlineReaderAction(
                    context.packageName,
                    context.stringResource(MR.strings.reader_translate_this_chapter),
                    context.stringResource(MR.strings.reader_stop_chapter_translate),
                    click = true,
                    beforeClick = {},
                )
                replay.await()
            }
        }
        check(archive.readBytes().contentEquals(completed) && backups().single().readBytes().contentEquals(incomplete))
        report.put("readerMenuRequeuedArchiveWithoutWriting", true)
    }

    private fun blankPage(width: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 256, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.WHITE)
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
